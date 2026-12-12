'use strict';
// Usage learning from the owner's private daily inverter history (read-only analysis; nothing here controls equipment).
// The history file is NOT in the repository. Its path is passed to loadHistory(); tests use small made-up series.
// Rule: when data is missing the answer is null, never a guess. Every result carries `basis` (days used).
const fs = require('fs');

const DAY_MS = 86_400_000;
const round = (x, d = 2) => (x === null || x === undefined ? null : Math.round(x * 10 ** d) / 10 ** d);

// ---------- dates (plain YYYY-MM-DD strings, calendar arithmetic in UTC, no time zones) ----------
function parseDate(s) {
  if (typeof s !== 'string' || !/^\d{4}-\d{2}-\d{2}$/.test(s)) return null;
  const t = Date.parse(s + 'T00:00:00Z');
  if (!Number.isFinite(t)) return null;
  const d = new Date(t);
  return d.toISOString().slice(0, 10) === s ? t : null; // rejects 2023-02-30
}
const fmt = (t) => new Date(t).toISOString().slice(0, 10);
const addDays = (s, n) => fmt(parseDate(s) + n * DAY_MS);
const daysBetween = (a, b) => Math.round((parseDate(b) - parseDate(a)) / DAY_MS);
const daysInMonth = (y, m) => new Date(Date.UTC(y, m, 0)).getUTCDate(); // m is 1..12

// ---------- statistics ----------
function stats(values) {
  const v = values.filter((x) => Number.isFinite(x));
  if (v.length === 0) return { n: 0, mean: null, sd: null, min: null, max: null };
  const mean = v.reduce((a, b) => a + b, 0) / v.length;
  const sd = v.length > 1 ? Math.sqrt(v.reduce((a, b) => a + (b - mean) ** 2, 0) / (v.length - 1)) : null;
  return { n: v.length, mean: round(mean), sd: round(sd), min: round(Math.min(...v)), max: round(Math.max(...v)) };
}

// ---------- (1) loader / validator ----------
// Accepts the date under "date" or "day". Real file names: "Grid Load", "Solar Power", "Inverter Load" (kWh per day); also gridKwh/solarKwh/grid/solar.
const num = (...c) => { for (const x of c) if (typeof x === 'number' && Number.isFinite(x) && x >= 0 && x < 1000) return x; return null; };

function parseHistory(text) {
  const out = { days: [], skipped: [], duplicates: [], gaps: [], basis: 0, first: null, last: null };
  const byDate = new Map();
  String(text || '').split(/\r?\n/).forEach((line, i) => {
    if (!line.trim()) return;
    let o;
    try { o = JSON.parse(line); } catch { out.skipped.push({ line: i + 1, reason: 'not JSON' }); return; }
    if (!o || typeof o !== 'object' || Array.isArray(o)) { out.skipped.push({ line: i + 1, reason: 'not an object' }); return; }
    const date = o.date !== undefined ? o.date : o.day;
    if (parseDate(date) === null) { out.skipped.push({ line: i + 1, reason: 'bad date' }); return; }
    const grid = num(o.gridKwh, o.grid, o['Grid Load']), solar = num(o.solarKwh, o.solar, o['Solar Power']);
    const inverterLoad = num(o.loadKwh, o['Inverter Load']);
    if (grid === null && solar === null) { out.skipped.push({ line: i + 1, reason: 'no valid kWh' }); return; }
    if (byDate.has(date)) out.duplicates.push(date); // the later line wins, as in the fetch script
    byDate.set(date, { date, grid, solar, inverterLoad });
  });
  out.days = [...byDate.values()].sort((a, b) => (a.date < b.date ? -1 : 1));
  out.basis = out.days.length;
  if (out.days.length) {
    out.first = out.days[0].date; out.last = out.days[out.days.length - 1].date;
    for (let i = 1; i < out.days.length; i++) {
      const missing = daysBetween(out.days[i - 1].date, out.days[i].date) - 1;
      if (missing > 0) out.gaps.push({ from: addDays(out.days[i - 1].date, 1), to: addDays(out.days[i].date, -1), missing });
    }
  }
  return out;
}

// Never throws: an unreadable file gives an empty result with an error note.
function loadHistory(path) {
  try { return { ...parseHistory(fs.readFileSync(path, 'utf8')), error: null }; }
  catch (e) { return { ...parseHistory(''), error: 'cannot read history file' }; }
}

// ---------- (2) profiles ----------
// load = grid + solar of the same day (needs both). It ignores battery and conversion losses, so it is an approximation.
function withLoad(days) {
  return days.map((d) => ({ ...d, load: d.inverterLoad != null ? d.inverterLoad : (d.grid !== null && d.solar !== null ? d.grid + d.solar : null) }));
}
const monthOf = (s) => Number(s.slice(5, 7));
const yearOf = (s) => Number(s.slice(0, 4));
// Day of year with Feb 29 folded into Feb 28 so every year lines up (1..365).
function dayOfYear(s) {
  const y = yearOf(s), m = monthOf(s), d = Number(s.slice(8, 10));
  const cum = [0, 31, 59, 90, 120, 151, 181, 212, 243, 273, 304, 334];
  return cum[m - 1] + (m === 2 && d === 29 ? 28 : d);
}
const SEASONS = { winter: [12, 1, 2], spring: [3, 4, 5], summer: [6, 7, 8], autumn: [9, 10, 11] };
const seasonOf = (m) => Object.keys(SEASONS).find((k) => SEASONS[k].includes(m));

function buildProfiles(days) {
  const all = withLoad(days || []);
  const pack = (rows) => ({
    basis: rows.length,
    years: new Set(rows.map((r) => yearOf(r.date))).size,
    grid: stats(rows.map((r) => r.grid)), solar: stats(rows.map((r) => r.solar)), load: stats(rows.map((r) => r.load)),
  });
  const byMonth = {}, bySeason = {};
  for (let m = 1; m <= 12; m++) byMonth[m] = pack(all.filter((r) => monthOf(r.date) === m));
  for (const s of Object.keys(SEASONS)) bySeason[s] = pack(all.filter((r) => SEASONS[s].includes(monthOf(r.date))));
  return { days: all, basis: all.length, byMonth, bySeason };
}

const confidenceFor = (years) => (years >= 3 ? 'high' : years === 2 ? 'medium' : years === 1 ? 'low' : 'none');
const range = (st, shift = 0) => (st.n === 0 ? null : {
  low: round(Math.max(0, st.mean + shift - (st.sd || 0))), mid: round(st.mean + shift), high: round(st.mean + shift + (st.sd || 0)),
});

// Expected grid / solar / load for one date: days within +-windowDays of the same day of year in OTHER years.
// breakerExtra (optional) is the result of breakerDifference(); it is added to grid and load, never to solar.
function expectedDay(profiles, date, { windowDays = 7, minDays = 5, breakerExtra = null } = {}) {
  const empty = { date, basis: 0, years: 0, confidence: 'none', grid: null, solar: null, load: null, breakerExtraKwh: null };
  if (parseDate(date) === null || !profiles) return empty;
  const target = dayOfYear(date), y = yearOf(date);
  const near = profiles.days.filter((r) => {
    if (yearOf(r.date) === y) return false;
    const diff = Math.abs(dayOfYear(r.date) - target);
    return Math.min(diff, 365 - diff) <= windowDays;
  });
  if (near.length < minDays) return { ...empty, basis: near.length };
  const years = new Set(near.map((r) => yearOf(r.date))).size;
  const shift = breakerExtra && breakerExtra.meanExtraKwh !== null && breakerExtra.basis > 0 ? breakerExtra.meanExtraKwh : null;
  const g = stats(near.map((r) => r.grid)), s = stats(near.map((r) => r.solar)), l = stats(near.map((r) => r.load));
  return {
    date, basis: near.length, years, confidence: confidenceFor(years),
    grid: g.n >= minDays ? range(g, shift || 0) : null,
    solar: s.n >= minDays ? range(s) : null,
    load: l.n >= minDays ? range(l, shift || 0) : null,
    breakerExtraKwh: shift,
  };
}

// ---------- (3) billing period ----------
// readingDay: day of month the meter is read (1..31; clamped to the month length, e.g. 31 -> 30 in April).
function periodStartOn(y, m, readingDay) { return `${y}-${String(m).padStart(2, '0')}-${String(Math.min(readingDay, daysInMonth(y, m))).padStart(2, '0')}`; }
function billingPeriod(today, readingDay) {
  if (parseDate(today) === null || !Number.isInteger(readingDay) || readingDay < 1 || readingDay > 31) return null;
  let y = yearOf(today), m = monthOf(today);
  let start = periodStartOn(y, m, readingDay);
  if (start > today) { m -= 1; if (m === 0) { m = 12; y -= 1; } start = periodStartOn(y, m, readingDay); }
  let ny = y, nm = m + 1; if (nm === 13) { nm = 1; ny += 1; }
  const nextStart = periodStartOn(ny, nm, readingDay);
  return { start, end: addDays(nextStart, -1), nextStart, totalDays: daysBetween(start, nextStart) };
}

// dailyUnits: [{date, units}] for ONE meter. Days outside the period or invalid are ignored; missing days are reported.
// target: {min, max} units for the whole period (set by the owner; defaults are only a starting value).
function billingStatus(today, dailyUnits, { readingDay = 1, target = { min: 165, max: 170 } } = {}) {
  const p = billingPeriod(today, readingDay);
  if (!p) return null;
  const seen = new Map();
  for (const r of dailyUnits || []) {
    if (r && parseDate(r.date) !== null && r.date >= p.start && r.date <= p.end && r.date <= today && Number.isFinite(r.units) && r.units >= 0) seen.set(r.date, r.units);
  }
  const covered = seen.size;
  const out = { ...p, today, basis: covered, unitsSoFar: null, lastDataDate: null, missingDays: null, projectedTotal: null, target, allowancePerDay: null, remainingDays: null };
  if (covered === 0) return out;
  const last = [...seen.keys()].sort().pop();
  const used = [...seen.values()].reduce((a, b) => a + b, 0);
  const elapsed = daysBetween(p.start, last) + 1;
  out.unitsSoFar = round(used);
  out.lastDataDate = last;
  out.missingDays = elapsed - covered;
  out.remainingDays = daysBetween(last, p.end);
  // Pace comes from the days we really have; at least 3 of them, otherwise no projection.
  if (covered >= 3) out.projectedTotal = round(used + (used / covered) * (p.totalDays - covered));
  const allowance = (limit) => (out.remainingDays > 0 && Number.isFinite(limit) ? { perDay: round(Math.max(0, (limit - used) / out.remainingDays)), alreadyOver: used > limit } : null);
  out.allowancePerDay = { toMin: allowance(target && target.min), toMax: allowance(target && target.max) };
  out.projectedInTarget = out.projectedTotal === null ? null : out.projectedTotal >= target.min && out.projectedTotal <= target.max;
  return out;
}

// ---------- (4) breaker vs inverter ----------
// inverterDays: [{date, grid}] ; breakerDays: [{date, kwh}]. Uses only dates present in both.
// The difference is the load only the breaker sees (pump, other). minDays guards against a thin overlap.
function breakerDifference(inverterDays, breakerDays, { minDays = 7 } = {}) {
  const inv = new Map();
  for (const r of inverterDays || []) { const g = num(r && r.grid, r && r.gridKwh); if (r && parseDate(r.date) !== null && g !== null) inv.set(r.date, g); }
  const diffs = [];
  for (const r of breakerDays || []) {
    const k = num(r && r.kwh);
    if (r && inv.has(r.date) && k !== null) diffs.push(k - inv.get(r.date));
  }
  const st = stats(diffs);
  if (st.n < minDays) return { basis: st.n, meanExtraKwh: null, sd: null, note: 'not enough overlapping days' };
  return { basis: st.n, meanExtraKwh: st.mean, sd: st.sd, note: st.mean < 0 ? 'breaker below inverter: check the series' : null };
}

// ---------- (5) forecast calibration ----------
// rows: [{date, forecastKwh, actualKwh}]. Factor per month = actual/forecast, pulled toward 1.0 when few days:
// factor = 1 + (ratio - 1) * n / (n + shrinkDays). Months without any usable day give null.
function calibrationFactors(rows, { shrinkDays = 10, minFactor = 0.5, maxFactor = 1.5 } = {}) {
  const sums = {};
  for (let m = 1; m <= 12; m++) sums[m] = { n: 0, f: 0, a: 0 };
  for (const r of rows || []) {
    if (!r || parseDate(r.date) === null) continue;
    if (!(Number.isFinite(r.forecastKwh) && r.forecastKwh > 0 && Number.isFinite(r.actualKwh) && r.actualKwh >= 0)) continue;
    const s = sums[monthOf(r.date)]; s.n += 1; s.f += r.forecastKwh; s.a += r.actualKwh;
  }
  const byMonth = {};
  for (let m = 1; m <= 12; m++) {
    const s = sums[m];
    if (s.n === 0) { byMonth[m] = { basis: 0, rawRatio: null, factor: null }; continue; }
    const ratio = s.a / s.f;
    const factor = Math.min(maxFactor, Math.max(minFactor, 1 + (ratio - 1) * (s.n / (s.n + shrinkDays))));
    byMonth[m] = { basis: s.n, rawRatio: round(ratio, 3), factor: round(factor, 3) };
  }
  return { basis: Object.values(sums).reduce((a, s) => a + s.n, 0), byMonth };
}

module.exports = {
  parseDate, addDays, daysBetween, stats, parseHistory, loadHistory, buildProfiles, expectedDay,
  billingPeriod, billingStatus, breakerDifference, calibrationFactors, dayOfYear, seasonOf,
};
