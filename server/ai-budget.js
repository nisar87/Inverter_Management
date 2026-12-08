'use strict';
// Central monthly spending ledger for the optional read-only AI advisor.
// Amounts are integer micro-dollars. A reservation is journaled and fsynced BEFORE any provider call, so a crash,
// timeout or restart can never lose a charge. Outcomes that are not known stay charged at the reserved worst case.
// The ledger is an application cap; it is not the provider's balance or invoice.
const fs = require('fs');

const DEFAULT_CAP_MICRO_USD = 500_000; // US$0.50 per month, owner-configurable
const MAX_CAP_MICRO_USD = 100_000_000;  // refuse an accidental or malicious absurd cap

const monthOf = (ms) => new Date(ms + 5 * 3600_000).toISOString().slice(0, 7); // Asia/Karachi has no DST

function estimateMicroUsd({ inputTokens, maxOutputTokens, inputUsdPerMTok, outputUsdPerMTok }) {
  const ok = (v) => Number.isFinite(v) && v >= 0;
  if (![inputTokens, maxOutputTokens, inputUsdPerMTok, outputUsdPerMTok].every(ok)) throw new Error('Invalid cost inputs');
  // USD per million tokens equals micro-USD per token; round up so the estimate is never low.
  return Math.ceil(inputTokens * inputUsdPerMTok + maxOutputTokens * outputUsdPerMTok);
}

class AiBudget {
  constructor({ file, now = Date.now, capMicroUsd = DEFAULT_CAP_MICRO_USD }) {
    this.file = file; this.now = now;
    this.cap = capMicroUsd;
    this.entries = new Map();   // id -> { key, month, reserved, actual, status }
    this.reports = new Map();   // key -> cached report
    this.keys = new Map();      // key -> id of the entry that owns it (in flight or settled)
    this.seq = 0;
    this._load();
  }

  _load() {
    if (!this.file || !fs.existsSync(this.file)) return;
    for (const line of fs.readFileSync(this.file, 'utf8').split('\n')) {
      if (!line.trim()) continue;
      let e; try { e = JSON.parse(line); } catch (err) { continue; } // a torn final line is ignored, never trusted
      this._apply(e);
    }
    // Anything still reserved after a restart has an unknown outcome and keeps its worst-case charge.
    for (const v of this.entries.values()) if (v.status === 'open') v.status = 'unknown';
  }

  _apply(e) {
    if (e.t === 'cap') this.cap = e.capMicroUsd;
    else if (e.t === 'reserve') {
      this.entries.set(e.id, { key: e.key, month: e.month, reserved: e.microUsd, actual: null, status: 'open' });
      this.keys.set(e.key, e.id); this.seq = Math.max(this.seq, e.n || 0);
    } else if (e.t === 'settle') {
      const v = this.entries.get(e.id); if (v) { v.actual = e.actualMicroUsd; v.status = 'settled'; }
    } else if (e.t === 'fail') {
      const v = this.entries.get(e.id);
      if (v) { v.status = e.charged ? 'unknown' : 'failed'; this.keys.get(v.key) === e.id && !e.charged && this.keys.delete(v.key); }
    } else if (e.t === 'report') this.reports.set(e.key, e.report);
  }

  _append(e) {
    this._apply(e);
    if (!this.file) return;
    const fd = fs.openSync(this.file, 'a', 0o600);
    try { fs.writeSync(fd, JSON.stringify(e) + '\n'); fs.fsyncSync(fd); } finally { fs.closeSync(fd); }
  }

  setCap(microUsd) {
    if (!Number.isInteger(microUsd) || microUsd < 0 || microUsd > MAX_CAP_MICRO_USD) throw new Error('Invalid cap');
    this._append({ t: 'cap', capMicroUsd: microUsd, at: this.now() });
  }

  spent(month = monthOf(this.now())) {
    let total = 0;
    for (const v of this.entries.values()) {
      if (v.month !== month || v.status === 'failed') continue;
      // Settled spend uses the provider's reported usage, but never less than zero and never above the reservation
      // unless the provider reported more (then the larger real figure is charged).
      total += v.status === 'settled' && v.actual != null ? v.actual : v.reserved;
    }
    return total;
  }

  remaining() { return Math.max(0, this.cap - this.spent()); }

  /** @returns {{ok:true,id:string}|{ok:false,reason:string,report?:object}} */
  reserve(key, microUsd) {
    if (typeof key !== 'string' || !key || !Number.isInteger(microUsd) || microUsd <= 0) return { ok: false, reason: 'invalid' };
    if (this.reports.has(key)) return { ok: false, reason: 'cached', report: this.reports.get(key) };
    const owner = this.keys.get(key);
    if (owner) {
      // One paid attempt per report period: an earlier attempt that is open, unknown or already paid for is not repeated.
      const status = this.entries.get(owner).status;
      if (status === 'open') return { ok: false, reason: 'in_flight' };
      if (status === 'unknown') return { ok: false, reason: 'unknown_outcome' };
      if (status === 'settled') return { ok: false, reason: 'already_attempted' };
    }
    if (this.spent() + microUsd > this.cap) return { ok: false, reason: 'over_cap' };
    const n = this.seq + 1, id = `r${n}`;
    this._append({ t: 'reserve', n, id, key, month: monthOf(this.now()), microUsd, at: this.now() });
    return { ok: true, id };
  }

  settle(id, actualMicroUsd, report) {
    const v = this.entries.get(id);
    if (!v || v.status === 'settled') return;
    if (!Number.isInteger(actualMicroUsd) || actualMicroUsd < 0) throw new Error('Invalid usage');
    this._append({ t: 'settle', id, actualMicroUsd, at: this.now() });
    if (report !== undefined) this._append({ t: 'report', key: v.key, report, at: this.now() });
  }

  /** charged=true when the request may have reached the provider (timeout, dropped connection). */
  fail(id, charged) {
    const v = this.entries.get(id);
    if (!v || v.status === 'settled') return;
    this._append({ t: 'fail', id, charged: !!charged, at: this.now() });
  }
}

module.exports = { AiBudget, estimateMicroUsd, monthOf, DEFAULT_CAP_MICRO_USD };
