'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const path = require('path');
const { decide, runwayMin } = require('./control-logic');

const NOW = 10_000_000_000;
const MIN = 60_000;
// Settings: the config-sync defaults.
const SETTINGS = { maxChargeA: 40, baseChargeA: 10, reservePct: 45, runwayFloorPct: 20, minRunwayMin: 120, solarOnW: 400, solarOffW: 500, heavyExternalW: 1500, dwellMin: 10 };
// A healthy, fully enabled state with the grid on and a clear case to cut (big sun, full battery, pump off).
const base = (over = {}) => ({
  enabled: true, breakerSwitchingApproved: true, manualOverride: false,
  lease: { held: true, generation: 3, validUntilMs: NOW + 10_000 }, authorityGeneration: 3,
  inverter: { ageMs: 5_000, solarW: 2500, loadW: 800, gridInputPresent: true },
  breaker: { ageMs: 5_000, closed: true, powerW: 100, source: 'lan' },
  batteryLowPct: 90, reserveRequiredPct: 45, bankWh: 10_000, externalLoadW: 0, pumpEvidence: 'CLEAR', openCause: 'CONTROLLER_CONFIRMED',
  meterReconnectAllowed: true, solarSustainedMin: 15, deficitSustainedMin: 0,
  lastSwitchAtMs: NOW - 30 * MIN, lastChargeChangeAtMs: NOW - 30 * MIN, chargeA: 10, ...over,
});
// A grid-cut state where the reserve has dropped and the grid should come back.
const cutState = (over = {}) => base({
  breaker: { ageMs: 5_000, closed: false, powerW: 0, source: 'lan' }, inverter: { ageMs: 5_000, solarW: 100, loadW: 900, gridInputPresent: false },
  batteryLowPct: 40, ...over,
});
const run = (st, set = SETTINGS) => decide(st, set, NOW);

test('healthy sunny case cuts the grid', () => {
  const r = run(base());
  assert.equal(r.action, 'cut_grid');
});

test('low reserve with grid cut restores the grid', () => {
  assert.equal(run(cutState()).action, 'restore_grid');
});

test('sustained deficit with a fine reserve restores the grid', () => {
  assert.equal(run(cutState({ batteryLowPct: 80, deficitSustainedMin: 12 })).action, 'restore_grid');
});

test('passing cloud (deficit not sustained) does not restore', () => {
  const r = run(cutState({ batteryLowPct: 80, deficitSustainedMin: 3 }));
  assert.equal(r.action, 'hold');
});

// ---- safety gates, table driven ----
const gates = [
  ['disabled', base({ enabled: false }), /disabled/, null],
  ['enabled missing', (() => { const s = base(); delete s.enabled; return s; })(), /disabled/, null],
  ['switching not approved', base({ breakerSwitchingApproved: false }), /not approved/, 'not_approved'],
  ['manual override (true)', base({ manualOverride: true }), /manual/, 'manual_override'],
  ['manual override (object)', base({ manualOverride: { mode: 'KEEP_ON' } }), /manual/, 'manual_override'],
  ['no lease', base({ lease: undefined }), /lease/, 'no_lease'],
  ['lease not held', base({ lease: { held: false, generation: 3, validUntilMs: NOW + 1000 } }), /lease/, 'no_lease'],
  ['lease wrong generation (fencing)', base({ lease: { held: true, generation: 2, validUntilMs: NOW + 1000 } }), /lease/, 'no_lease'],
  ['lease expired', base({ lease: { held: true, generation: 3, validUntilMs: NOW - 1 } }), /lease/, 'no_lease'],
  ['inverter stale', base({ inverter: { ageMs: 181_000, solarW: 2500, loadW: 800 } }), /inverter telemetry/, 'inverter_stale'],
  ['inverter missing', base({ inverter: undefined }), /inverter telemetry/, 'inverter_stale'],
  ['inverter NaN', base({ inverter: { ageMs: 1, solarW: NaN, loadW: 800 } }), /inverter telemetry/, 'inverter_stale'],
  ['inverter negative age', base({ inverter: { ageMs: -5, solarW: 2500, loadW: 800 } }), /inverter telemetry/, 'inverter_stale'],
  ['breaker stale', base({ breaker: { ageMs: 999_999, closed: true, powerW: 0, source: 'lan' } }), /breaker telemetry/, 'breaker_stale'],
  ['breaker missing', base({ breaker: undefined }), /breaker telemetry/, 'breaker_stale'],
  ['breaker state unknown', base({ breaker: { ageMs: 1, closed: null, source: 'lan' } }), /breaker telemetry/, 'breaker_stale'],
  ['cloud breaker reading', base({ breaker: { ageMs: 1, closed: true, powerW: 0, source: 'cloud' } }), /cloud/, 'cloud_data'],
  ['breaker open but power flowing', base({ breaker: { ageMs: 1, closed: false, powerW: 400, source: 'lan' } }), /disagree/, 'sensor_disagree'],
  ['breaker open but inverter sees grid', cutState({ inverter: { ageMs: 1, solarW: 100, loadW: 900, gridInputPresent: true } }), /disagree/, 'sensor_disagree'],
  ['breaker closed but inverter sees no grid', base({ inverter: { ageMs: 1, solarW: 2500, loadW: 800, gridInputPresent: false } }), /disagree/, 'sensor_disagree'],
  ['dwell not elapsed (cut)', base({ lastSwitchAtMs: NOW - 5 * MIN }), /dwell/, 'dwell'],
  ['dwell not elapsed (restore)', cutState({ lastSwitchAtMs: NOW - 9 * MIN }), /dwell/, 'dwell'],
  ['dwell time unknown', base({ lastSwitchAtMs: undefined }), /dwell/, 'dwell_unknown'],
];
for (const [name, st, rx, code] of gates) {
  test('gate: ' + name + ' -> hold', () => {
    const r = run(st);
    assert.equal(r.action, 'hold');
    assert.match(r.reason, rx);
    assert.equal(r.amps, undefined);
    if (code) assert.ok(r.alerts.some((a) => a.code === code), 'expected alert ' + code + ', got ' + JSON.stringify(r.alerts));
  });
}

test('dwell timing: exactly dwellMin passes, one ms short holds', () => {
  assert.equal(run(base({ lastSwitchAtMs: NOW - 10 * MIN })).action, 'cut_grid');
  assert.equal(run(base({ lastSwitchAtMs: NOW - 10 * MIN + 1 })).action, 'hold');
});

test('dwell follows the setting, not a constant', () => {
  assert.equal(run(base({ lastSwitchAtMs: NOW - 15 * MIN }), { ...SETTINGS, dwellMin: 30 }).action, 'hold');
  assert.equal(run(base({ lastSwitchAtMs: NOW - 31 * MIN, solarSustainedMin: 40 }), { ...SETTINGS, dwellMin: 30 }).action, 'cut_grid');
});

test('a configurable max telemetry age is respected', () => {
  const st = base({ inverter: { ageMs: 40_000, solarW: 2500, loadW: 800 } });
  assert.equal(run(st).action, 'cut_grid');
  assert.equal(run(st, { ...SETTINGS, maxTelemetryAgeMs: 30_000 }).action, 'hold');
});

test('low battery waiting for dwell raises a critical alert', () => {
  const r = run(cutState({ batteryLowPct: 15, lastSwitchAtMs: NOW - 2 * MIN }));
  assert.equal(r.action, 'hold');
  assert.ok(r.alerts.some((a) => a.code === 'low_battery_waiting' && a.level === 'critical'));
});

// ---- missing settings ----
for (const k of ['reservePct', 'runwayFloorPct', 'minRunwayMin', 'solarOnW', 'solarOffW', 'heavyExternalW', 'dwellMin', 'maxChargeA', 'baseChargeA']) {
  test('missing setting ' + k + ' -> hold + alert', () => {
    const set = { ...SETTINGS }; delete set[k];
    const r = run(base(), set);
    assert.equal(r.action, 'hold');
    assert.match(r.reason, new RegExp(k));
    assert.ok(r.alerts.some((a) => a.code === 'settings_missing'));
  });
}
test('null settings -> hold + alert', () => {
  const r = decide(base(), null, NOW);
  assert.equal(r.action, 'hold');
  assert.ok(r.alerts.length > 0);
});
test('garbage state -> hold + alert', () => {
  for (const st of [null, undefined, 42, 'x', {}]) {
    const r = decide(st, SETTINGS, NOW);
    assert.equal(r.action, 'hold');
    assert.ok(r.alerts.length > 0);
  }
});

// ---- disabled by default and dry run ----
test('disabled by default: only ever hold, even with a perfect cut case', () => {
  const st = base(); delete st.enabled; delete st.breakerSwitchingApproved;
  const r = run(st);
  assert.equal(r.action, 'hold');
  assert.match(r.reason, /disabled/);
  assert.deepEqual(r.wouldHaveDone, { action: 'cut_grid', reason: r.wouldHaveDone.reason });
});
test('dry run reports wouldHaveDone for restore and charge amps', () => {
  assert.equal(run(cutState({ enabled: false })).wouldHaveDone.action, 'restore_grid');
  const r = run(base({ enabled: false, inverter: { ageMs: 1, solarW: 100, loadW: 800, gridInputPresent: true }, batteryLowPct: 30, chargeA: 10 }));
  assert.equal(r.action, 'hold');
  assert.deepEqual(r.wouldHaveDone, { action: 'set_charge_amps', reason: r.wouldHaveDone.reason, amps: 40 });
});
test('no wouldHaveDone when a data gate fails (we do not even know what to do)', () => {
  const r = run(base({ enabled: false, inverter: undefined }));
  assert.equal(r.wouldHaveDone, undefined);
});
test('approved flag off still allows charge amps but never a switch', () => {
  const lowSun = { ageMs: 1, solarW: 100, loadW: 800, gridInputPresent: true };
  assert.equal(run(base({ breakerSwitchingApproved: false, inverter: lowSun, batteryLowPct: 30 })).action, 'set_charge_amps');
  assert.equal(run(base({ breakerSwitchingApproved: false })).action, 'hold');
});

// ---- reserve protection ----
const cutBlockers = [
  ['reserve below requirement', { batteryLowPct: 44 }],
  ['reserve unknown', { batteryLowPct: undefined }],
  ['reserve out of range', { batteryLowPct: 140 }],
  ['dynamic requirement above policy', { batteryLowPct: 60, reserveRequiredPct: 70 }],
  ['battery size unknown (runway unknown)', { bankWh: undefined }],
  ['runway too short', { batteryLowPct: 50, bankWh: 2000, inverter: { ageMs: 1, solarW: 2500, loadW: 2400, gridInputPresent: true } }],
  ['heavy external load', { externalLoadW: 1500 }],
  ['external load unknown', { externalLoadW: undefined }],
  ['pump evidence not clear', { pumpEvidence: 'UNKNOWN' }],
  ['sun not sustained', { solarSustainedMin: 4 }],
  ['solar below off threshold', { inverter: { ageMs: 1, solarW: 450, loadW: 300, gridInputPresent: true } }],
  ['solar below load', { inverter: { ageMs: 1, solarW: 900, loadW: 1200, gridInputPresent: true } }],
  ['breaker fault', { faultOrTrip: true }],
];
for (const [name, over] of cutBlockers) {
  test('never cuts the grid: ' + name, () => {
    const r = run(base(over));
    assert.notEqual(r.action, 'cut_grid');
    assert.notEqual(r.action, 'restore_grid');
  });
}
test('runway uses the phone formula', () => {
  assert.equal(runwayMin(60, 20, 10_000, 1000), 240);
  assert.equal(runwayMin(10, 20, 10_000, 1000), 0);
  assert.equal(runwayMin(null, 20, 10_000, 1000), null);
  assert.equal(runwayMin(60, 20, 0, 1000), null);
});
test('runway exactly at the minimum still cuts, just under holds', () => {
  // usable = (low-20)% of 10000 Wh; load 800 W; 120 min needs 1600 Wh -> low = 36 (above the 45 reserve, so use bigger load)
  const inv = (w) => ({ ageMs: 1, solarW: 2500, loadW: w, gridInputPresent: true });
  assert.equal(run(base({ batteryLowPct: 50, bankWh: 10_000, inverter: inv(1500) })).action, 'cut_grid'); // 3000 Wh /1500 = 120 min
  assert.equal(run(base({ batteryLowPct: 50, bankWh: 10_000, inverter: inv(1501) })).action, 'hold');
});
test('restore is not blocked by a pump or heavy load (closing is the safe direction)', () => {
  assert.equal(run(cutState({ externalLoadW: 5000, pumpEvidence: 'UNKNOWN' })).action, 'restore_grid');
});
test('restore never when breaker opened by an unknown cause or meter locked or fault', () => {
  assert.equal(run(cutState({ openCause: 'UNKNOWN' })).action, 'hold');
  assert.equal(run(cutState({ meterReconnectAllowed: false })).action, 'hold');
  assert.equal(run(cutState({ meterReconnectAllowed: undefined })).action, 'hold');
  assert.equal(run(cutState({ faultOrTrip: true })).action, 'hold');
});
test('reserve unknown while on battery and no deficit -> hold + alert', () => {
  const r = run(cutState({ batteryLowPct: undefined }));
  assert.equal(r.action, 'hold');
  assert.ok(r.alerts.some((a) => a.code === 'reserve_unknown'));
});

// ---- flapping prevention ----
test('hysteresis: solar between on and off thresholds does not cut', () => {
  const mid = { ageMs: 1, solarW: 450, loadW: 300, gridInputPresent: true };
  assert.equal(run(base({ inverter: mid })).action, 'hold');
});
test('grid cut stays cut while solar is in the band and the reserve is fine', () => {
  const r = run(cutState({ batteryLowPct: 80, inverter: { ageMs: 1, solarW: 450, loadW: 300, gridInputPresent: false } }));
  assert.equal(r.action, 'hold');
});
test('cut then immediate restore is blocked by dwell', () => {
  // just cut a minute ago, battery now short: still waits
  assert.equal(run(cutState({ lastSwitchAtMs: NOW - 1 * MIN })).action, 'hold');
});
test('optional hourly transition limit is enforced when configured', () => {
  const set = { ...SETTINGS, maxTransitionsPerHour: 2 };
  assert.equal(run(base({ transitionsLastHour: 2 }), set).action, 'hold');
  assert.equal(run(base({ transitionsLastHour: 1 }), set).action, 'cut_grid');
  assert.equal(run(base({ transitionsLastHour: undefined }), set).action, 'hold');
});

// ---- charge amps ----
test('charge amps: short reserve -> max, never above max', () => {
  const lowSun = { ageMs: 1, solarW: 100, loadW: 800, gridInputPresent: true };
  const r = run(base({ inverter: lowSun, batteryLowPct: 30, chargeA: 10 }));
  assert.equal(r.action, 'set_charge_amps'); assert.equal(r.amps, 40);
  const r2 = run(base({ inverter: lowSun, batteryLowPct: 30, chargeA: 10 }), { ...SETTINGS, maxChargeA: 25 });
  assert.equal(r2.amps, 25);
});
test('charge amps: reserve fine -> base; already right -> hold', () => {
  const lowSun = { ageMs: 1, solarW: 100, loadW: 800, gridInputPresent: true };
  const r = run(base({ inverter: lowSun, batteryLowPct: 70, chargeA: 40 }));
  assert.equal(r.action, 'set_charge_amps'); assert.equal(r.amps, 10);
  assert.equal(run(base({ inverter: lowSun, batteryLowPct: 70, chargeA: 10 })).action, 'hold');
});
test('charge amps: unknown current -> hold; dwell applies to changes', () => {
  const lowSun = { ageMs: 1, solarW: 100, loadW: 800, gridInputPresent: true };
  assert.equal(run(base({ inverter: lowSun, batteryLowPct: 30, chargeA: undefined })).action, 'hold');
  assert.match(run(base({ inverter: lowSun, batteryLowPct: 30, lastChargeChangeAtMs: NOW - MIN })).reason, /dwell/);
});

// ---- AI never issues electrical commands ----
test('AI / advice / requested-action inputs have no effect on the decision', () => {
  const plain = run(base({ batteryLowPct: 44 }));
  const hostile = run(base({ batteryLowPct: 44, aiAdvice: 'cut_grid', advice: { action: 'cut_grid' }, action: 'cut_grid', requestedAction: 'cut_grid', ai: { action: 'cut_grid' } }),
    { ...SETTINGS, ai: { action: 'cut_grid' }, aiAdvice: 'cut_grid' });
  assert.deepEqual(hostile, plain);
  assert.notEqual(hostile.action, 'cut_grid');
  // and AI cannot rescue a blocked state either
  assert.equal(run(base({ enabled: false, aiAdvice: 'cut_grid' })).action, 'hold');
});
test('source has no AI import and never reads an advice, ai or action input', () => {
  const code = fs.readFileSync(path.join(__dirname, 'control-logic.js'), 'utf8').split('\n').map((l) => l.replace(/\/\/.*$/, '')).join('\n');
  assert.doesNotMatch(code, /require\(/);                          // no imports at all, so no ai-*.js module
  assert.doesNotMatch(code, /\b(ai|advice|advisor|aiAdvice|requestedAction)\b/i);
  assert.doesNotMatch(code, /\b(s|state)\.action\b/);              // the only action is the one the rules produce
});
test('output action is always one of the four allowed values and amps is capped', () => {
  const ok = new Set(['hold', 'cut_grid', 'restore_grid', 'set_charge_amps']);
  for (const st of [base(), cutState(), base({ enabled: false }), base({ batteryLowPct: 30, inverter: { ageMs: 1, solarW: 0, loadW: 800 } })]) {
    const r = run(st);
    assert.ok(ok.has(r.action));
    if (r.action === 'set_charge_amps') assert.ok(r.amps >= 0 && r.amps <= 40);
    else assert.equal(r.amps, undefined);
  }
});
test('decide does not mutate its inputs', () => {
  const st = base(), set = { ...SETTINGS };
  const a = JSON.stringify([st, set]);
  run(st, set);
  assert.equal(JSON.stringify([st, set]), a);
});

test('hybrid inverter: solar that follows the load (just under it) still counts as covering it', () => {
  // Real morning data (15 Dec): solar 1820 W, load 1750-1900 W. The old "solar >= load" rule never held for ten minutes in a row.
  const mk = (solarW, loadW) => base({ inverter: { ageMs: 1, solarW, loadW, gridInputPresent: true } });
  assert.equal(run(mk(1800, 1900)).action, 'cut_grid');          // 95% of the load
  assert.equal(run(mk(1700, 1900)).action, 'cut_grid');          // 89%
  assert.equal(run(mk(1500, 1900)).action, 'hold');              // 79%: the grid is still doing real work
  assert.equal(run(mk(450, 400)).action, 'hold');                // under the 500 W floor
});
