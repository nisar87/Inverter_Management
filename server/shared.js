'use strict';
// Shared installation state for several phones: one ordered, versioned, idempotent event log on the host. The controller
// phone is the only collector of telemetry and the only writer of inverter commands; any enrolled phone may record meter
// and maintenance facts. Nothing here can operate equipment: a command record is a LOG that a command was attempted.
const { acquireLock, loadAndRepair, appendDurable } = require('./journal');

const ID = /^[A-Za-z0-9_-]{1,64}$/;
const MAX_EVENTS = 50_000;
const COMMAND_OPEN_MS = 5 * 60_000;            // an open command with no result after this is uncertain, never assumed done
const PAGE = 200;
const ms = (v) => Number.isSafeInteger(v) && v >= 1_000_000_000_000 && v <= 4_000_000_000_000;
const units = (v) => Number.isSafeInteger(v) && v >= 0 && v <= 10_000_000;     // hundredths of a kWh
const str = (v, n) => typeof v === 'string' && v.length >= 1 && v.length <= n && !/[\u0000-\u001f]/.test(v);
const only = (p, keys) => p && typeof p === 'object' && !Array.isArray(p) && Object.keys(p).every((k) => keys.includes(k));

// type -> { collection, who: 'any' | 'controller', natural: key function for idempotent facts or null, check(payload) }
const TYPES = {
  'meter.select': { col: 'meter', who: 'any', natural: null, check: (p) => only(p, ['meterId']) && ID.test(p.meterId) },
  'meter.observation': { col: 'meter', who: 'any', natural: (p) => `${p.meterId}@${p.atMs}`, check: (p) => only(p, ['meterId', 'atMs', 'hundredths']) && ID.test(p.meterId) && ms(p.atMs) && units(p.hundredths) },
  'meter.anchor': { col: 'meter', who: 'any', natural: (p) => `${p.meterId}:${p.kind}@${p.atMs}`, check: (p) => only(p, ['meterId', 'kind', 'atMs', 'hundredths']) && ID.test(p.meterId) && ['calendar', 'billing'].includes(p.kind) && ms(p.atMs) && units(p.hundredths) },
  'meter.correction': { col: 'meter', who: 'any', natural: null, check: (p) => only(p, ['meterId', 'atMs', 'hundredths', 'note']) && ID.test(p.meterId) && ms(p.atMs) && units(p.hundredths) && (p.note === undefined || str(p.note, 200)) },
  'meter.bill': { col: 'meter', who: 'any', natural: (p) => `${p.meterId}#${p.periodEnd}`, check: (p) => only(p, ['meterId', 'periodStart', 'periodEnd', 'units', 'protectedUnits']) && ID.test(p.meterId) && ms(p.periodStart) && ms(p.periodEnd) && p.periodEnd > p.periodStart && units(p.units) && (p.protectedUnits === undefined || units(p.protectedUnits)) },
  'maintenance.task': { col: 'maintenance', who: 'any', natural: null, check: (p) => only(p, ['taskId', 'title', 'dueMs']) && ID.test(p.taskId) && str(p.title, 120) && ms(p.dueMs) },
  'maintenance.complete': { col: 'maintenance', who: 'any', natural: (p) => `${p.taskId}@${p.doneAtMs}`, check: (p) => only(p, ['taskId', 'doneAtMs', 'note']) && ID.test(p.taskId) && ms(p.doneAtMs) && (p.note === undefined || str(p.note, 300)) },
  'command.begin': { col: 'command', who: 'controller', natural: null, check: (p) => only(p, ['commandId', 'key', 'from', 'to']) && ID.test(p.commandId) && str(p.key, 64) && str(p.from, 64) && str(p.to, 64) },
  'command.finish': { col: 'command', who: 'controller', natural: null, check: (p) => only(p, ['commandId', 'outcome']) && ID.test(p.commandId) && ['CONFIRMED', 'UNCONFIRMED', 'REJECTED'].includes(p.outcome) },
  'command.review': { col: 'command', who: 'controller', natural: null, check: (p) => only(p, ['commandId', 'observed']) && ID.test(p.commandId) && str(p.observed, 64) },
};

const canon = (v) => JSON.stringify(v, (k, x) => (x && typeof x === 'object' && !Array.isArray(x) ? Object.keys(x).sort().reduce((o, key) => { o[key] = x[key]; return o; }, {}) : x));

class SharedLog {
  /** @param {{file?: string, now?: () => number, isController: (id: string, generation: number) => boolean}} o */
  constructor({ file = null, now = Date.now, isController }) {
    this.file = file; this.now = now; this.isController = isController;
    this.rev = 0; this.colRev = {}; this.events = []; this.ops = new Map(); this.naturals = new Map(); this.commands = new Map();
    this.telemetry = null; this.corrupt = null; this.fault = null; this.lock = null;
    if (file) {
      this.lock = acquireLock(file);
      const loaded = loadAndRepair(file);
      if (loaded.corrupt) this.corrupt = loaded.corrupt;
      else for (const e of loaded.events) { const why = this._validate(e); if (why) { this.corrupt = `event ${this.rev + 1}: ${why}`; break; } this._apply(e); }
    }
  }
  close() { if (this.lock) { this.lock.release(); this.lock = null; } }

  _validate(e) {
    const spec = TYPES[e.type];
    if (!spec || e.t !== 'ev') return 'unknown record';
    if (e.rev !== this.rev + 1) return 'out-of-order revision';
    if (!ID.test(e.opId || '') || !ID.test(e.by || '') || !ms(e.at) || !spec.check(e.payload)) return 'invalid event';
    if (e.type === 'command.finish' || e.type === 'command.review') {
      const c = this.commands.get(e.payload.commandId);
      if (!c) return 'command was never begun';
      if (e.type === 'command.finish' && c.state !== 'OPEN' && c.state !== 'UNCONFIRMED') return 'command already finished';
      if (e.type === 'command.review' && c.state !== 'UNCONFIRMED') return 'only an unconfirmed command can be reviewed';
    }
    if (e.type === 'command.begin' && this.commands.has(e.payload.commandId)) return 'duplicate command id';
    return null;
  }

  _apply(e) {
    this.rev = e.rev; this.colRev[TYPES[e.type].col] = e.rev;
    this.events.push(e);
    this.ops.set(e.opId, { fp: e.fp, result: { ok: true, rev: e.rev } });
    const nat = TYPES[e.type].natural; if (nat) this.naturals.set(`${e.type}|${nat(e.payload)}`, canon(e.payload));
    if (e.type === 'command.begin') this.commands.set(e.payload.commandId, { ...e.payload, by: e.by, at: e.at, state: 'OPEN' });
    if (e.type === 'command.finish') this.commands.get(e.payload.commandId).state = e.payload.outcome;
    if (e.type === 'command.review') this.commands.get(e.payload.commandId).state = 'REVIEWED';
  }

  _guard() { return this.corrupt ? { ok: false, reason: 'journal_corrupt' } : this.fault ? { ok: false, reason: 'journal_fault' } : null; }

  /** Commands with no result after COMMAND_OPEN_MS are recorded as uncertain: the outcome is never assumed. */
  _expire() {
    for (const c of this.commands.values()) {
      if (c.state === 'OPEN' && this.now() - c.at > COMMAND_OPEN_MS) {
        const r = this._write('command.finish', c.by, `expire-${c.commandId}`.slice(0, 64), { commandId: c.commandId, outcome: 'UNCONFIRMED' }, 'expire|' + c.commandId);
        if (!r.ok) return;
      }
    }
  }

  _write(type, by, opId, payload, fp) {
    const e = { t: 'ev', rev: this.rev + 1, type, opId, by, at: this.now(), payload, fp };
    const why = this._validate(e); if (why) return { ok: false, reason: 'invalid' };
    if (this.events.length >= MAX_EVENTS) return { ok: false, reason: 'ledger_full' };
    if (this.file) {
      try { appendDurable(this.file, e); }
      catch (err) { if (err.uncertain) this.fault = 'uncertain write'; return { ok: false, reason: 'journal_fault' }; }
    }
    this._apply(e);
    return { ok: true, rev: e.rev };
  }

  /**
   * One idempotent write. @param {{deviceId: string, generation?: number, opId: string, type: string, expectedRev?: number|null, payload: object}} r
   * Collection facts that have a natural key (an observation, a bill) are deduplicated by it: the same fact from two phones
   * is stored once, and a DIFFERENT value for the same key is a conflict, never a second count.
   */
  write({ deviceId, generation, opId, type, expectedRev = null, payload }) {
    const g = this._guard(); if (g) return g;
    const spec = TYPES[type];
    if (!spec || !ID.test(opId || '') || !spec.check(payload)) return { ok: false, reason: 'invalid' };
    if (expectedRev !== null && !Number.isSafeInteger(expectedRev)) return { ok: false, reason: 'invalid' };
    const fp = `${deviceId}|${type}|${expectedRev}|${canon(payload)}`;
    const seen = this.ops.get(opId);
    if (seen) return seen.fp === fp ? { ...seen.result, duplicate: true } : { ok: false, reason: 'op_conflict' };
    if (spec.who === 'controller' && !this.isController(deviceId, generation)) return { ok: false, reason: 'not_controller' };
    this._expire();
    const nat = spec.natural && `${type}|${spec.natural(payload)}`;
    if (nat && this.naturals.has(nat)) return this.naturals.get(nat) === canon(payload) ? { ok: true, duplicate: true, rev: this.rev } : { ok: false, reason: 'fact_conflict' };
    if (spec.col === 'command') {
      if (type === 'command.begin') {
        for (const c of this.commands.values()) {
          if (c.state === 'OPEN') return { ok: false, reason: 'command_in_progress', commandId: c.commandId };
          if (c.state === 'UNCONFIRMED' && c.key === payload.key) return { ok: false, reason: 'unconfirmed_command_needs_review', commandId: c.commandId };
        }
      } else {
        const c = this.commands.get(payload.commandId);
        if (!c) return { ok: false, reason: 'unknown_command' };
        if (c.by !== deviceId) return { ok: false, reason: 'not_command_owner' };
      }
    } else if (expectedRev === null && !spec.natural && type !== 'maintenance.task') {
      return { ok: false, reason: 'expected_rev_required' };
    }
    if (expectedRev !== null && expectedRev !== (this.colRev[spec.col] || 0)) return { ok: false, reason: 'conflict', currentRev: this.colRev[spec.col] || 0 };
    return this._write(type, deviceId, opId, payload, fp);
  }

  /** Records after [since], at most one page, in order; the caller continues from the returned rev until it has caught up. */
  read(since = 0) {
    const g = this._guard(); if (g) return g;
    this._expire();
    if (!Number.isSafeInteger(since) || since < 0) return { ok: false, reason: 'invalid' };
    const events = this.events.filter((e) => e.rev > since).slice(0, PAGE).map(({ fp, ...e }) => e);
    const upTo = events.length ? events[events.length - 1].rev : since;
    return { ok: true, rev: this.rev, upTo, more: upTo < this.rev, colRev: { ...this.colRev }, events,
      openCommands: [...this.commands.values()].filter((c) => c.state === 'OPEN' || c.state === 'UNCONFIRMED'), telemetry: this.telemetry };
  }

  /** The controller's latest compact reading. In memory only: after a restart viewers see "no data", never an old number as current. */
  putTelemetry(deviceId, generation, snapshot) {
    if (!this.isController(deviceId, generation)) return { ok: false, reason: 'not_controller' };
    if (!only(snapshot, ['atMs', 'pvW', 'loadW', 'battV', 'battA']) || !ms(snapshot.atMs)) return { ok: false, reason: 'invalid' };
    for (const k of ['pvW', 'loadW', 'battV', 'battA']) if (snapshot[k] !== undefined && !(typeof snapshot[k] === 'number' && Number.isFinite(snapshot[k]) && Math.abs(snapshot[k]) < 100_000)) return { ok: false, reason: 'invalid' };
    this.telemetry = { ...snapshot, by: deviceId, receivedAt: this.now(), generation };
    return { ok: true };
  }
}

module.exports = { SharedLog, TYPES, COMMAND_OPEN_MS };
