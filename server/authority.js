'use strict';
// Single-controller authority and shared manual intent for one installation.
// Identity: every phone holds a random credential issued once by the owner at enrollment. Only its SHA-256 hash is
// stored. Callers are identified by that credential (authenticate()), never by an id they claim in a request body.
// Exactly one enrolled device is the controller. Viewers can only REQUEST intent. Authority changes only by an
// explicit two-step transfer or an owner-acknowledged takeover; nothing is automatic. Every change is journaled before
// it takes effect, and generations fence stale actors.
// Limit: fencing only binds actors that ask this host. A phone that switches equipment without consulting it cannot be
// stopped from here, so standalone mode must keep exactly one controller. This module never switches equipment.
const fs = require('fs');
const crypto = require('crypto');

const MODES = new Set(['AUTO', 'KEEP_ON', 'KEEP_OFF']);
const HEARTBEAT_FRESH_MS = 30_000;
const TAKEOVER_STALE_MS = 120_000;
const TRANSFER_TTL_MS = 5 * 60_000;
const MAX_OPS = 200_000;
const ID = /^[A-Za-z0-9_-]{8,64}$/;
const sha = (s) => crypto.createHash('sha256').update(String(s)).digest('hex');

class Authority {
  constructor({ file, now = Date.now }) {
    this.file = file; this.now = now;
    this.startedAt = now();
    this.devices = new Map();            // id -> { name, enrolledAt, revoked, tokenHash }
    this.byToken = new Map();            // tokenHash -> id (active devices only)
    this.controllerId = null; this.generation = 0;
    this.transfer = null;                // { from, to, nonce, at }
    this.intent = { mode: 'AUTO', gen: 0, by: null, opId: null, at: null };
    this.ops = new Map();                // opId -> { fp, result }  durable: replayed from the journal, never evicted
    this.heartbeatAt = null;             // memory only: after a restart the controller is "unknown" until it speaks
    this.corrupt = false;
    this._load();
  }

  _load() {
    if (!this.file || !fs.existsSync(this.file)) return;
    const lines = fs.readFileSync(this.file, 'utf8').split('\n');
    lines.forEach((line, i) => {
      if (!line.trim()) return;
      let e;
      try { e = JSON.parse(line); } catch (err) {
        // Only a torn final line is tolerated. Damage in the middle means authority state cannot be trusted.
        if (i < lines.length - 1 && lines.slice(i + 1).some((l) => l.trim())) this.corrupt = true;
        return;
      }
      this._apply(e);
    });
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
        if (this.transfer && (this.transfer.from === e.id || this.transfer.to === e.id)) this.transfer = null;
        if (this.controllerId === e.id) { this.controllerId = null; this.generation++; this.heartbeatAt = null; }
        break;
      }
      case 'controller': this.controllerId = e.id; this.generation = e.gen; this.transfer = null; break;
      case 'transfer': this.transfer = { from: e.from, to: e.to, nonce: e.nonce, at: e.at }; break;
      case 'transfer_cancel': this.transfer = null; break;
      case 'intent':
        this.intent = { mode: e.mode, gen: e.gen, by: e.by, opId: e.opId, at: e.at };
        this.ops.set(e.opId, { fp: `${e.by}|${e.mode}`, result: { ok: true, intent: { ...this.intent } } });
        break;
      default: break;
    }
  }

  _append(e) {
    if (this.file) {
      // A failed write throws before any state changes, so nothing is acted on that was not made durable.
      const fd = fs.openSync(this.file, 'a', 0o600);
      try { fs.writeSync(fd, JSON.stringify(e) + '\n'); fs.fsyncSync(fd); } finally { fs.closeSync(fd); }
    }
    this._apply(e);
  }

  _active(id) { const d = this.devices.get(id); return !!d && !d.revoked; }
  _guard() { return this.corrupt ? { ok: false, reason: 'journal_corrupt' } : null; }

  /** Resolve a presented credential to a device id, or null. Revoked and rotated credentials stop working at once. */
  authenticate(token) {
    if (this.corrupt || typeof token !== 'string' || token.length < 32 || token.length > 128) return null;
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

  _age() {
    if (this.heartbeatAt == null) return null;
    return this.now() - this.heartbeatAt;                // negative after a clock rollback: treated as not fresh
  }
  _fresh() { const a = this._age(); return a != null && a >= 0 && a <= HEARTBEAT_FRESH_MS; }

  status() {
    return {
      controllerId: this.controllerId, generation: this.generation,
      state: this.corrupt ? 'journal_corrupt' : this.transfer ? 'transferring' : this.controllerId ? 'active' : 'vacant',
      heartbeatAgeMs: this._age(),
      controllerHealthy: !this.corrupt && this.controllerId != null && this._fresh() && !this.transfer,
      intent: { ...this.intent },
    };
  }

  heartbeat(id, generation) {
    const g = this._guard(); if (g) return g;
    if (this.controllerId == null || id !== this.controllerId || generation !== this.generation) return { ok: false, reason: 'not_controller' };
    this.heartbeatAt = this.now();
    return { ok: true };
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
    this.heartbeatAt = null;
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
      if (age == null && this.now() - this.startedAt < TAKEOVER_STALE_MS) return { ok: false, reason: 'controller_status_unknown' };
    }
    this._append({ t: 'controller', id: to, gen: this.generation + 1, at: this.now() });
    this.heartbeatAt = null;
    return { ok: true, generation: this.generation };
  }

  /** Authenticated device records the owner's intent. Idempotent by opId; the same opId with different content is refused. */
  submitIntent({ deviceId, opId, mode }) {
    const g = this._guard(); if (g) return g;
    if (!this._active(deviceId)) return { ok: false, reason: 'not_enrolled' };
    if (typeof opId !== 'string' || !ID.test(opId) || !MODES.has(mode)) return { ok: false, reason: 'invalid' };
    const fp = `${deviceId}|${mode}`;
    const seen = this.ops.get(opId);
    if (seen) return seen.fp === fp ? { ...seen.result, duplicate: true } : { ok: false, reason: 'op_conflict' };
    if (this.ops.size >= MAX_OPS) return { ok: false, reason: 'ledger_full' };
    this._append({ t: 'intent', mode, gen: this.intent.gen + 1, by: deviceId, opId, at: this.now() });
    return this.ops.get(opId).result;
  }

  /**
   * Gate every automatic action immediately before dispatch. Requires an existing active controller, its current
   * generation, a fresh heartbeat, no pending transfer and the current intent generation in AUTO.
   */
  authorizeAutomatic({ deviceId, controllerGeneration, intentGen }) {
    if (this.corrupt) return { allowed: false, reason: 'journal_corrupt' };
    if (this.controllerId == null || !this._active(this.controllerId)) return { allowed: false, reason: 'no_controller' };
    if (deviceId !== this.controllerId || controllerGeneration !== this.generation) return { allowed: false, reason: 'not_controller' };
    if (this._transferLive()) return { allowed: false, reason: 'transfer_in_progress' };
    const age = this._age();
    if (age != null && age < 0) return { allowed: false, reason: 'clock_rollback' };
    if (!this._fresh()) return { allowed: false, reason: 'heartbeat_stale' };
    if (intentGen !== this.intent.gen) return { allowed: false, reason: 'stale_intent' };
    if (this.intent.mode !== 'AUTO') return { allowed: false, reason: 'manual_hold' };
    return { allowed: true };
  }
}

module.exports = { Authority, MODES, HEARTBEAT_FRESH_MS, TAKEOVER_STALE_MS, TRANSFER_TTL_MS };
