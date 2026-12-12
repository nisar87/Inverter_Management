'use strict';
// Central monthly spending ledger for the optional read-only AI advisor.
// Amounts are integer micro-dollars. A reservation is journaled and fsynced BEFORE any provider call, so a crash,
// timeout or restart can never lose a charge. Outcomes that are not known stay charged at the reserved worst case.
// The ledger is an application cap; it is not the provider's balance or invoice.
const { acquireLock, loadAndRepair, appendDurable } = require('./journal');

const DEFAULT_CAP_MICRO_USD = 500_000; // US$0.50 per month, owner-configurable
const MAX_CAP_MICRO_USD = 100_000_000;  // refuse an accidental or malicious absurd cap

const monthOf = (ms) => new Date(ms + 5 * 3600_000).toISOString().slice(0, 7); // Asia/Karachi has no DST

function estimateMicroUsd({ inputTokens, maxOutputTokens, inputUsdPerMTok, outputUsdPerMTok }) {
  const ok = (v) => Number.isFinite(v) && v >= 0;
  if (![inputTokens, maxOutputTokens, inputUsdPerMTok, outputUsdPerMTok].every(ok)) throw new Error('Invalid cost inputs');
  // USD per million tokens equals micro-USD per token; round up so the estimate is never low.
  return Math.ceil(inputTokens * inputUsdPerMTok + maxOutputTokens * outputUsdPerMTok);
}

const validCap = (v) => Number.isInteger(v) && v >= 0 && v <= MAX_CAP_MICRO_USD;
const MONTH = /^\d{4}-(0[1-9]|1[0-2])$/;

class AiBudget {
  /**
   * @param capMicroUsd initial cap. When given it is also a hard ceiling that setCap cannot exceed, so an explicit 0
   *        disables spending. Omitted: the default cap applies and the owner may lower it, never raise it above that default.
   */
  constructor({ file, now = Date.now, capMicroUsd }) {
    if (capMicroUsd !== undefined && !validCap(capMicroUsd)) throw new Error('Invalid initial cap');
    this.file = file; this.now = now;
    this.ceiling = capMicroUsd === undefined ? DEFAULT_CAP_MICRO_USD : capMicroUsd; // the server decides a higher limit (AI_CAP_MICRO_USD), never a request
    this.configuredCap = capMicroUsd === undefined ? DEFAULT_CAP_MICRO_USD : capMicroUsd;
    this.entries = new Map();   // id -> { key, month, reserved, actual, status }
    this.reports = new Map();   // key -> cached report
    this.keys = new Map();      // key -> id of the entry that owns it (in flight or settled)
    this.seq = 0;
    this.suspended = null;      // reason string once spending is stopped
    this.corrupt = null;
    this.fault = false;
    this.lock = null;
    this._load();
  }

  /** The cap in force: the owner's journaled choice, never above the configured ceiling. */
  get cap() { return Math.min(this.configuredCap, this.ceiling); }

  close() { if (this.lock) { this.lock.release(); this.lock = null; } }

  _load() {
    if (!this.file) return;
    this.lock = acquireLock(this.file);
    const { events, corrupt } = loadAndRepair(this.file);
    if (corrupt) this.corrupt = corrupt;
    for (const e of events) {
      const bad = this._validate(e);
      if (bad) { this.corrupt = `invalid record: ${bad}`; break; }
      this._apply(e);
    }
    // Anything still reserved after a restart has an unknown outcome and keeps its worst-case charge.
    for (const v of this.entries.values()) if (v.status === 'open') v.status = 'unknown';
  }

  _validate(e) {
    const t = Number.isFinite(e.at) && e.at >= 0;
    if (!t) return 'bad time';
    switch (e.t) {
      case 'cap': return validCap(e.capMicroUsd) ? null : 'cap';
      case 'suspend': return typeof e.reason === 'string' && e.reason.length <= 80 ? null : 'suspend';
      case 'resume': return this.suspended ? null : 'resume without suspension';
      case 'reserve':
        if (!Number.isInteger(e.n) || e.n !== this.seq + 1 || e.id !== `r${e.n}` || this.entries.has(e.id)) return 'reserve sequence';
        if (typeof e.key !== 'string' || !e.key || e.key.length > 64 || !MONTH.test(e.month) || !Number.isInteger(e.microUsd) || e.microUsd <= 0) return 'reserve fields';
        return null;
      case 'settle': {
        const v = this.entries.get(e.id);
        if (!v || (v.status !== 'open' && v.status !== 'unknown') || !Number.isInteger(e.actualMicroUsd) || e.actualMicroUsd < 0) return 'settle';
        return null;
      }
      case 'fail': {
        const v = this.entries.get(e.id);
        return v && v.status === 'open' && typeof e.charged === 'boolean' ? null : 'fail';
      }
      case 'report': {
        const owner = this.keys.get(e.key);
        return owner && this.entries.get(owner).status === 'settled' && e.report && typeof e.report === 'object' ? null : 'report';
      }
      default: return 'unknown record type';
    }
  }

  _apply(e) {
    if (e.t === 'cap') this.configuredCap = e.capMicroUsd;
    else if (e.t === 'suspend') this.suspended = e.reason;
    else if (e.t === 'resume') this.suspended = null;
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

  /** Validate, make durable, then apply. After an uncertain write everything stops until a restart re-reads the file. */
  _append(e) {
    if (this.fault) throw new Error('AI ledger is faulted: restart required');
    const bad = this._validate(e);
    if (bad) throw new Error('refused invalid record: ' + bad);
    if (this.file) {
      try { appendDurable(this.file, e); }
      catch (err) { if (err.uncertain) this.fault = true; throw err; }
    }
    this._apply(e);
  }

  /** Stops all further spending, durably, until the owner resumes. Used when real usage exceeds what was reserved. */
  suspend(reason) { if (!this.suspended) this._append({ t: 'suspend', reason: String(reason).slice(0, 80), at: this.now() }); }
  resume() { if (this.suspended) this._append({ t: 'resume', at: this.now() }); }

  setCap(microUsd) {
    if (!validCap(microUsd) || microUsd > this.ceiling) throw new Error('Invalid cap');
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

  /** Cached reports, newest period first. Reports are text from the advisor, never commands. */
  listReports(limit = 60) {
    return [...this.reports.entries()].map(([key, report]) => ({ key, report })).sort((a, b) => (a.report.generatedAt < b.report.generatedAt ? 1 : -1)).slice(0, limit);
  }

  remaining() { return Math.max(0, this.cap - this.spent()); }

  /** @returns {{ok:true,id:string}|{ok:false,reason:string,report?:object}} */
  reserve(key, microUsd) {
    if (this.corrupt) return { ok: false, reason: 'ledger_corrupt' };
    if (this.fault) return { ok: false, reason: 'ledger_fault' };
    if (this.suspended) return { ok: false, reason: 'suspended' };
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

/**
 * Upper bound on input tokens. Byte-level tokenizers never produce more tokens than bytes, so the UTF-8 byte length is a
 * safe ceiling; a fixed margin covers message framing. Deliberately high: real usage reconciles the charge afterwards.
 */
const FRAMING_TOKENS = 128;
function inputTokenCeiling(...texts) {
  return texts.reduce((n, t) => n + Buffer.byteLength(String(t), 'utf8'), 0) + FRAMING_TOKENS;
}

module.exports = { AiBudget, validCap, MAX_CAP_MICRO_USD, estimateMicroUsd, inputTokenCeiling, monthOf, DEFAULT_CAP_MICRO_USD };
