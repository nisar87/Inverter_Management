'use strict';
// Server-side energy ledger (requirement P06). Source-agnostic: LAN, REST and MQTT readings of the same cumulative counter all
// come through ingest(). Nothing here talks to a device or operates equipment.
//
// Counter unit: hundredths of kWh (integers, as in the app's MeterLedger). One unit = 10 Wh.
// Rules:
//  - every reading is written to an append-only journal first (raw value, source, times, decision): the audit trail;
//  - the same reading arriving twice, or from two sources, is counted once (duplicate / same value);
//  - an older reading arriving late is kept in the journal but never changes totals (late);
//  - a decrease (including a drop to zero) or an implausibly large rise is held aside (quarantine), never counted at once:
//      * if the next reading shows it was a glitch, it is discarded;
//      * if the next reading continues from it, a counter reset or a real jump is confirmed. A reset leaves an UNKNOWN span
//        (consumption between the last good reading and the reset cannot be known) that is never shown as zero; a real jump
//        is kept as RECOVERED consumption, so legitimate use is not lost;
//  - a gap longer than gapMs between good readings is a RECOVERED total: the amount is exact, its time distribution is not;
//  - totals for a period report exact, recovered, estimated (partial overlap spread by time) and unknown separately, and say
//    "unavailable" instead of zero when nothing covers the period.
const fs = require('fs');
const { acquireLock, loadAndRepair, appendDurable } = require('./journal');

const SRC = /^[a-z][a-z0-9_-]{0,23}$/;
const STREAM = /^[A-Za-z0-9_-]{1,64}$/;

class EnergyLedger {
  constructor({ file = null, maxPowerW = 20000, gapMs = 10 * 60_000, tzOffsetMin = 300 } = {}) {
    this.file = file; this.maxPowerW = maxPowerW; this.gapMs = gapMs; this.tzOffsetMin = tzOffsetMin;
    this.streams = new Map(); this.keys = new Set(); this.fault = null; this.lock = null;
    if (file) {
      this.lock = acquireLock(file);
      const r = loadAndRepair(file);
      if (r.corrupt) { this.lock.release(); throw new Error('Energy journal is corrupt: ' + r.corrupt); }
      for (const e of r.events) if (e.type === 'reading') this._apply(e, false);
    }
  }

  close() { if (this.lock) this.lock.release(); }

  _s(id) {
    if (!this.streams.has(id)) this.streams.set(id, { last: null, pending: null, segments: [], anomalies: [], counts: {} });
    return this.streams.get(id);
  }

  plausible(delta, dtMs) {
    if (!Number.isInteger(delta) || delta < 0) return false;
    const wh = delta * 10, allowed = this.maxPowerW * (Math.max(dtMs, 0) / 3_600_000) + 20;
    return wh <= allowed;
  }

  _seg(s, t0, t1, delta, kind) {
    const prev = s.segments[s.segments.length - 1];
    if (delta === 0 && kind === 'exact' && prev && prev.kind === 'exact' && prev.delta === 0 && prev.t1 === t0) { prev.t1 = t1; return; }
    s.segments.push({ t0, t1, delta, kind });
  }

  _accept(s, counter, t) {
    const prev = s.last;
    if (!prev) { s.last = { counter, t }; return; }
    this._seg(s, prev.t, t, counter - prev.counter, t - prev.t <= this.gapMs ? 'exact' : 'recovered');
    s.last = { counter, t };
  }

  _note(s, status) { s.counts[status] = (s.counts[status] || 0) + 1; return status; }

  // Returns {status, reason?}. status is one of: first, counted, same, duplicate, late, quarantined, glitch_discarded,
  // reset_confirmed, jump_confirmed, rejected.
  _apply(e, writing) {
    const s = this._s(e.stream), t = Number.isFinite(e.deviceTs) ? e.deviceTs : e.recvTs, c = e.counter;
    if (this.keys.has(e.key)) return { status: this._note(s, 'duplicate') };
    this.keys.add(e.key);
    const prev = s.last;
    if (!prev) { s.last = { counter: c, t }; return { status: this._note(s, 'first') }; }
    if (t < prev.t) return { status: this._note(s, 'late') };
    if (t === prev.t) return c === prev.counter ? { status: this._note(s, 'duplicate') } : { status: this._note(s, 'conflict'), reason: 'same_time_different_value' };

    const pend = s.pending;
    if (pend) {
      s.pending = null;
      if (pend.reason === 'jump') {
        if (this.plausible(c - prev.counter, t - prev.t)) { s.anomalies.push({ t: pend.t, kind: 'jump_discarded', from: prev.counter, to: pend.counter }); return this._after(s, c, t, 'glitch_discarded'); }
        if (this.plausible(c - pend.counter, t - pend.t)) {
          this._seg(s, prev.t, pend.t, pend.counter - prev.counter, 'recovered');
          s.last = { counter: pend.counter, t: pend.t };
          s.anomalies.push({ t: pend.t, kind: 'jump_confirmed', from: prev.counter, to: pend.counter });
          this._accept(s, c, t); return { status: this._note(s, 'jump_confirmed') };
        }
      } else { // decrease or reset_zero
        if (c >= prev.counter && this.plausible(c - prev.counter, t - prev.t)) { s.anomalies.push({ t: pend.t, kind: 'decrease_discarded', from: prev.counter, to: pend.counter }); return this._after(s, c, t, 'glitch_discarded'); }
        if (c >= pend.counter && this.plausible(c - pend.counter, t - pend.t)) {
          this._seg(s, prev.t, pend.t, null, 'unknown');
          s.last = { counter: pend.counter, t: pend.t };
          s.anomalies.push({ t: pend.t, kind: 'reset_confirmed', from: prev.counter, to: pend.counter });
          this._accept(s, c, t); return { status: this._note(s, 'reset_confirmed') };
        }
      }
      // neither explanation fits: hold the newest suspicious value instead
      return this._suspect(s, c, t, prev);
    }
    return this._after(s, c, t, 'counted');
  }

  _after(s, c, t, okStatus) {
    const prev = s.last;
    if (c === prev.counter) { this._accept(s, c, t); return { status: this._note(s, okStatus === 'counted' ? 'same' : okStatus) }; }
    if (c < prev.counter) return this._suspect(s, c, t, prev);
    // a long silence legitimately accumulates a lot; plausibility is judged over the real elapsed time
    if (!this.plausible(c - prev.counter, t - prev.t)) return this._suspect(s, c, t, prev, 'jump');
    this._accept(s, c, t); return { status: this._note(s, okStatus) };
  }

  _suspect(s, c, t, prev, force) {
    const reason = force || (c === 0 ? 'reset_zero' : (c < prev.counter ? 'decrease' : 'jump'));
    s.pending = { counter: c, t, reason };
    return { status: this._note(s, 'quarantined'), reason };
  }

  ingest({ stream, source, counter, deviceTs = null, recvTs, key = null }) {
    if (this.fault) return { status: 'rejected', reason: 'ledger_fault' };
    if (typeof stream !== 'string' || !STREAM.test(stream)) return { status: 'rejected', reason: 'bad_stream' };
    if (typeof source !== 'string' || !SRC.test(source)) return { status: 'rejected', reason: 'bad_source' };
    if (!Number.isInteger(counter) || counter < 0) return { status: 'rejected', reason: 'bad_counter' };
    if (!Number.isFinite(recvTs)) return { status: 'rejected', reason: 'bad_time' };
    if (deviceTs !== null && !Number.isFinite(deviceTs)) return { status: 'rejected', reason: 'bad_time' };
    // The same device report seen over LAN, REST and MQTT shares one key when the device time is known; otherwise the key is per source.
    const k = key || (deviceTs !== null ? `${stream}|${deviceTs}|${counter}` : `${source}|${stream}|${recvTs}|${counter}`);
    const e = { v: 1, type: 'reading', stream, source, counter, deviceTs, recvTs, key: k };
    if (this.keys.has(k)) return { status: 'duplicate' };
    const res = this._apply(e, true);
    if (this.file) {
      try { appendDurable(this.file, { ...e, decision: res.status, reason: res.reason || null }); }
      catch (err) { if (err.uncertain) this.fault = err.message; throw err; }
    }
    return res;
  }

  /** Energy used in [from, to). Hundredths of kWh. Amounts are never guessed: see the header for the four kinds. */
  usageBetween(stream, from, to) {
    const s = this.streams.get(stream);
    const out = { exact: 0, recovered: 0, estimated: 0, unknownMs: 0, coveredMs: 0, uncoveredMs: 0, unavailable: true, pending: !!(s && s.pending) };
    if (!s) { out.uncoveredMs = to - from; return out; }
    let est = 0;
    for (const g of s.segments) {
      const a = Math.max(g.t0, from), b = Math.min(g.t1, to);
      if (b <= a && !(g.t1 === g.t0 && g.t0 >= from && g.t0 < to)) continue;
      if (g.kind === 'unknown') { out.unknownMs += Math.max(0, b - a); continue; }
      const whole = g.t0 >= from && g.t1 <= to, span = g.t1 - g.t0;
      out.coveredMs += Math.max(0, b - a);
      if (whole) { if (g.kind === 'exact') out.exact += g.delta; else out.recovered += g.delta; }
      else if (span > 0) est += g.delta * ((b - a) / span);
    }
    out.estimated = Math.round(est * 100) / 100;
    out.uncoveredMs = Math.max(0, (to - from) - out.coveredMs - out.unknownMs);
    out.unavailable = out.coveredMs === 0;
    if (out.unavailable) { out.exact = out.recovered = out.estimated = null; }
    out.total = out.unavailable ? null : out.exact + out.recovered + out.estimated;
    return out;
  }

  dayStart(t) { const o = this.tzOffsetMin * 60_000; return Math.floor((t + o) / 86_400_000) * 86_400_000 - o; }

  dailyTotals(stream, from, to) {
    const days = [];
    for (let d = this.dayStart(from); d < to; d += 86_400_000) days.push({ dayStart: d, ...this.usageBetween(stream, d, d + 86_400_000) });
    return days;
  }

  status(stream) {
    const s = this.streams.get(stream);
    return s ? { last: s.last, pending: s.pending, anomalies: s.anomalies.slice(-20), counts: { ...s.counts } } : null;
  }
}

module.exports = { EnergyLedger };
