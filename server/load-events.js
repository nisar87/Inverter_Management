'use strict';
// Load history and "heavy load" report. Read-only: it never touches the inverter or the breaker.
// A small append-only file keeps one sample per minute for up to 60 days, so the report is not
// lost when the server restarts. Heavy load = load at or above a threshold (watts) for a while.
const fs = require('fs');
const DAY = 86400000, KEEP_MS = 40 * DAY, GAP_MS = 5 * 60000;
// Vendor fields kept for the charts (numbers only). Anything else is ignored.
const FIELDS = ['AC_Volt','AC_Freq','AC_Watt','AC_Amp','Output_Volt','Output_Freq','PV_Volt','PV_Watt','PV_Amp','PV_Efi',
  'Output_Load_W','Output_Load_VA','Output_Load_P','Output_Load_A','Batt_Volt','Batt_Status','Batt_Charge_A','Batt_Charge_W',
  'Batt_Discharge_A','Batt_Discharge_W'];
const numOf = v => { const t = String(v ?? '').trim(); return /^-?\d+(\.\d+)?/.test(t) ? parseFloat(t) : null; };
const pickRow = d => { const r = {}; if (d && typeof d === 'object') for (const k of FIELDS) { const n = numOf(d[k]); if (n !== null && Number.isFinite(n)) r[k] = n; } return r; };

class LoadLog {
  constructor({ file = null, now = Date.now } = {}) {
    this.file = file; this.now = now; this.points = [];
    if (file && fs.existsSync(file)) {
      const cutoff = now() - KEEP_MS;
      for (const line of fs.readFileSync(file, 'utf8').split('\n')) {
        try { const p = JSON.parse(line); if (Number.isFinite(p.t) && Number.isFinite(p.load) && p.t >= cutoff) this.points.push({ t: p.t, load: p.load, pv: Number.isFinite(p.pv) ? p.pv : null, row: p.row && typeof p.row === 'object' ? p.row : {} }); } catch (_) { /* skip a torn line */ }
      }
      this.points.sort((a, b) => a.t - b.t);
      try { fs.writeFileSync(file, this.points.map(p => JSON.stringify(p)).join('\n') + (this.points.length ? '\n' : '')); } catch (_) { /* keep running in memory */ }
    }
  }
  add(t, load, pv, data) {
    if (!Number.isFinite(t) || !Number.isFinite(load) || load < 0) return;
    const last = this.points[this.points.length - 1];
    if (last && t <= last.t) return;
    const p = { t, load, pv: Number.isFinite(pv) ? pv : null, row: pickRow(data) };
    this.points.push(p);
    if (this.file) try { fs.appendFileSync(this.file, JSON.stringify(p) + '\n'); } catch (_) { /* memory still has it */ }
    const cutoff = t - KEEP_MS;
    while (this.points.length && this.points[0].t < cutoff) this.points.shift();
  }
  between(from, to) { return this.points.filter(p => p.t >= from && p.t <= to); }
  since(ms) { const from = this.now() - ms; return this.points.filter(p => p.t >= from); }
}

/** Heavy periods: runs of samples at/above thresholdW. Short dips (< 5 min) do not split a period. */
function heavyEpisodes(points, thresholdW, minMinutes = 2) {
  const out = []; let cur = null;
  const close = () => {
    if (!cur) return;
    const minutes = Math.max(1, Math.round((cur.end - cur.start) / 60000) + 1);
    if (minutes >= minMinutes) out.push({ start: cur.start, end: cur.end, minutes, peakW: Math.round(cur.peak), avgW: Math.round(cur.sum / cur.n), kwh: +(cur.sum / cur.n * minutes / 60000).toFixed(2) });
    cur = null;
  };
  for (const p of points) {
    if (p.load >= thresholdW) {
      if (cur && p.t - cur.end > GAP_MS) close();
      if (!cur) cur = { start: p.t, end: p.t, peak: p.load, sum: 0, n: 0 };
      cur.end = p.t; cur.peak = Math.max(cur.peak, p.load); cur.sum += p.load; cur.n++;
    } else if (cur && p.t - cur.end > GAP_MS) close();
  }
  close();
  return out;
}

/** For each hour of the day (local offset in minutes): average load and minutes spent heavy. */
function hourly(points, thresholdW, tzOffsetMin = 0) {
  const h = Array.from({ length: 24 }, () => ({ sum: 0, n: 0, heavy: 0 }));
  for (const p of points) {
    const hr = new Date(p.t + tzOffsetMin * 60000).getUTCHours();
    h[hr].sum += p.load; h[hr].n++; if (p.load >= thresholdW) h[hr].heavy++;
  }
  return h.map((x, hour) => ({ hour, avgW: x.n ? Math.round(x.sum / x.n) : null, heavyMinutes: x.heavy, samples: x.n }));
}

/** At most `max` points for drawing: the highest load of each bucket is kept so peaks never vanish. */
function downsample(points, max = 300) {
  if (points.length <= max) return points.map(p => ({ t: p.t, load: Math.round(p.load), pv: p.pv === null ? null : Math.round(p.pv) }));
  const size = Math.ceil(points.length / max), out = [];
  for (let i = 0; i < points.length; i += size) {
    const b = points.slice(i, i + size);
    const top = b.reduce((a, c) => (c.load > a.load ? c : a));
    const pvs = b.filter(x => x.pv !== null);
    out.push({ t: top.t, load: Math.round(top.load), pv: pvs.length ? Math.round(pvs.reduce((s, x) => s + x.pv, 0) / pvs.length) : null });
  }
  return out;
}

/** Fixed time slots (30 or 60 min): average and peak load, average solar, kWh used. Newest first. */
function buckets(points, minutes) {
  const ms = minutes * 60000, map = new Map();
  for (const p of points) {
    const k = Math.floor(p.t / ms) * ms; let b = map.get(k);
    if (!b) map.set(k, b = { start: k, n: 0, sum: 0, peak: 0, pvSum: 0, pvN: 0 });
    b.n++; b.sum += p.load; b.peak = Math.max(b.peak, p.load);
    if (p.pv !== null) { b.pvSum += p.pv; b.pvN++; }
  }
  return [...map.values()].sort((a, b) => b.start - a.start).map(b => ({
    start: b.start, minutes, samples: b.n, avgW: Math.round(b.sum / b.n), peakW: Math.round(b.peak),
    pvAvgW: b.pvN ? Math.round(b.pvSum / b.pvN) : null, kwh: +(b.sum / b.n * minutes / 60000).toFixed(2) }));
}

/** Chart series for the page: every field, averaged into at most `max` slots (so a whole day stays light). */
function series(points, max = 300) {
  const size = Math.max(1, Math.ceil(points.length / max)), out = [];
  for (let i = 0; i < points.length; i += size) {
    const b = points.slice(i, i + size), acc = {}, cnt = {};
    for (const p of b) for (const [k, v] of Object.entries(p.row || {})) { acc[k] = (acc[k] || 0) + v; cnt[k] = (cnt[k] || 0) + 1; }
    const row = {}; for (const k of Object.keys(acc)) row[k] = +(acc[k] / cnt[k]).toFixed(2);
    out.push({ t: b[Math.floor(b.length / 2)].t, ...row });
  }
  return out;
}

function report(log, { hours = 24, thresholdW = 1500, tzOffsetMin = 300, bucketMin = 0 } = {}) {
  const h = Math.min(14 * 24, Math.max(1, Number(hours) || 24));
  const th = Math.min(10000, Math.max(100, Number(thresholdW) || 1500));
  const pts = log.since(h * 3600000);
  const episodes = heavyEpisodes(pts, th);
  return {
    hours: h, thresholdW: th, samples: pts.length, firstAt: pts.length ? pts[0].t : null,
    points: downsample(pts), episodes: episodes.slice(-60).reverse(),
    totals: { count: episodes.length, minutes: episodes.reduce((a, e) => a + e.minutes, 0), longestMinutes: episodes.reduce((a, e) => Math.max(a, e.minutes), 0), peakW: pts.reduce((a, p) => Math.max(a, p.load), 0) },
    hourly: hourly(pts, th, tzOffsetMin),
    buckets: [30, 60].includes(Number(bucketMin)) ? buckets(pts, Number(bucketMin)).slice(0, 96) : [],
  };
}


/** Units (kWh) used and solar made today, yesterday and this month, from the minute samples.
 *  Time between two samples counts only when they are 5 minutes apart or less; longer gaps are
 *  reported as missing minutes, never as zero use. tzOffsetMin is the local offset (Pakistan = 300). */
function usage(points, nowMs, tzOffsetMin = 300) {
  const off = tzOffsetMin * 60000;
  const dayStart = ms => Math.floor((ms + off) / DAY) * DAY - off;
  const t0 = dayStart(nowMs);
  const d = new Date(nowMs + off);
  const m0 = Date.UTC(d.getUTCFullYear(), d.getUTCMonth(), 1) - off;
  const bounds = { today: [t0, nowMs], yesterday: [t0 - DAY, t0], month: [m0, nowMs] };
  const out = {};
  for (const [k, [from, to]] of Object.entries(bounds)) {
    let load = 0, pv = 0, covered = 0;
    for (let i = 1; i < points.length; i++) {
      const a = points[i - 1], b = points[i];
      if (b.t <= from || a.t >= to) continue;
      const dt = b.t - a.t;
      if (dt > GAP_MS) continue;
      const s = Math.max(a.t, from), e = Math.min(b.t, to);
      if (e <= s) continue;
      const h = (e - s) / 3600000;
      load += (a.load + b.load) / 2 * h; pv += ((a.pv || 0) + (b.pv || 0)) / 2 * h; covered += e - s;
    }
    const span = to - from;
    out[k] = { loadKwh: +(load / 1000).toFixed(2), solarKwh: +(pv / 1000).toFixed(2),
      missingMin: Math.max(0, Math.round((span - covered) / 60000)), hasData: covered > 0 };
  }
  out.since = points.length ? points[0].t : null;
  return out;
}

/** Times the grid was gone: runs of at least minMin minutes with AC input under 100 V. Missing minutes never count as outage. */
function gridOutages(points, minMin = 3, limit = 40) {
  const out = []; let cur = null;
  const close = () => { if (cur && cur.n >= minMin) out.push({ start: cur.start, end: cur.end, minutes: Math.round((cur.end - cur.start) / 60000) + 1 }); cur = null; };
  for (const p of points) {
    const v = p.row && p.row.AC_Volt;
    if (v == null) { close(); continue; }
    if (v < 100) { if (cur && p.t - cur.end > GAP_MS) close(); if (!cur) cur = { start: p.t, end: p.t, n: 0 }; cur.end = p.t; cur.n++; }
    else close();
  }
  close();
  return out.slice(-limit).reverse();
}

module.exports = { gridOutages, usage, LoadLog, heavyEpisodes, hourly, downsample, buckets, series, pickRow, FIELDS, report };
