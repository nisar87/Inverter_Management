'use strict';
// Passcode handling: salted scrypt hash, constant-time compare, login lockout, random session tokens.
const crypto = require('crypto');

function hashPasscode(passcode, salt = crypto.randomBytes(16)) {
  const hash = crypto.scryptSync(String(passcode), salt, 32);
  return `${salt.toString('hex')}:${hash.toString('hex')}`;
}

function verifyPasscode(passcode, stored) {
  if (typeof stored !== 'string' || !stored.includes(':')) return false;
  const [saltHex, hashHex] = stored.split(':');
  const expected = Buffer.from(hashHex, 'hex');
  const actual = crypto.scryptSync(String(passcode), Buffer.from(saltHex, 'hex'), expected.length);
  return expected.length === actual.length && crypto.timingSafeEqual(expected, actual);
}

const GLOBAL_MAX = 30;
function isLocalAddress(ip) {
  const a = String(ip || '').replace(/^::ffff:/, '');
  return a === '::1' || a === '127.0.0.1' || /^10\./.test(a) || /^192\.168\./.test(a) || /^172\.(1[6-9]|2\d|3[01])\./.test(a) || /^f[cd][0-9a-f]{2}:/i.test(a) || /^fe80:/i.test(a);
}

// Same schedule as the phone app: 5 wrong tries lock 1 minute, 6 lock 5 minutes, more lock 15 minutes.
function lockMillis(fails) {
  if (fails < 5) return 0;
  if (fails === 5) return 60_000;
  if (fails === 6) return 5 * 60_000;
  return 15 * 60_000;
}

class Sessions {
  constructor(ttlMs = 12 * 3600_000) { this.ttl = ttlMs; this.tokens = new Map(); this.fails = new Map(); }
  waitLeft(ip, now = Date.now()) {
    const f = this.fails.get(ip);
    return f ? Math.max(0, f.last + lockMillis(f.count) - now) : 0;
  }
  login(ip, passcode, stored, now = Date.now()) {
    this.prune(now);
    if (this.waitLeft(ip, now) > 0) return { ok: false, locked: true };
    // One overall limit (audit S-4): many addresses cannot add up to unlimited guesses. After GLOBAL_MAX wrong tries in an hour,
    // only addresses on the home network may try until the count drops.
    this.global = (this.global || []).filter(t => now - t < 3600_000);
    if (this.global.length >= GLOBAL_MAX && !isLocalAddress(ip)) return { ok: false, locked: true };
    if (!verifyPasscode(passcode, stored)) {
      this.global.push(now);
      const f = this.fails.get(ip) || { count: 0, last: 0 };
      this.fails.set(ip, { count: f.count + 1, last: now });
      return { ok: false, locked: false };
    }
    this.fails.delete(ip);
    const token = crypto.randomBytes(24).toString('hex');
    this.tokens.set(token, now + this.ttl);
    return { ok: true, token };
  }
  /** Removes expired sessions and old failed-try records so the maps do not grow forever. */
  prune(now = Date.now()) {
    for (const [t, exp] of this.tokens) if (exp < now) this.tokens.delete(t);
    if (this.readOnly) for (const [t, exp] of this.readOnly) if (exp < now) this.readOnly.delete(t);
    for (const [k, f] of this.fails) if (now - f.last > 24 * 3600_000) this.fails.delete(k);
  }
  /** A READ-ONLY token for the owner's own enrolled phone (its web view of the live page): it may only read the live data routes. */
  issueReadOnly(now = Date.now()) {
    this.prune(now);
    this.readOnly = this.readOnly || new Map();
    const token = crypto.randomBytes(24).toString('hex');
    this.readOnly.set(token, now + 24 * 3600_000);
    return token;
  }
  validReadOnly(token, now = Date.now()) {
    const exp = this.readOnly && this.readOnly.get(token);
    if (!exp) return false;
    if (exp < now) { this.readOnly.delete(token); return false; }
    return true;
  }
  valid(token, now = Date.now()) {
    const exp = this.tokens.get(token);
    if (!exp) return false;
    if (exp < now) { this.tokens.delete(token); return false; }
    return true;
  }
}

module.exports = { hashPasscode, verifyPasscode, lockMillis, Sessions };
