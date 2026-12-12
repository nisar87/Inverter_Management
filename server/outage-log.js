'use strict';
// Append-only outage and recovery record. Nothing here talks to a device, the cloud or the equipment; callers report
// whether a source answered (observe) and this module keeps the record.
// Owner rule: an unreachable source proves nothing about WHY. It is not proof that the grid is off, the breaker is off,
// usage is zero or authorization expired. So every outage opens with cause 'suspected' and a fixed, neutral reason; it
// only becomes 'confirmed' when a caller states a reason from real evidence through confirm(). The record never
// guesses a cause on its own.
// Flapping is debounced per source: an outage opens after failuresToOpen failures in a row and closes after
// successesToClose successes in a row. The start time is the first failure of the streak, the end time the first
// success of the closing streak. Exactly one event is sent per outage when it opens and one when it closes.
// Limit: the streak counters live in memory only. After a restart an open outage stays open (it is in the journal) and
// needs a fresh run of successes to close.
const crypto = require('crypto');
const { acquireLock, loadAndRepair, appendDurable } = require('./journal');

const SRC = /^[a-z][a-z0-9_-]{0,23}$/;
const KEEP_CLOSED = 20;
const text = (v, n = 120) => String(v == null ? '' : v).replace(/[\r\n\t]+/g, ' ').trim().slice(0, n);

class OutageLog {
  /**
   * @param onEvent optional function(event) called after the record is durable: { type: 'outage_open'|'outage_closed', outage }
   */
  constructor({ file = null, now = Date.now, failuresToOpen = 3, successesToClose = 2, onEvent = null } = {}) {
    if (!Number.isInteger(failuresToOpen) || failuresToOpen < 1) throw new Error('failuresToOpen must be a whole number >= 1');
    if (!Number.isInteger(successesToClose) || successesToClose < 1) throw new Error('successesToClose must be a whole number >= 1');
    this.file = file; this.now = now; this.failuresToOpen = failuresToOpen; this.successesToClose = successesToClose;
    this.onEvent = onEvent;
    this.open = new Map();        // source -> outage
    this.closed = [];             // last KEEP_CLOSED closed outages, oldest first
    this.streaks = new Map();     // source -> { fails, firstFailAt, oks, firstOkAt }
    this.fault = null; this.lock = null;
    if (file) {
      this.lock = acquireLock(file);
      const r = loadAndRepair(file);
      if (r.corrupt) { this.lock.release(); throw new Error('Outage journal is corrupt: ' + r.corrupt); }
      for (const e of r.events) this._apply(e);
    }
  }

  close() { if (this.lock) { this.lock.release(); this.lock = null; } }

  _apply(e) {
    if (e.t === 'open') {
      this.open.set(e.source, { id: e.id, source: e.source, startedAt: e.at, endedAt: null, durationMs: null,
        cause: { status: 'suspected', reason: e.reason }, recovery: null });
    } else if (e.t === 'cause') {
      const o = this.open.get(e.source);
      if (o && o.id === e.id) o.cause = { status: 'confirmed', reason: e.reason, at: e.at };
    } else if (e.t === 'close') {
      const o = this.open.get(e.source);
      if (!o || o.id !== e.id) return;
      this.open.delete(e.source);
      o.endedAt = e.at; o.durationMs = Math.max(0, e.at - o.startedAt); o.recovery = { successes: e.successes, recordedAt: e.recordedAt };
      this.closed.push(o);
      if (this.closed.length > KEEP_CLOSED) this.closed.shift();
    }
  }

  _write(e) {
    if (this.fault) throw new Error('outage log is in fault: restart to re-read the journal');
    if (this.file) {
      try { appendDurable(this.file, e); } catch (err) { if (err.uncertain) this.fault = 'uncertain write'; throw err; }
    }
    this._apply(e);
  }

  _notify(type, outage) {
    if (!this.onEvent) return;
    try { this.onEvent({ type, outage: { ...outage, cause: { ...outage.cause } } }); } catch (e) { /* a broken listener must not break the record */ }
  }

  /**
   * Report one check of a source. ok = it answered. Returns { ok, event? } where event is 'outage_open' or 'outage_closed'
   * only on the call that changed state, or { ok: false, reason } when nothing was recorded.
   */
  observe(source, ok, { reason } = {}) {
    if (typeof source !== 'string' || !SRC.test(source)) return { ok: false, reason: 'bad_source' };
    if (this.fault) return { ok: false, reason: 'log_fault' };
    const t = this.now();
    const s = this.streaks.get(source) || { fails: 0, firstFailAt: 0, oks: 0, firstOkAt: 0 };
    this.streaks.set(source, s);
    const o = this.open.get(source);
    try {
      if (!ok) {
        s.oks = 0;
        if (s.fails === 0) s.firstFailAt = t;
        s.fails++;
        if (!o && s.fails >= this.failuresToOpen) {
          // Neutral on purpose: the caller's wording is only kept as the symptom, never as a cause.
          const symptom = text(reason) || 'no answer';
          this._write({ t: 'open', id: crypto.randomBytes(6).toString('hex'), source, at: s.firstFailAt, recordedAt: t,
            reason: 'source did not answer (' + symptom + '); cause not known' });
          this._notify('outage_open', this.open.get(source));
          return { ok: true, event: 'outage_open' };
        }
      } else {
        s.fails = 0;
        if (o) {
          if (s.oks === 0) s.firstOkAt = t;
          s.oks++;
          if (s.oks >= this.successesToClose) {
            this._write({ t: 'close', id: o.id, source, at: s.firstOkAt, recordedAt: t, successes: s.oks });
            s.oks = 0;
            const done = this.closed[this.closed.length - 1];
            this._notify('outage_closed', done);
            return { ok: true, event: 'outage_closed' };
          }
        }
      }
    } catch (err) { return { ok: false, reason: 'write_failed' }; }
    return { ok: true };
  }

  /** Record that a cause is confirmed. Needs a reason that names real evidence; this module cannot judge it. */
  confirm(source, reason) {
    const o = this.open.get(source);
    if (!o) return { ok: false, reason: 'no_open_outage' };
    const why = text(reason);
    if (!why) return { ok: false, reason: 'reason_required' };
    try { this._write({ t: 'cause', id: o.id, source, at: this.now(), reason: why }); } catch (err) { return { ok: false, reason: 'write_failed' }; }
    return { ok: true };
  }

  status() {
    const copy = (o) => ({ ...o, cause: { ...o.cause }, recovery: o.recovery ? { ...o.recovery } : null });
    return {
      open: [...this.open.values()].map(copy),
      recent: this.closed.slice(-KEEP_CLOSED).map(copy),
      fault: this.fault,
      note: 'cause is only "confirmed" when evidence was recorded; an unreachable source alone proves nothing about the grid, breaker, usage or authorization',
    };
  }
}

module.exports = { OutageLog, KEEP_CLOSED };
