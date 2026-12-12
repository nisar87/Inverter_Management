'use strict';
// All data below is made up for testing; no real usage data belongs in this repository.
const test = require('node:test');
const assert = require('node:assert');
const fs = require('fs');
const os = require('os');
const path = require('path');
const U = require('./usage-learning');

const line = (date, grid, solar) => JSON.stringify({ date, gridKwh: grid, solarKwh: solar });

// Synthetic days: every day of [from, to] with fixed grid/solar values.
function series(from, to, grid, solar) {
  const out = [];
  for (let d = from; d <= to; d = U.addDays(d, 1)) out.push({ date: d, grid, solar });
  return out;
}

test('parseHistory skips bad lines, reports duplicates and gaps, never throws', () => {
  const text = [
    line('2023-01-01', 5, 2), 'not json', '[1,2]', line('2023-02-30', 1, 1), JSON.stringify({ date: '2023-01-02', gridKwh: -4 }),
    line('2023-01-04', 6, 3), line('2023-01-04', 7, 3), JSON.stringify({ day: '2023-01-05', grid: 4, solar: 1 }), '',
  ].join('\n');
  const r = U.parseHistory(text);
  assert.strictEqual(r.basis, 3);
  assert.strictEqual(r.skipped.length, 4);
  assert.deepStrictEqual(r.duplicates, ['2023-01-04']);
  assert.strictEqual(r.days[1].grid, 7); // later duplicate wins
  assert.deepStrictEqual(r.gaps, [{ from: '2023-01-02', to: '2023-01-03', missing: 2 }]);
  assert.strictEqual(r.first, '2023-01-01');
  assert.strictEqual(r.last, '2023-01-05');
  assert.doesNotThrow(() => U.parseHistory(undefined));
  assert.strictEqual(U.parseHistory(null).basis, 0);
});

test('parseHistory gap across a leap day is not a gap', () => {
  const r = U.parseHistory([line('2024-02-28', 1, 1), line('2024-02-29', 1, 1), line('2024-03-01', 1, 1)].join('\n'));
  assert.strictEqual(r.gaps.length, 0);
  const r2 = U.parseHistory([line('2023-02-28', 1, 1), line('2023-03-01', 1, 1)].join('\n'));
  assert.strictEqual(r2.gaps.length, 0);
  assert.strictEqual(U.parseDate('2023-02-29'), null);
  assert.notStrictEqual(U.parseDate('2024-02-29'), null);
});

test('loadHistory reads a file and reports an unreadable one without throwing', () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'ul-'));
  const f = path.join(dir, 'h.jsonl');
  fs.writeFileSync(f, line('2023-05-01', 3, 4) + '\n', { mode: 0o600 });
  const r = U.loadHistory(f);
  assert.strictEqual(r.basis, 1); assert.strictEqual(r.error, null);
  const bad = U.loadHistory(path.join(dir, 'missing.jsonl'));
  assert.strictEqual(bad.basis, 0); assert.ok(bad.error);
  fs.rmSync(dir, { recursive: true });
});

test('profiles: month and season averages, spread, and missing months are null', () => {
  const days = [...series('2022-07-01', '2022-07-10', 10, 20), ...series('2023-07-01', '2023-07-10', 12, 22), ...series('2023-01-01', '2023-01-10', 4, 5)];
  const p = U.buildProfiles(days);
  assert.strictEqual(p.byMonth[7].basis, 20);
  assert.strictEqual(p.byMonth[7].years, 2);
  assert.strictEqual(p.byMonth[7].grid.mean, 11);
  assert.ok(p.byMonth[7].grid.sd > 0);
  assert.strictEqual(p.byMonth[7].load.mean, 32);
  assert.strictEqual(p.bySeason.summer.basis, 20);
  assert.strictEqual(p.bySeason.winter.solar.mean, 5);
  assert.strictEqual(p.byMonth[4].grid.mean, null);
  assert.strictEqual(p.byMonth[4].basis, 0);
});

test('expectedDay: confidence follows the number of past years', () => {
  const one = U.buildProfiles(series('2022-07-01', '2022-07-31', 10, 20));
  const e1 = U.expectedDay(one, '2023-07-15');
  assert.strictEqual(e1.confidence, 'low'); assert.strictEqual(e1.years, 1);
  assert.strictEqual(e1.grid.mid, 10); assert.strictEqual(e1.load.mid, 30);
  const three = U.buildProfiles([...series('2021-07-01', '2021-07-31', 10, 20), ...series('2022-07-01', '2022-07-31', 11, 20), ...series('2023-07-01', '2023-07-31', 12, 20)]);
  assert.strictEqual(U.expectedDay(three, '2024-07-15').confidence, 'high');
  assert.strictEqual(U.expectedDay(three, '2023-07-15').years, 2); // the target's own year is excluded
  assert.strictEqual(U.expectedDay(three, '2023-07-15').confidence, 'medium');
});

test('expectedDay returns nulls instead of guessing', () => {
  const p = U.buildProfiles(series('2022-07-01', '2022-07-31', 10, 20));
  const winter = U.expectedDay(p, '2023-01-15');
  assert.strictEqual(winter.grid, null); assert.strictEqual(winter.solar, null); assert.strictEqual(winter.load, null);
  assert.strictEqual(winter.confidence, 'none'); assert.strictEqual(winter.basis, 0);
  assert.strictEqual(U.expectedDay(p, 'garbage').grid, null);
  assert.strictEqual(U.expectedDay(U.buildProfiles([]), '2023-07-15').grid, null);
  // solar missing in the history: grid still answered, solar and load null
  const gridOnly = U.buildProfiles(series('2022-07-01', '2022-07-31', 10, null));
  const e = U.expectedDay(gridOnly, '2023-07-15');
  assert.strictEqual(e.grid.mid, 10); assert.strictEqual(e.solar, null); assert.strictEqual(e.load, null);
});

test('expectedDay: leap day and year boundary use the neighbouring days', () => {
  const p = U.buildProfiles([...series('2023-02-20', '2023-03-10', 8, 9), ...series('2022-12-20', '2023-01-10', 6, 3)]);
  assert.strictEqual(U.dayOfYear('2024-02-29'), U.dayOfYear('2024-02-28'));
  assert.strictEqual(U.dayOfYear('2024-03-01'), U.dayOfYear('2023-03-01'));
  const leap = U.expectedDay(p, '2024-02-29');
  assert.strictEqual(leap.grid.mid, 8);
  // 2 January 2024 sees 20 Dec 2022 .. 10 Jan 2023 neighbours across the new-year boundary
  const ny = U.expectedDay(p, '2024-01-02');
  assert.strictEqual(ny.grid.mid, 6);
  assert.ok(ny.basis >= 5);
});

test('expectedDay applies the breaker extra to grid and load only', () => {
  const p = U.buildProfiles(series('2022-07-01', '2022-07-31', 10, 20));
  const extra = { basis: 30, meanExtraKwh: 2.5 };
  const e = U.expectedDay(p, '2023-07-15', { breakerExtra: extra });
  assert.strictEqual(e.grid.mid, 12.5); assert.strictEqual(e.load.mid, 32.5); assert.strictEqual(e.solar.mid, 20);
  assert.strictEqual(e.breakerExtraKwh, 2.5);
  const none = U.expectedDay(p, '2023-07-15', { breakerExtra: { basis: 2, meanExtraKwh: null } });
  assert.strictEqual(none.grid.mid, 10); assert.strictEqual(none.breakerExtraKwh, null);
});

test('billingPeriod: reading day, rollover, short month and year end', () => {
  assert.deepStrictEqual(U.billingPeriod('2023-03-20', 15), { start: '2023-03-15', end: '2023-04-14', nextStart: '2023-04-15', totalDays: 31 });
  const before = U.billingPeriod('2023-03-10', 15);
  assert.strictEqual(before.start, '2023-02-15'); assert.strictEqual(before.end, '2023-03-14'); assert.strictEqual(before.totalDays, 28);
  assert.strictEqual(U.billingPeriod('2023-03-15', 15).start, '2023-03-15'); // reading day starts the new period
  assert.strictEqual(U.billingPeriod('2023-03-14', 15).end, '2023-03-14');
  const jan = U.billingPeriod('2024-01-05', 15);
  assert.strictEqual(jan.start, '2023-12-15'); assert.strictEqual(jan.end, '2024-01-14');
  const dec = U.billingPeriod('2023-12-20', 15);
  assert.strictEqual(dec.end, '2024-01-14');
  const clamp = U.billingPeriod('2023-04-30', 31); // April has 30 days
  assert.strictEqual(clamp.start, '2023-04-30'); assert.strictEqual(clamp.nextStart, '2023-05-31');
  assert.strictEqual(U.billingPeriod('2024-03-01', 1).totalDays, 31);
  assert.strictEqual(U.billingPeriod('2024-02-10', 1).totalDays, 29); // leap February
  assert.strictEqual(U.billingPeriod('2023-03-10', 0), null);
  assert.strictEqual(U.billingPeriod('bad', 5), null);
});

test('billingStatus: pace, projection and allowance to a configurable target', () => {
  const days = []; for (let d = '2023-03-01'; d <= '2023-03-10'; d = U.addDays(d, 1)) days.push({ date: d, units: 5 });
  const s = U.billingStatus('2023-03-11', days, { readingDay: 1 });
  assert.strictEqual(s.unitsSoFar, 50); assert.strictEqual(s.basis, 10); assert.strictEqual(s.missingDays, 0);
  assert.strictEqual(s.projectedTotal, 155); assert.strictEqual(s.remainingDays, 21);
  assert.strictEqual(s.projectedInTarget, false); // 155 < 165
  assert.strictEqual(s.allowancePerDay.toMax.perDay, round2((170 - 50) / 21));
  assert.strictEqual(s.allowancePerDay.toMin.perDay, round2((165 - 50) / 21));
  const own = U.billingStatus('2023-03-11', days, { readingDay: 1, target: { min: 100, max: 160 } });
  assert.strictEqual(own.projectedInTarget, true);
  assert.strictEqual(own.allowancePerDay.toMax.perDay, round2(110 / 21));
});
function round2(x) { return Math.round(x * 100) / 100; }

test('billingStatus: gaps, other period days, over target, too little data', () => {
  const days = [{ date: '2023-02-28', units: 99 }, { date: '2023-03-01', units: 10 }, { date: '2023-03-03', units: 10 }, { date: '2023-03-04', units: 10 }, { date: '2023-03-02', units: 'x' }];
  const s = U.billingStatus('2023-03-05', days, { readingDay: 1 });
  assert.strictEqual(s.basis, 3); assert.strictEqual(s.unitsSoFar, 30); assert.strictEqual(s.missingDays, 1);
  assert.strictEqual(s.projectedTotal, 310); // 30 units over 3 covered days, 31-day period
  assert.strictEqual(s.allowancePerDay.toMax.alreadyOver, false);
  const over = U.billingStatus('2023-03-05', [{ date: '2023-03-04', units: 200 }], { readingDay: 1 });
  assert.strictEqual(over.projectedTotal, null); // only 1 day
  assert.strictEqual(over.allowancePerDay.toMax.perDay, 0); assert.strictEqual(over.allowancePerDay.toMax.alreadyOver, true);
  const none = U.billingStatus('2023-03-05', [], { readingDay: 1 });
  assert.strictEqual(none.unitsSoFar, null); assert.strictEqual(none.projectedTotal, null); assert.strictEqual(none.allowancePerDay, null);
  // last day of the period: nothing remains to allocate
  const full = []; for (let d = '2023-03-01'; d <= '2023-03-31'; d = U.addDays(d, 1)) full.push({ date: d, units: 5 });
  const last = U.billingStatus('2023-03-31', full, { readingDay: 1 });
  assert.strictEqual(last.remainingDays, 0); assert.strictEqual(last.allowancePerDay.toMax, null);
});

test('billingStatus across the period rollover starts from zero', () => {
  const days = [{ date: '2023-03-14', units: 9 }, { date: '2023-03-15', units: 4 }];
  const s = U.billingStatus('2023-03-16', days, { readingDay: 15 });
  assert.strictEqual(s.start, '2023-03-15'); assert.strictEqual(s.unitsSoFar, 4); assert.strictEqual(s.basis, 1);
});

test('breakerDifference: average extra load on overlapping days only', () => {
  const inv = series('2025-09-01', '2025-09-20', 10, 0);
  const breaker = series('2025-09-10', '2025-09-30', 13, 0).map((d) => ({ date: d.date, kwh: d.grid }));
  const r = U.breakerDifference(inv, breaker);
  assert.strictEqual(r.basis, 11); assert.strictEqual(r.meanExtraKwh, 3); assert.strictEqual(r.sd, 0);
  const thin = U.breakerDifference(inv, breaker.slice(0, 3));
  assert.strictEqual(thin.meanExtraKwh, null); assert.strictEqual(thin.basis, 3);
  const none = U.breakerDifference(inv, []);
  assert.strictEqual(none.basis, 0); assert.strictEqual(none.meanExtraKwh, null);
  assert.strictEqual(U.breakerDifference(null, null).meanExtraKwh, null);
  const neg = U.breakerDifference(inv, series('2025-09-01', '2025-09-10', 8, 0).map((d) => ({ date: d.date, kwh: d.grid })));
  assert.strictEqual(neg.meanExtraKwh, -2); assert.ok(neg.note);
});

test('calibrationFactors: per month ratio with shrinkage toward 1.0', () => {
  const rows = [];
  for (let i = 1; i <= 10; i++) rows.push({ date: `2025-06-${String(i).padStart(2, '0')}`, forecastKwh: 10, actualKwh: 12 }); // ratio 1.2, n=10
  rows.push({ date: '2025-07-01', forecastKwh: 10, actualKwh: 20 }); // ratio 2.0, n=1
  rows.push({ date: '2025-08-01', forecastKwh: 0, actualKwh: 5 }, { date: '2025-08-02', forecastKwh: 10, actualKwh: -1 }, { date: 'bad', forecastKwh: 1, actualKwh: 1 });
  const c = U.calibrationFactors(rows);
  assert.strictEqual(c.byMonth[6].basis, 10); assert.strictEqual(c.byMonth[6].rawRatio, 1.2);
  assert.strictEqual(c.byMonth[6].factor, 1.1); // halfway: n/(n+10) = 0.5
  assert.strictEqual(c.byMonth[7].factor, round3(1 + 1 * (1 / 11))); // thin month stays close to 1
  assert.ok(c.byMonth[7].factor < 1.1);
  assert.strictEqual(c.byMonth[8].basis, 0); assert.strictEqual(c.byMonth[8].factor, null); // invalid rows ignored
  assert.strictEqual(c.byMonth[1].factor, null);
  assert.strictEqual(c.basis, 11);
  assert.strictEqual(U.calibrationFactors(null).basis, 0);
});
function round3(x) { return Math.round(x * 1000) / 1000; }

test('calibrationFactors clamps extreme ratios', () => {
  const rows = []; for (let i = 1; i <= 100; i++) rows.push({ date: '2025-05-01', forecastKwh: 1, actualKwh: 100 });
  assert.strictEqual(U.calibrationFactors(rows).byMonth[5].factor, 1.5);
});

test('end to end: history text to expected day with breaker correction', () => {
  const text = series('2022-06-01', '2022-06-30', 9, 18).map((d) => line(d.date, d.grid, d.solar)).join('\n');
  const h = U.parseHistory(text);
  const p = U.buildProfiles(h.days);
  const extra = U.breakerDifference(series('2025-09-01', '2025-09-10', 5, 0), series('2025-09-01', '2025-09-10', 7, 0).map((d) => ({ date: d.date, kwh: d.grid })));
  const e = U.expectedDay(p, '2023-06-15', { breakerExtra: extra });
  assert.strictEqual(e.grid.mid, 11); assert.strictEqual(e.basis, 15);
});

test('loader reads the real Smart Solar series names', () => {
  const { parseHistory, withLoad } = require('./usage-learning.js');
  const r = parseHistory('{"day":"2026-11-01","Grid Load":7.5,"Solar Power":6.1,"Inverter Load":13.2}\n');
  assert.equal(r.days.length, 1);
  assert.equal(r.days[0].grid, 7.5); assert.equal(r.days[0].solar, 6.1);
  if (typeof withLoad === 'function') assert.equal(withLoad(r.days)[0].load, 13.2);
});
