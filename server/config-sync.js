'use strict';
// Server-authoritative, versioned, NON-SECRET settings, so a new phone gets everything with one get().
//
// Journal: append-only JSON lines (config-sync.jsonl), one record per accepted change:
//   { v:1, version:N, at:ms, who:"phone-id", patch:{...}, sum:"sha256(previous sum + this record)" }
// The current values are the defaults below with every patch applied in order. A damaged journal makes the module refuse to start.
//
// Schema (the allowlist; any other key is rejected). Defaults come only from values the repository already uses; a null default
// means "owner must set": nothing is assumed.
//   maxChargeA      0..40      default 40    (docs/PHASED_PLAN_P01_P20.md: "40 A max")
//   baseChargeA     0..40      default 10    (same document: "10 A base"); must not exceed maxChargeA
//   reservePct      0..90      default 45    (EnergyDecisionEngine.kt Policy default; the app accepts 0..90)
//   runwayFloorPct  0..100     default 20    (EnergyDecisionEngine.kt Policy default; 0..100 is just a percent)
//   minRunwayMin    0..1440    default 120   (Policy default; the upper bound is a one-day sanity limit, not from the repo)
//   solarOnW / solarOffW / heavyExternalW  0..150000  default 400 / 500 / 1500 (Policy defaults; 150000 is the load bound in shared.js)
//   dwellMin        0..1440    default 10    (Policy default; the upper bound is a one-day sanity limit)
//   unitsTargets    { meterId: 0..100000 }   default null = owner must set (the upper bound is a sanity limit; the owner must confirm)
//   schedules       up to 16 of { name, start:"HH:MM", end:"HH:MM" }   default null = owner must set
// Secrets are never accepted: any key that looks like a key, token, password, hash, secret or credential is refused, at any depth.
const fs = require('fs');
const crypto = require('crypto');
const { acquireLock, loadAndRepair, appendDurable } = require('./journal');

const num = (min, max, int = false) => (v) => typeof v === 'number' && Number.isFinite(v) && v >= min && v <= max && (!int || Number.isInteger(v));
const ID = /^[A-Za-z0-9_-]{1,64}$/;
const HHMM = /^([01]\d|2[0-3]):[0-5]\d$/;
const SECRETISH = /key|token|secret|pass|pwd|hash|credential|auth|cert|seed|pin$/i;

const SCHEMA = {
  maxChargeA: { ok: num(0, 40), def: 40 },
  baseChargeA: { ok: num(0, 40), def: 10 },
  reservePct: { ok: num(0, 90), def: 45 },
  runwayFloorPct: { ok: num(0, 100), def: 20 },
  minRunwayMin: { ok: num(0, 1440, true), def: 120 },
  solarOnW: { ok: num(0, 150000), def: 400 },
  solarOffW: { ok: num(0, 150000), def: 500 },
  heavyExternalW: { ok: num(0, 150000), def: 1500 },
  dwellMin: { ok: num(0, 1440, true), def: 10 },
  unitsTargets: { def: null, ok: (v) => isObj(v) && Object.keys(v).length <= 16 && Object.entries(v).every(([k, x]) => ID.test(k) && num(0, 100000)(x)) },
  schedules: { def: null, ok: (v) => Array.isArray(v) && v.length <= 16 && v.every((s) => isObj(s) && Object.keys(s).sort().join() === 'end,name,start' &&
    typeof s.name === 'string' && s.name.length >= 1 && s.name.length <= 40 && HHMM.test(s.start) && HHMM.test(s.end)) },
};
const isObj = (v) => v !== null && typeof v === 'object' && !Array.isArray(v);
const sha = (s) => crypto.createHash('sha256').update(s).digest('hex');

/** First key (at any depth) that looks like a secret, or null. */
function secretKey(v) {
  if (Array.isArray(v)) { for (const x of v) { const k = secretKey(x); if (k) return k; } return null; }
  if (!isObj(v)) return null;
  for (const [k, x] of Object.entries(v)) { if (SECRETISH.test(k)) return k; const inner = secretKey(x); if (inner) return inner; }
  return null;
}

/** null when the patch is acceptable on top of [values], otherwise a short reason. */
function check(patch, values) {
  if (!isObj(patch) || Object.keys(patch).length === 0) return 'empty or malformed patch';
  if (secretKey(patch)) return 'secrets are never accepted';
  const next = { ...values };
  for (const [k, v] of Object.entries(patch)) {
    if (!Object.prototype.hasOwnProperty.call(SCHEMA, k)) return `unknown key: ${k}`;
    const s = SCHEMA[k];
    if (v === null ? s.def !== null : !s.ok(v)) return `bad value for ${k}`;
    next[k] = v;
  }
  if (next.baseChargeA > next.maxChargeA) return 'baseChargeA must not exceed maxChargeA';
  return null;
}

const defaults = () => Object.fromEntries(Object.entries(SCHEMA).map(([k, s]) => [k, s.def]));
const clone = (x) => JSON.parse(JSON.stringify(x));

class ConfigSync {
  constructor({ file, now = Date.now }) {
    if (!file) throw new Error('config-sync needs a journal file');
    this.file = file; this.now = now; this.version = 0; this.sum = ''; this.values = defaults(); this.fault = null;
    this.lock = acquireLock(file);
    try {
      const r = loadAndRepair(file);
      if (r.corrupt) throw new Error('Config journal is corrupt: ' + r.corrupt);
      for (const e of r.events) this._replay(e);
    } catch (e) { this.lock.release(); throw e; }
  }
  close() { this.lock.release(); }

  _replay(e) {
    const body = { v: 1, version: e.version, at: e.at, who: e.who, patch: e.patch };
    if (e.v !== 1 || e.version !== this.version + 1 || !Number.isSafeInteger(e.at) || !ID.test(e.who || '') ||
        e.sum !== sha(this.sum + JSON.stringify(body)) || check(e.patch, this.values)) throw new Error(`Config journal is corrupt: record ${this.version + 1}`);
    Object.assign(this.values, e.patch); this.version = e.version; this.sum = e.sum;
  }

  /** Everything a phone needs: { version, values, ownerMustSet: [keys still null] }. */
  get() {
    return { version: this.version, values: clone(this.values), ownerMustSet: Object.keys(this.values).filter((k) => this.values[k] === null) };
  }

  /**
   * Optimistic concurrency: the change is applied only if the caller saw the current version.
   * @returns {{status:'ok',version,values}|{status:'conflict',version,values}|{status:'invalid',reason}|{status:'fault'}}
   */
  propose(expectedVersion, patch, who) {
    if (this.fault) return { status: 'fault' };
    if (!ID.test(who || '')) return { status: 'invalid', reason: 'who' };
    if (expectedVersion !== this.version) return { status: 'conflict', version: this.version, values: clone(this.values) };
    const reason = check(patch, this.values);
    if (reason) return { status: 'invalid', reason };
    const body = { v: 1, version: this.version + 1, at: this.now(), who, patch: clone(patch) };
    const rec = { ...body, sum: sha(this.sum + JSON.stringify(body)) };
    try { appendDurable(this.file, rec); } catch (e) {
      if (e.uncertain) this.fault = e.message;     // the file may differ from memory: stop until a restart re-reads it
      return { status: 'fault' };
    }
    Object.assign(this.values, rec.patch); this.version = rec.version; this.sum = rec.sum;
    return { status: 'ok', version: this.version, values: clone(this.values) };
  }
}

module.exports = { ConfigSync, SCHEMA, check, secretKey };
