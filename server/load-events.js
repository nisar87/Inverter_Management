'use strict';
// Load history and "heavy load" report. Read-only: it never touches the inverter or the breaker.
// A small append-only file keeps one sample per minute for up to 60 days, so the report is not
// lost when the server restarts. Heavy load = load at or above a threshold (watts) for a while.
const fs = require('fs');
const DAY = 86400000, KEEP_MS = 60 * DAY, GAP_MS = 5 * 60000;

class LoadLog {
  constructor({ file = null, now = Date.now } = {}) {
    this.file = file; this.now = now; this.points = [];
    if (file && fs.existsSync(file)) {
      const cutoff = now() - KEEP_MS;
      for (const line of fs.readFileSync(file, 'utf8').split('\n')) {
        try { const p = JSON.parse(line); if (Number.isFinite(p.t) && Number.isFinite(p.load) && p.t >= cutoff) this.points.push({ t: p.t, load: p.load, pv: Number.isFinite(p.pv) ? p.pv : null }); } catch (_) { /* skip a torn line */ }
      }
      this.points.sort((a, b) => a.t - b.t);
      try { fs.writeFileSync(file, this.points.map(p => JSON.stringify(p)).join('\n') + (this.points.length ? '\n' : '')); } catch (_) { /* keep running in memory */ }
    }
  }
  add(t, load, pv) {
    if (!Number.isFinite(t) || !Number.isFinite(load) || load < 0) return;
    const last = this.points[this.points.length - 1];
    if (last && t <= last.t) return;
    const p = { t, load, pv: Number.isFinite(pv) ? pv : null };
    this.points.push(p);
    if (this.file) try { fs.appendFileSync(this.file, JSON.stringify(p) + '\n'); } catch (_) { /* memory still has it */ }
    const cutoff = t - KEEP_MS;
    while (this.points.length && this.points[0].t < cutoff) this.points.shift();
  }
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

function report(log, { hours = 24, thresholdW = 1500, tzOffsetMin = 300, bucketMin = 0 } = {}) {
  const h = Math.min(60 * 24, Math.max(1, Number(hours) || 24));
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

module.exports = { LoadLog, heavyEpisodes, hourly, downsample, buckets, report };
