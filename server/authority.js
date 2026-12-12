'use strict';
// Single-controller authority and shared manual intent for one installation.
// Identity: every phone holds a random credential issued once by the owner at enrollment. Only its SHA-256 hash is
// stored. Callers are identified by that credential (authenticate()), never by an id they claim in a request body.
// Exactly one enrolled device is the controller. Every enrolled phone is one of the owner's own and may set Keep ON / Keep OFF and open a
// budget exception (the owner decides which phones to enrol); only the controller acts on equipment. Authority changes only by an
// explicit two-step transfer or an owner-acknowledged takeover; nothing is automatic. Every change is journaled before
// it takes effect, and generations fence stale actors.
// Limit: fencing only binds actors that ask this host. A phone that switches equipment without consulting it cannot be
// stopped from here, so standalone mode must keep exactly one controller. This module never switches equipment.
const fs = require('fs');
const crypto = require('crypto');
const { acquireLock, loadAndRepair, appendDurable } = require('./journal');

const MODES = new Set(['AUTO', 'KEEP_ON', 'KEEP_OFF']);
const HEARTBEAT_FRESH_MS = 30_000;
const TAKEOVER_STALE_MS = 120_000;
const TRANSFER_TTL_MS = 5 * 60_000;
const WORK_LEASE_MS = 15_000;
// Covers the short client lease, bounded network requests and a quiet interval.
// A restart also waits; this is not a hardware fence against old/incompatible clients.
const COLLECTOR_QUIET_MS = 90_000;
const MAX_OPS = 200_000;
const ID = /^[A-Za-z0-9_-]{8,64}$/;
const HEX64 = /^[0-9a-f]{64}$/;
const monoNow = () => Number(process.hrtime.bigint() / 1_000_000n);
const isTime = (v) => Number.isFinite(v) && v >= 0;
const sha = (s) => crypto.createHash('sha256').update(String(s)).digest('hex');

class Authority {
  /**
   * @param now  wall clock, journaled and used for transfer expiry only
   * @param mono monotonic clock for heartbeat age and host uptime. Defaults to the process monotonic clock; when a test
   *             injects only [now] it serves both, which keeps rollback behaviour testable.
   * @param leaseMs optional (off by default). When set, a controller that has not renewed (heartbeat) within leaseMs
   *             lapses: nobody may act until an owner takeover or a completed transfer names a controller again.
   */
  constructor({ file, now = Date.now, mono, leaseMs = null }) {
    if (leaseMs != null && !(Number.isFinite(leaseMs) && leaseMs > 0)) throw new Error('leaseMs must be a positive number');
    this.leaseMs = leaseMs; this.lapsed = false;
    this.file = file; this.now = now;
    this.mono = mono || (now === Date.now ? monoNow : now);
    this.startedAt = this.mono();
    this.leaseAt = this.startedAt; this.monoHigh = this.startedAt;   // last renewal and highest clock reading seen (lease only)
    this.collectorFence = null; this.collectorChangedAt = this.startedAt;
    this.devices = new Map();            // id -> { name, enrolledAt, revoked, tokenHash }
    this.byToken = new Map();            // tokenHash -> id (active devices only)
    this.controllerId = null; this.generation = 0;
    this.transfer = null;                // { from, to, nonce, at }
    this.intent = { mode: 'AUTO', gen: 0, by: null, opId: null, at: null };
    this.ops = new Map();                // opId -> { fp, result }  durable: replayed from the journal, never evicted
    this.heartbeatRun = 0;               // local advisory snapshot continuity, never persisted
    this.heartbeatState = null;          // { at (monotonic), gen } memory only: after a restart the controller is "unknown"
    this.corrupt = null;                 // reason string when the journal cannot be trusted
    this.fault = false;                  // set after an uncertain write; cleared only by restarting
    this.lock = null;
    this._load();
  }

  close() { if (this.lock) { this.lock.release(); this.lock = null; } }

  _load() {
    if (!this.file) return;
    this.lock = acquireLock(this.file);                  // throws if another process owns the journal
    const { events, corrupt } = loadAndRepair(this.file);
    if (corrupt) this.corrupt = corrupt;
    for (const e of events) {
      const bad = this._validate(e);
      if (bad) { this.corrupt = `invalid record: ${bad}`; break; }
      this._apply(e);
    }
  }

  /** Strict schema and state-transition check, run on recovery and before every append. Returns an error string or null. */
  _validate(e) {
    const isId = (v) => typeof v === 'string' && ID.test(v);
    if (!isTime(e.at)) return 'bad time';
    switch (e.t) {
      case 'enroll':
        if (!isId(e.id) || !HEX64.test(e.tokenHash) || typeof e.name !== 'string' || e.name.length > 40) return 'enroll fields';
        if (this._active(e.id) || this.byToken.has(e.tokenHash)) return 'enroll duplicate';
        return null;
      case 'rotate':
        if (!HEX64.test(e.tokenHash) || !this._active(e.id) || this.byToken.has(e.tokenHash)) return 'rotate';
        return null;
      case 'revoke': return this._active(e.id) ? null : 'revoke of unknown device';
      case 'controller':
        if (!this._active(e.id) || e.gen !== this.generation + 1) return 'controller transition';
        return null;
      case 'transfer':
        if (!this.controllerId || e.from !== this.controllerId || !this._active(e.to) || e.to === e.from || this.transfer) return 'transfer transition';
        if (typeof e.nonce !== 'string' || !/^[0-9a-f]{24}$/.test(e.nonce)) return 'transfer nonce';
        return null;
      case 'transfer_cancel': return this.transfer ? null : 'cancel without transfer';
      case 'intent':
        if (!MODES.has(e.mode) || !isId(e.opId) || !isId(e.by) || !this._active(e.by)) return 'intent fields';
        if (e.gen !== this.intent.gen + 1 || this.ops.has(e.opId)) return 'intent transition';
        if (!Number.isInteger(e.expectedGen) || e.expectedGen !== this.intent.gen) return 'intent expected generation';
        return null;
      default: return 'unknown record type';
    }
  }

  _apply(e) {
    switch (e.t) {
      case 'enroll': case 'rotate': {
        const old = this.devices.get(e.id);
        if (old && old.tokenHash) this.byToken.delete(old.tokenHash);
        this.devices.set(e.id, { name: e.name ?? old?.name ?? '', enrolledAt: old?.enrolledAt ?? e.at, revoked: false, tokenHash: e.tokenHash });
        this.byToken.set(e.tokenHash, e.id);
        break;
      }
      case 'revoke': {
        const d = this.devices.get(e.id);
        if (d) { d.revoked = true; this.byToken.delete(d.tokenHash); }
        if (this.transfer && (this.transfer.from === e.id || this.transfer.to === e.id)) { this.transfer = null; this.generation++; }
        if (this.controllerId === e.id) { this.controllerId = null; this.generation++; this.heartbeatState = null; this._leaseReset(); }
        break;
      }
      case 'controller': this.controllerId = e.id; this.generation = e.gen; this.transfer = null; this.heartbeatState = null; this._leaseReset(); break;
      // Starting and ending a transfer both advance the generation, so anything the old controller prepared or was
      // authorized before the change is fenced, and it must announce itself again under the new generation.
      case 'transfer': this.transfer = { from: e.from, to: e.to, nonce: e.nonce, at: e.at }; this.generation++; break;
      case 'transfer_cancel': this.transfer = null; this.generation++; break;
      case 'intent':
        this.intent = { mode: e.mode, gen: e.gen, by: e.by, opId: e.opId, at: e.at };
        this.ops.set(e.opId, { fp: `${e.by}|${e.mode}|${e.expectedGen}`, result: { ok: true, intent: { ...this.intent } } });
        break;
      default: break;
    }
  }

  /** Validate, make durable, then apply. A failed or uncertain write never leaves memory ahead of the disk. */
  _append(e) {
    const bad = this._validate(e);
    if (bad) throw new Error('refused invalid record: ' + bad);
    if (this.file) {
      try { appendDurable(this.file, e); }
      catch (err) { if (err.uncertain) this.fault = true; throw err; }
    }
    this._apply(e);
  }

  _active(id) { const d = this.devices.get(id); return !!d && !d.revoked; }
  _guard() { return this.corrupt ? { ok: false, reason: 'journal_corrupt' } : this.fault ? { ok: false, reason: 'journal_fault' } : null; }

  /** Resolve a presented credential to a device id, or null. Revoked and rotated credentials stop working at once. */
  authenticate(token) {
    if (this.corrupt || this.fault || typeof token !== 'string' || token.length < 32 || token.length > 128) return null;
    const id = this.byToken.get(sha(token));
    return id && this._active(id) ? id : null;
  }

  /** Owner action. Returns the credential once; it is not recoverable. The first device becomes the controller. */
  enroll(id, name = '') {
    const g = this._guard(); if (g) return g;
    if (typeof id !== 'string' || !ID.test(id)) return { ok: false, reason: 'invalid_device' };
    if (this._active(id)) return { ok: false, reason: 'already_enrolled' };
    const token = crypto.randomBytes(32).toString('hex');
    this._append({ t: 'enroll', id, name: String(name).slice(0, 40), tokenHash: sha(token), at: this.now() });
    if (!this.controllerId) { this._append({ t: 'controller', id, gen: this.generation + 1, at: this.now() }); return { ok: true, role: 'controller', token }; }
    return { ok: true, role: 'viewer', token };
  }

  rotate(id) {
    const g = this._guard(); if (g) return g;
    if (!this._active(id)) return { ok: false, reason: 'unknown_device' };
    const token = crypto.randomBytes(32).toString('hex');
    this._append({ t: 'rotate', id, tokenHash: sha(token), at: this.now() });
    return { ok: true, token };
  }

  revoke(id) {
    const g = this._guard(); if (g) return g;
    if (!this._active(id)) return { ok: false, reason: 'unknown_device' };
    this._append({ t: 'revoke', id, at: this.now() });
    return { ok: true };
  }

  // Lease helpers. Time never goes backwards here: the highest clock reading seen is used, and a lapse is a latch that
  // only a new controller clears, so a clock that steps back cannot bring an expired lease back to life.
  _leaseNow() { this.monoHigh = Math.max(this.monoHigh, this.mono()); return this.monoHigh; }
  _leaseReset() { this.lapsed = false; this.leaseAt = this._leaseNow(); }
  _lapsed() {
    if (this.leaseMs == null || this.controllerId == null) return false;
    if (!this.lapsed && this._leaseNow() - this.leaseAt > this.leaseMs) this.lapsed = true;
    return this.lapsed;
  }

  _age() {
    if (!this.heartbeatState) return null;
    return this.mono() - this.heartbeatState.at;          // negative only if the injected/monotonic clock went backwards
  }
  /** Fresh only if recent AND sent under the current generation, so a transfer or cancellation forces a new heartbeat. */
  _fresh() { const a = this._age(); return a != null && a >= 0 && a <= HEARTBEAT_FRESH_MS && this.heartbeatState.gen === this.generation; }

  isEnrolled(id) { return this._active(id); }

  /** Every enrolled phone for the management screen. Never includes credentials or their hashes. */
  listDevices() {
    return [...this.devices].map(([id, d]) => ({ id, name: d.name, enrolledAt: d.enrolledAt, revoked: d.revoked, controller: id === this.controllerId }));
  }

  status() {
    return {
      controllerId: this.controllerId, generation: this.generation,
      state: this.corrupt ? 'journal_corrupt' : this.fault ? 'journal_fault' : this._lapsed() ? 'lapsed' : this.transfer ? 'transferring' : this.controllerId ? 'active' : 'vacant',
      heartbeatAgeMs: this._age(),
      controllerHealthy: !this.corrupt && !this.fault && !this._lapsed() && this.controllerId != null && this._fresh() && !this.transfer,
      intent: { ...this.intent },
    };
  }

  heartbeat(id, generation) {
    const g = this._guard(); if (g) return g;
    if (this.controllerId == null || id !== this.controllerId || generation !== this.generation) return { ok: false, reason: 'not_controller' };
    if (this._lapsed()) return { ok: false, reason: 'lease_lapsed' };
    if (this.leaseMs != null) this.leaseAt = this._leaseNow();
    if(!this._fresh())this.heartbeatRun++;
    this.heartbeatState = { at: this.mono(), gen: this.generation };
    return { ok: true };
  }

  /** Private, process-local identity for advisory publication. It changes
   * after heartbeat interruption, authority transfer or credential rotation.
   * Never include the returned tag in any response or log. */
  advisoryAuthorityTag(id,generation){
    if(id!==this.controllerId||generation!==this.generation||!this.status().controllerHealthy)return null;
    const d=this.devices.get(id);
    return d&&!d.revoked?generation+':'+this.heartbeatRun+':'+d.tokenHash:null;
  }

  /** Short local-work lease, independent of AUTO/manual intent. Never issued to
   * a viewer, unhealthy controller or a transfer in progress. Vendor collection
   * has an additional monotonic quiet period on generation or credential change.
   * Observing a change late lengthens, never shortens, that quiet period. */
  workLease(id, generation) {
    const g = this._guard(); if (g) return g;
    if (!this._active(id) || id !== this.controllerId || generation !== this.generation)
      return { ok: false, reason: 'not_controller' };
    if (this._lapsed()) return { ok: false, reason: 'lease_lapsed' };
    if (this.transfer || !this._fresh()) return { ok: false, reason: 'authority_unhealthy' };
    const t = this.mono();
    if (!Number.isSafeInteger(t) || t < this.startedAt || t < this.collectorChangedAt)
      return { ok: false, reason: 'clock_rollback' };
    const fence = this.generation + ':' + this.devices.get(id).tokenHash;
    if (fence !== this.collectorFence) {
      this.collectorFence = fence; this.collectorChangedAt = t;
    }
    return { ok: true, generation: this.generation, you: id, validMs: WORK_LEASE_MS,
      vendorWaitMs: Math.max(0, COLLECTOR_QUIET_MS - (t - this.collectorChangedAt)) };
  }

  _transferLive() {
    const t = this.transfer;
    if (!t) return null;
    if (this.now() - t.at > TRANSFER_TTL_MS) { this._append({ t: 'transfer_cancel', at: this.now() }); return null; }
    return t;
  }

  /** Step 1, by the authenticated current controller. */
  beginTransfer(from, to) {
    const g = this._guard(); if (g) return g;
    if (this.controllerId == null || from !== this.controllerId) return { ok: false, reason: 'not_controller' };
    if (this._lapsed()) return { ok: false, reason: 'lease_lapsed' };
    if (!this._active(to) || to === from) return { ok: false, reason: 'invalid_target' };
    if (this._transferLive()) return { ok: false, reason: 'transfer_in_progress' };
    const nonce = crypto.randomBytes(12).toString('hex');
    this._append({ t: 'transfer', from, to, nonce, at: this.now() });
    return { ok: true, nonce };
  }

  /** Step 2, by the authenticated target, with the nonce. The generation increments and fences the old controller. */
  acceptTransfer(to, nonce) {
    const g = this._guard(); if (g) return g;
    const t = this._transferLive();
    if (!t || t.to !== to || t.nonce !== nonce || !this._active(to) || !this._active(t.from) || t.from !== this.controllerId)
      return { ok: false, reason: 'no_matching_transfer' };
    this._append({ t: 'controller', id: to, gen: this.generation + 1, at: this.now() });
    return { ok: true, generation: this.generation };
  }

  cancelTransfer(by) {
    const g = this._guard(); if (g) return g;
    if (!this.transfer || (by !== this.transfer.from && by !== this.transfer.to)) return { ok: false, reason: 'no_transfer' };
    this._append({ t: 'transfer_cancel', at: this.now() });
    return { ok: true };
  }

  /**
   * Owner action for a controller that cannot hand over. Never automatic. Refused while a transfer is pending, while
   * the controller was heard recently, after a clock rollback, and until this host has run long enough to know the
   * controller is silent (after a restart its health is unknown, not absent).
   */
  takeover(to, { acknowledged } = {}) {
    const g = this._guard(); if (g) return g;
    if (acknowledged !== true) return { ok: false, reason: 'acknowledgement_required' };
    if (!this._active(to)) return { ok: false, reason: 'invalid_target' };
    if (to === this.controllerId) return { ok: false, reason: 'already_controller' };
    if (this._transferLive()) return { ok: false, reason: 'transfer_in_progress' };
    if (this.controllerId != null) {
      const age = this._age();
      if (age != null && (age < 0 || age < TAKEOVER_STALE_MS)) return { ok: false, reason: 'controller_recently_active' };
      if (age == null && this.mono() - this.startedAt < TAKEOVER_STALE_MS) return { ok: false, reason: 'controller_status_unknown' };
    }
    this._append({ t: 'controller', id: to, gen: this.generation + 1, at: this.now() });
    return { ok: true, generation: this.generation };
  }

  /** Authenticated device records the owner's intent. Idempotent by opId; the same opId with different content is refused. */
  submitIntent({ deviceId, opId, mode, expectedGen }) {
    const g = this._guard(); if (g) return g;
    if (!this._active(deviceId)) return { ok: false, reason: 'not_enrolled' };
    if (typeof opId !== 'string' || !ID.test(opId) || !MODES.has(mode)) return { ok: false, reason: 'invalid' };
    if (!Number.isInteger(expectedGen) || expectedGen < 0) return { ok: false, reason: 'invalid' };
    const fp = `${deviceId}|${mode}|${expectedGen}`;
    const seen = this.ops.get(opId);
    if (seen) return seen.fp === fp ? { ...seen.result, duplicate: true } : { ok: false, reason: 'op_conflict' };
    // A request composed against an older instruction must not overwrite a newer one: the caller re-reads and decides again.
    if (expectedGen !== this.intent.gen) return { ok: false, reason: 'stale_generation', currentGen: this.intent.gen };
    if (this.ops.size >= MAX_OPS) return { ok: false, reason: 'ledger_full' };
    this._append({ t: 'intent', mode, gen: this.intent.gen + 1, expectedGen, by: deviceId, opId, at: this.now() });
    return this.ops.get(opId).result;
  }

  /**
   * Gate every automatic action immediately before dispatch. Requires an existing active controller, its current
   * generation, a fresh heartbeat, no pending transfer and the current intent generation in AUTO.
   */
  authorizeAutomatic({ deviceId, controllerGeneration, intentGen }) {
    if (this.corrupt) return { allowed: false, reason: 'journal_corrupt' };
    if (this.fault) return { allowed: false, reason: 'journal_fault' };
    if (this.controllerId == null || !this._active(this.controllerId)) return { allowed: false, reason: 'no_controller' };
    if (deviceId !== this.controllerId || controllerGeneration !== this.generation) return { allowed: false, reason: 'not_controller' };
    if (this._lapsed()) return { allowed: false, reason: 'lease_lapsed' };
    if (this._transferLive()) return { allowed: false, reason: 'transfer_in_progress' };
    const age = this._age();
    if (age != null && age < 0) return { allowed: false, reason: 'clock_rollback' };
    if (!this._fresh()) return { allowed: false, reason: 'heartbeat_stale' };
    if (intentGen !== this.intent.gen) return { allowed: false, reason: 'stale_intent' };
    if (this.intent.mode !== 'AUTO') return { allowed: false, reason: 'manual_hold' };
    return { allowed: true };
  }
}

module.exports = { Authority, MODES, HEARTBEAT_FRESH_MS, TAKEOVER_STALE_MS, TRANSFER_TTL_MS, WORK_LEASE_MS, COLLECTOR_QUIET_MS };
