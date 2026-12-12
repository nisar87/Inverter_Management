'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const { createMeterTracker, fromJSON, alerts } = require('./meter-tracker');

// Owner scenario (test data only): switch to meter 'B' on 12 Dec 2026, 57 units counted as already used.
const meterB = { id: 'B', startReading: 13776, startUsed: 57, limit: 170, readingDay: 28, startDate: '2026-12-12' };
const make = (extra = {}) => createMeterTracker({ now: '2026-12-12', meter: meterB, ...extra });

test('owner scenario: start state', () => {
  const s = make().status('2026-12-12');
  assert.equal(s.used, 57);
  assert.equal(s.remaining, 113);
  assert.equal(s.limitReading, 13889); // last reading within the limit
  assert.equal(s.overReading, 13890);  // first reading above it
  assert.equal(s.daysLeftInPeriod, 16);
  assert.equal(s.allowancePerDay, 7.1);
  assert.equal(s.observedPerDay, null);
  assert.equal(s.projectedTotal, null);
  assert.equal(s.level, 'ok');
  assert.equal(s.periodStart, '2026-11-28');
});

test('thin data gives no projection, enough data gives one', () => {
  const t = make();
  t.addReading('2026-12-13', 13782);
  t.addReading('2026-12-14', 13788);
  let s = t.status('2026-12-14');
  assert.equal(s.observedPerDay, null);
  assert.equal(s.projectedTotal, null);
  assert.equal(s.used, 69);
  t.addReading('2026-12-15', 13794);
  s = t.status('2026-12-15');
  assert.equal(s.observedPerDay, 6);
  assert.equal(s.projectedTotal, 57 + 18 + 6 * 13); // 153
  assert.equal(s.level, 'ok');
});

test('projection above the limit raises the level to warn', () => {
  const t = make();
  t.addReading('2026-12-15', 13800); // 24 in 3 days = 8/day
  const s = t.status('2026-12-15');
  assert.equal(s.projectedTotal, 57 + 24 + 8 * 13);
  assert.equal(s.level, 'warn');
  assert.ok(s.reasons.some((r) => r.includes('projected')));
});

test('percent levels and over', () => {
  const lvl = (reading) => { const t = make(); t.addReading('2026-12-27', reading); return t.status('2026-12-27'); };
  assert.equal(lvl(13790).level, 'ok');        // 71 used = 41.8%
  assert.equal(lvl(13839).level, 'watch');     // 120 used = 70.6%
  assert.equal(lvl(13865).level, 'warn');      // 146 = 85.9%
  assert.equal(lvl(13881).level, 'critical');  // 162 = 95.3%
  const over = lvl(13895);
  assert.equal(over.level, 'over');
  assert.equal(over.remaining, -6);
});

test('custom thresholds', () => {
  const t = make({ thresholds: { watch: 10 } });
  t.addReading('2026-12-13', 13782); // 63 = 37%
  assert.equal(t.status('2026-12-13').level, 'watch');
});

test('month rollover starts a new period from the reading on the reading day', () => {
  const t = make({ maxPerDay: 40 });
  t.addReading('2026-12-28', 13870); // 151 used
  assert.equal(t.status('2026-12-27').used, 57);
  let s = t.status('2026-12-28');
  assert.equal(s.periodStart, '2026-12-28');
  assert.equal(s.used, 0);
  assert.equal(s.limitReading, 14040);
  t.addReading('2027-01-05', 13910);
  s = t.status('2027-01-05');
  assert.equal(s.used, 40);
  assert.equal(s.daysLeftInPeriod, 23);
  assert.equal(s.observedPerDay, 5);
});

test('rollover without a reading on the reading day: unknown, not guessed', () => {
  const t = make();
  t.addReading('2026-12-20', 13820);
  const s = t.status('2026-12-29');
  assert.equal(s.used, null);
  assert.equal(s.level, 'ok');
  assert.deepEqual(s.reasons, ['not enough data']);
});

test('February: reading day 31 is clamped to the month end', () => {
  const t = createMeterTracker({ now: '2027-01-31', meter: { id: 'B', startReading: 1000, startUsed: 0, limit: 170, readingDay: 31, startDate: '2027-01-31' } });
  const s = t.status('2027-02-10');
  assert.equal(s.periodStart, '2027-01-31');
  assert.equal(s.periodEnd, '2027-02-27');
  assert.equal(s.daysLeftInPeriod, 18);
  assert.equal(t.status('2027-02-28').periodStart, '2027-02-28');
});

test('reading errors', () => {
  const t = make();
  t.addReading('2026-12-14', 13788);
  assert.throws(() => t.addReading('2026-12-15', 13700), /lower/);
  assert.throws(() => t.addReading('2026-12-15', 'abc'), /number/);
  assert.throws(() => t.addReading('2026-12-15', NaN), /number/);
  assert.throws(() => t.addReading('2026-12-15', -1), /number/);
  assert.throws(() => t.addReading('2026-13-45', 13800), /date/);
  assert.throws(() => t.addReading('2026-12-11', 13770), /before the meter start/);
  assert.throws(() => t.addReading('2026-12-15', 14500), /jump/);
  assert.throws(() => t.addReading('2026-12-14', 13789), /duplicate/);
  assert.throws(() => t.addReading('2026-12-13', 13790), /higher/);
  assert.deepEqual(t.addReading('2026-12-14', 13788), { ok: true, duplicate: true });
  assert.equal(t.toJSON().readings.length, 1);
});

test('invalid meter config throws', () => {
  assert.throws(() => createMeterTracker({ now: '2026-12-12', meter: { ...meterB, limit: 0 } }), /limit/);
  assert.throws(() => createMeterTracker({ now: '2026-12-12', meter: { ...meterB, readingDay: 40 } }), /readingDay/);
  assert.throws(() => createMeterTracker({ now: 'x', meter: meterB }), /now/);
});

test('no readings and no start in period gives nulls', () => {
  const t = createMeterTracker({ now: '2026-12-12', meter: { ...meterB, startDate: '2026-10-01' } });
  const s = t.status('2026-12-12');
  assert.equal(s.used, null);
  assert.equal(s.level, 'ok');
  assert.deepEqual(s.reasons, ['not enough data']);
});

test('alerts only when the level gets worse', () => {
  const t = make();
  t.addReading('2026-12-27', 13839);
  const watch = t.status('2026-12-27');
  assert.equal(alerts('ok', watch).level, 'watch');
  assert.equal(alerts('watch', watch), null);
  assert.equal(alerts('warn', watch), null);
  assert.equal(alerts(null, make().status('2026-12-12')), null);
  assert.equal(alerts(undefined, watch).previous, 'ok');
});

test('toJSON / fromJSON round trip', () => {
  const t = make();
  t.addReading('2026-12-13', 13782);
  t.addReading('2026-12-16', 13800);
  const copy = fromJSON(JSON.parse(JSON.stringify(t.toJSON())), { now: '2026-12-16', meter: meterB });
  assert.deepEqual(copy.status('2026-12-16'), t.status('2026-12-16'));
  assert.throws(() => fromJSON({ readings: 5 }, { now: '2026-12-16', meter: meterB }), /invalid/);
  assert.throws(() => fromJSON({ meterId: 'X', readings: [] }, { now: '2026-12-16', meter: meterB }), /mismatch/);
});
