'use strict';
// Single-controller authority and shared manual intent for one installation.
// Exactly one enrolled device is the controller at a time. Everyone else is a viewer that can only REQUEST intent.
// Authority changes only by an explicit, two-step transfer or an explicit, acknowledged takeover; a silent or timed
// takeover never happens, because an old controller may still be acting on the home network.
// Every change is journaled before it takes effect. Generations fence stale actors: a controller, or an automatic
// action prepared before a newer user intent, is refused once the generation has moved on.
// Limit: fencing only binds actors that ask this host. A phone that switches equipment without consulting it cannot
// be stopped by software here, which is why standalone mode must keep exactly one controller.
const fs = require('fs');
const crypto = require('crypto');

const MODES = new Set(['AUTO', 'KEEP_ON', 'KEEP_OFF']);
const HEARTBEAT_FRESH_MS = 30_000;
const TAKEOVER_STALE_MS = 120_000;
const TRANSFER_TTL_MS = 5 * 60_000;
const MAX_OPS = 5000;

class Authority {
  constructor({ file, now = Date.now }) {
    this.file = file; this.now = now;
    this.devices = new Map();            // id -> { name, enrolledAt, revoked }
    this.controllerId = null; this.generation = 0;
    this.transfer = null;                // { from, to, nonce, at }
    this.intent = { mode: 'AUTO', gen: 0, by: null, opId: null, at: null };
    this.ops = new Map();                // opId -> stored result (idempotency)
    this.heartbeatAt = null;             // memory only: after a restart the controller is "unknown" until it speaks
    this._load();
  }

  _load() {
    if (!this.file || !fs.existsSync(this.file)) return;
    for (const line of fs.readFileSync(this.file, 'utf8').split('\n')) {
      if (!line.trim()) continue;
      let e; try { e = JSON.parse(line); } catch (err) { continue; }
      this._apply(e);
    }
  }

  _apply(e) {
    switch (e.t) {
      case 'enroll': this.devices.set(e.id, { name: e.name, enrolledAt: e.at, revoked: false }); break;
      case 'revoke': { const d = this.devices.get(e.id); if (d) d.revoked = true; if (this.controllerId === e.id) { this.controllerId = null; this.generation++; this.transfer = null; } break; }
      case 'controller': this.controllerId = e.id; this.generation = e.gen; this.transfer = null; break;
      case 'transfer': this.transfer = { from: e.from, to: e.to, nonce: e.nonce, at: e.at }; break;
      case 'transfer_cancel': this.transfer = null; break;
      case 'intent': this.intent = { mode: e.mode, gen: e.gen, by: e.by, opId: e.opId, at: e.at }; this._remember(e.opId, { ok: true, intent: { ...this.intent } }); break;
      default: break;
    }
  }

  _remember(opId, result) {
    this.ops.set(opId, result);
    if (this.ops.size > MAX_OPS) this.ops.delete(this.ops.keys().next().value);
  }

  _append(e) {
    if (this.file) {
      const fd = fs.openSync(this.file, 'a', 0o600);
      try { fs.writeSync(fd, JSON.stringify(e) + '\n'); fs.fsyncSync(fd); } finally { fs.closeSync(fd); }
    }
    this._apply(e);
  }

  _active(id) { const d = this.devices.get(id); return !!d && !d.revoked; }

  /** The first enrolled device becomes the controller; later ones are viewers until an explicit transfer. */
  enroll(id, name = '') {
    if (typeof id !== 'string' || !/^[A-Za-z0-9_-]{8,64}$/.test(id)) return { ok: false, reason: 'invalid_device' };
    if (this.devices.has(id) && !this.devices.get(id).revoked) return { ok: true, role: id === this.controllerId ? 'controller' : 'viewer' };
    this._append({ t: 'enroll', id, name: String(name).slice(0, 40), at: this.now() });
    if (!this.controllerId) { this._append({ t: 'controller', id, gen: this.generation + 1, at: this.now() }); return { ok: true, role: 'controller' }; }
    return { ok: true, role: 'viewer' };
  }

  revoke(id) {
    if (!this.devices.has(id)) return { ok: false, reason: 'unknown_device' };
    this._append({ t: 'revoke', id, at: this.now() });
    return { ok: true };
  }

  status() {
    const age = this.heartbeatAt == null ? null : this.now() - this.heartbeatAt;
    return {
      controllerId: this.controllerId, generation: this.generation,
      state: this.transfer ? 'transferring' : this.controllerId ? 'active' : 'vacant',
      heartbeatAgeMs: age,
      // Unknown after a restart or before the first heartbeat; never presumed healthy.
      controllerHealthy: this.controllerId != null && age != null && age <= HEARTBEAT_FRESH_MS && !this.transfer,
      intent: { ...this.intent },
    };
  }

  heartbeat(id, generation) {
    if (id !== this.controllerId || generation !== this.generation) return { ok: false, reason: 'not_controller' };
    this.heartbeatAt = this.now();
    return { ok: true };
  }

  /** Step 1, by the current controller: it stops acting for the new generation until the target accepts or it cancels. */
  beginTransfer(from, to) {
    if (from !== this.controllerId) return { ok: false, reason: 'not_controller' };
    if (!this._active(to) || to === from) return { ok: false, reason: 'invalid_target' };
    if (this.transfer) return { ok: false, reason: 'transfer_in_progress' };
    const nonce = crypto.randomBytes(12).toString('hex');
    this._append({ t: 'transfer', from, to, nonce, at: this.now() });
    return { ok: true, nonce };
  }

  /** Step 2, by the target, with the nonce. The generation increments, fencing the previous controller. */
  acceptTransfer(to, nonce) {
    const t = this.transfer;
    if (!t || t.to !== to || t.nonce !== nonce) return { ok: false, reason: 'no_matching_transfer' };
    if (this.now() - t.at > TRANSFER_TTL_MS) { this._append({ t: 'transfer_cancel', at: this.now() }); return { ok: false, reason: 'expired' }; }
    this._append({ t: 'controller', id: to, gen: this.generation + 1, at: this.now() });
    this.heartbeatAt = null;
    return { ok: true, generation: this.generation };
  }

  cancelTransfer(by) {
    if (!this.transfer || (by !== this.transfer.from && by !== this.transfer.to)) return { ok: false, reason: 'no_transfer' };
    this._append({ t: 'transfer_cancel', at: this.now() });
    return { ok: true };
  }

  /**
   * Explicit takeover for a controller that cannot hand over. Needs an acknowledgement and a controller that has been
   * silent for a while, and it is still never automatic. The caller must make sure the old phone is off or stopped.
   */
  takeover(to, { acknowledged } = {}) {
    if (acknowledged !== true) return { ok: false, reason: 'acknowledgement_required' };
    if (!this._active(to)) return { ok: false, reason: 'invalid_target' };
    if (to === this.controllerId) return { ok: false, reason: 'already_controller' };
    const age = this.heartbeatAt == null ? Infinity : this.now() - this.heartbeatAt;
    if (this.controllerId && !this.transfer && age < TAKEOVER_STALE_MS) return { ok: false, reason: 'controller_recently_active' };
    this._append({ t: 'controller', id: to, gen: this.generation + 1, at: this.now() });
    this.heartbeatAt = null;
    return { ok: true, generation: this.generation };
  }

  /** Any enrolled device may record the owner's intent. Idempotent by opId. Keep ON / Keep OFF never expire. */
  submitIntent({ deviceId, opId, mode }) {
    if (!this._active(deviceId)) return { ok: false, reason: 'not_enrolled' };
    if (typeof opId !== 'string' || !/^[A-Za-z0-9_-]{8,64}$/.test(opId) || !MODES.has(mode)) return { ok: false, reason: 'invalid' };
    const seen = this.ops.get(opId);
    if (seen) return { ...seen, duplicate: true };
    this._append({ t: 'intent', mode, gen: this.intent.gen + 1, by: deviceId, opId, at: this.now() });
    return this.ops.get(opId);
  }

  /**
   * Gate every automatic action, checked immediately before dispatch. An action prepared under an older intent or an
   * older controller generation is refused, and AUTO is the only mode that permits automatic switching.
   */
  authorizeAutomatic({ deviceId, controllerGeneration, intentGen }) {
    if (deviceId !== this.controllerId || controllerGeneration !== this.generation) return { allowed: false, reason: 'not_controller' };
    if (this.transfer) return { allowed: false, reason: 'transfer_in_progress' };
    if (intentGen !== this.intent.gen) return { allowed: false, reason: 'stale_intent' };
    if (this.intent.mode !== 'AUTO') return { allowed: false, reason: 'manual_hold' };
    return { allowed: true };
  }
}

module.exports = { Authority, MODES, HEARTBEAT_FRESH_MS, TAKEOVER_STALE_MS, TRANSFER_TTL_MS };
