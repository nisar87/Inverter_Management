'use strict';
// Single-use, short-lived pairing codes. The code is the only secret in the QR; it is 128 random bits, kept only as a hash in
// memory (a restart cancels every outstanding code), good for one redemption and a few minutes. Redeeming one enrolls the
// phone through the authority and returns that phone's own credential once. No inverter, Tuya or OpenAI key is ever involved.
const crypto = require('crypto');

const TTL_MS = 5 * 60_000;
const MAX_OUTSTANDING = 4;
const FAIL_WINDOW_MS = 60_000;
const MAX_FAILS = 10;
const sha = (s) => crypto.createHash('sha256').update(s).digest('hex');
const CODE = /^[A-Za-z0-9_-]{22,64}$/;
const ID = /^[A-Za-z0-9_-]{8,64}$/;

class Pairing {
  constructor({ authority, now = Date.now }) { Object.assign(this, { authority, now }); this.codes = new Map(); this.fails = []; }

  _sweep() { const t = this.now(); for (const [h, c] of this.codes) if (c.expiresAt <= t) this.codes.delete(h); this.fails = this.fails.filter((f) => t - f < FAIL_WINDOW_MS); }

  /** `replace` re-enrolls an existing phone (reinstall, lost credential): its old credential dies on redemption. Owner only. */
  create({ createdBy, replace = null, name = '' }) {
    this._sweep();
    if (replace !== null && !ID.test(replace)) return { ok: false, reason: 'invalid_device' };
    if (this.codes.size >= MAX_OUTSTANDING) return { ok: false, reason: 'too_many_codes' };
    const code = crypto.randomBytes(16).toString('base64url');
    const expiresAt = this.now() + TTL_MS;
    this.codes.set(sha(code), { expiresAt, replace, createdBy, name: String(name).slice(0, 40) });
    return { ok: true, code, expiresAt, ttlSeconds: TTL_MS / 1000 };
  }

  cancelAll() { this.codes.clear(); return { ok: true }; }

  redeem({ code, deviceId, name = '' }) {
    this._sweep();
    if (this.fails.length >= MAX_FAILS) return { ok: false, reason: 'rate_limited' };
    const fail = (reason) => { this.fails.push(this.now()); return { ok: false, reason }; };
    if (typeof code !== 'string' || !CODE.test(code)) return fail('invalid_code');
    const h = sha(code); const c = this.codes.get(h);
    if (!c) return fail('invalid_code');
    this.codes.delete(h);                                      // single use: consumed before anything else can fail
    if (c.expiresAt <= this.now()) return fail('invalid_code');
    const id = c.replace || deviceId;
    if (typeof id !== 'string' || !ID.test(id)) return { ok: false, reason: 'invalid_device' };
    const label = String(name || c.name || '').slice(0, 40);
    if (c.replace) {
      const known = this.authority.isEnrolled(id);
      const r = known ? this.authority.rotate(id) : this.authority.enroll(id, label);
      return r.ok ? { ok: true, deviceId: id, token: r.token, role: r.role || (id === this.authority.controllerId ? 'controller' : 'viewer'), recovered: true } : r;
    }
    const r = this.authority.enroll(id, label);
    return r.ok ? { ok: true, deviceId: id, token: r.token, role: r.role } : r;
  }
}

module.exports = { Pairing, TTL_MS, MAX_OUTSTANDING, MAX_FAILS };
