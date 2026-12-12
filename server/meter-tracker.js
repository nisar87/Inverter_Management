'use strict';
// Utility meter tracker: counts units used against a billing-period limit. Pure and deterministic.
// Persistence is the caller's job (toJSON / fromJSON). Dates are 'YYYY-MM-DD' strings.
const { parseDate, addDays, daysBetween, billingPeriod } = require('./usage-learning');

const LEVELS = ['ok', 'watch', 'warn', 'critical', 'over'];
const DEFAULTS = {
  thresholds: { watch: 70, warn: 85, critical: 95 }, // percent of limit
  maxPerDay: 30,    // units per day; a bigger jump between readings is rejected as a typo
  minDays: 3,       // days of readings needed before a pace or projection is given
};
const round = (x) => Math.round(x * 10) / 10;

function toDate(v) {
  if (v instanceof Date && !Number.isNaN(v.getTime())) return v.toISOString().slice(0, 10);
  return typeof v === 'string' && parseDate(v) !== null ? v : null;
}

function createMeterTracker(opts = {}) {
  const now0 = toDate(opts.now);
  const m = opts.meter || {};
  const thresholds = { ...DEFAULTS.thresholds, ...(opts.thresholds || {}) };
  const maxPerDay = opts.maxPerDay === undefined ? DEFAULTS.maxPerDay : opts.maxPerDay;
  const minDays = opts.minDays === undefined ? DEFAULTS.minDays : opts.minDays;
  if (!now0) throw new Error('now must be a valid date');
  if (m.id === undefined || m.id === null || m.id === '') throw new Error('meter.id is required');
  if (!Number.isFinite(m.startReading) || m.startReading < 0) throw new Error('meter.startReading must be a number');
  if (!Number.isFinite(m.limit) || m.limit <= 0) throw new Error('meter.limit must be a positive number');
  if (!Number.isInteger(m.readingDay) || m.readingDay < 1 || m.readingDay > 31) throw new Error('meter.readingDay must be 1..31');
  const startUsed = m.startUsed === undefined ? 0 : m.startUsed;
  if (!Number.isFinite(startUsed) || startUsed < 0) throw new Error('meter.startUsed must be >= 0');
  const meter = { id: m.id, startReading: m.startReading, startUsed, limit: m.limit, readingDay: m.readingDay, startDate: toDate(m.startDate) || now0 };

  let readings = []; // [{date, reading}] sorted by date

  function addReading(dateIn, reading) {
    const date = toDate(dateIn);
    if (!date) throw new Error('invalid date');
    if (typeof reading !== 'number' || !Number.isFinite(reading) || reading < 0) throw new Error('reading must be a non-negative number');
    if (date < meter.startDate) throw new Error('reading is before the meter start date');
    const same = readings.find((r) => r.date === date);
    if (same) {
      if (same.reading === reading) return { ok: true, duplicate: true };
      throw new Error(`duplicate date ${date} with a different value (${same.reading})`);
    }
    // Neighbours (the meter start counts as the first point).
    const points = [{ date: meter.startDate, reading: meter.startReading }, ...readings];
    const prev = [...points].reverse().find((p) => p.date < date);
    const next = points.find((p) => p.date > date);
    if (reading < prev.reading) throw new Error(`reading ${reading} is lower than the previous reading ${prev.reading}`);
    if (next && reading > next.reading) throw new Error(`reading ${reading} is higher than the later reading ${next.reading}`);
    const perDay = (reading - prev.reading) / daysBetween(prev.date, date);
    if (perDay > maxPerDay) throw new Error(`jump of ${round(perDay)} units/day is above the maximum ${maxPerDay}`);
    if (next && (next.reading - reading) / daysBetween(date, next.date) > maxPerDay) throw new Error('reading makes the next jump too large');
    readings.push({ date, reading });
    readings.sort((a, b) => (a.date < b.date ? -1 : 1));
    return { ok: true, duplicate: false };
  }

  for (const r of opts.readings || []) addReading(r.date, r.reading);

  // Where the current period starts counting: the meter start if it began inside the period,
  // otherwise the reading taken on the period start day. Null when unknown.
  function baseline(period) {
    if (meter.startDate >= period.start) return { date: meter.startDate, reading: meter.startReading, offset: meter.startUsed };
    const onDay = readings.find((r) => r.date === period.start); // only an exact reading on the reading day; never interpolated
    return onDay ? { date: onDay.date, reading: onDay.reading, offset: 0 } : null;
  }

  function status(nowIn) {
    const now = toDate(nowIn === undefined ? opts.now : nowIn);
    const out = {
      meterId: meter.id, used: null, remaining: null, pctOfLimit: null, daysLeftInPeriod: null,
      allowancePerDay: null, observedPerDay: null, projectedTotal: null, level: 'ok', reasons: [],
      periodStart: null, periodEnd: null, limitReading: null, overReading: null, lastReadingDate: null,
    };
    if (!now) { out.reasons.push('not enough data'); return out; }
    const p = billingPeriod(now, meter.readingDay);
    out.periodStart = p.start; out.periodEnd = p.end;
    out.daysLeftInPeriod = daysBetween(now, p.nextStart);
    const base = baseline(p);
    const latest = base && readings.filter((r) => r.date >= base.date && r.date <= now && r.date < p.nextStart).pop();
    const last = latest || (base && base.date === meter.startDate ? { date: base.date, reading: base.reading } : null);
    if (!base || !last) { out.reasons.push('not enough data'); return out; }

    const used = base.offset + (last.reading - base.reading);
    out.used = round(used);
    out.remaining = round(meter.limit - used);
    out.pctOfLimit = round((used / meter.limit) * 100);
    out.lastReadingDate = last.date;
    out.limitReading = base.reading + (meter.limit - base.offset); // last reading still within the limit
    out.overReading = out.limitReading + 1;                         // first whole-unit reading above the limit
    const daysAfterReading = daysBetween(last.date, p.nextStart);
    if (daysAfterReading > 0) out.allowancePerDay = round(Math.max(0, meter.limit - used) / daysAfterReading);

    const span = daysBetween(base.date, last.date);
    if (span >= minDays) {
      const perDay = (last.reading - base.reading) / span;
      out.observedPerDay = round(perDay);
      out.projectedTotal = round(used + perDay * daysAfterReading);
    }

    // Level: the worst of the percentage rule and the projection rule.
    let rank = 0;
    const why = [];
    const pct = out.pctOfLimit;
    if (used > meter.limit) { rank = 4; why.push(`over the limit by ${round(used - meter.limit)} units`); }
    else if (pct >= thresholds.critical) { rank = 3; why.push(`${pct}% of the limit used`); }
    else if (pct >= thresholds.warn) { rank = 2; why.push(`${pct}% of the limit used`); }
    else if (pct >= thresholds.watch) { rank = 1; why.push(`${pct}% of the limit used`); }
    if (out.projectedTotal !== null && out.projectedTotal > meter.limit && rank < 4) {
      rank = Math.max(rank, 2);
      why.push(`projected ${out.projectedTotal} units is above the limit ${meter.limit}`);
    }
    if (out.observedPerDay === null) why.push('not enough data for a projection');
    if (now > last.date && daysBetween(last.date, now) > 1) why.push(`last reading is ${daysBetween(last.date, now)} days old`);
    out.level = LEVELS[rank];
    out.reasons = rank === 0 && out.observedPerDay === null && !latest ? ['not enough data'] : why;
    return out;
  }

  function toJSON() {
    return { version: 1, meterId: meter.id, readings: readings.map((r) => ({ ...r })) };
  }

  return { addReading, status, toJSON, meter: { ...meter }, thresholds: { ...thresholds } };
}

// Rebuild a tracker from toJSON() output; readings are validated again.
function fromJSON(json, opts) {
  const data = typeof json === 'string' ? JSON.parse(json) : json;
  if (!data || !Array.isArray(data.readings)) throw new Error('invalid meter data');
  if (opts && opts.meter && data.meterId !== undefined && data.meterId !== opts.meter.id) throw new Error('meter id mismatch');
  return createMeterTracker({ ...opts, readings: data.readings });
}

// Returns an alert only when the level is worse than prevLevel; never repeats.
function alerts(prevLevel, status) {
  if (!status || !LEVELS.includes(status.level)) return null;
  const prevRank = Math.max(0, LEVELS.indexOf(prevLevel));
  if (LEVELS.indexOf(status.level) <= prevRank) return null;
  return {
    level: status.level, previous: LEVELS[prevRank], meterId: status.meterId,
    message: `Meter ${status.meterId}: ${status.level} - ${status.used} of the limit used, ${status.remaining} left`,
    reasons: status.reasons.slice(),
  };
}

module.exports = { createMeterTracker, fromJSON, alerts, LEVELS, DEFAULTS };
