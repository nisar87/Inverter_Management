'use strict';
const test = require('node:test');
const assert = require('node:assert');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { EnergyLedger } = require('../energy-ledger');

const MIN = 60_000, H = 60 * MIN, T0 = Date.UTC(2026, 11, 12, 0, 0, 0);
const tmp = () => path.join(fs.mkdtempSync(path.join(os.tmpdir(), 'led-')), 'energy.jsonl');
const r = (l, counter, t, o = {}) => l.ingest({ stream: 'breaker', source: o.source || 'rest', counter, recvTs: t, deviceTs: o.deviceTs ?? null, key: o.key });

test('counts consecutive readings and reports them as exact', () => {
  const l = new EnergyLedger();
  assert.equal(r(l, 1000, T0).status, 'first');
  assert.equal(r(l, 1003, T0 + 2 * MIN).status, 'counted');
  assert.equal(r(l, 1003, T0 + 4 * MIN).status, 'same');
  assert.equal(r(l, 1010, T0 + 6 * MIN).status, 'counted');
  const u = l.usageBetween('breaker', T0, T0 + 6 * MIN);
  assert.equal(u.exact, 10); assert.equal(u.recovered, 0); assert.equal(u.unavailable, false);
});

test('the same device report from LAN, REST and MQTT is counted once', () => {
  const l = new EnergyLedger();
  r(l, 500, T0, { deviceTs: T0, source: 'lan' });
  assert.equal(r(l, 505, T0 + MIN, { deviceTs: T0 + MIN, source: 'lan' }).status, 'counted');
  assert.equal(r(l, 505, T0 + MIN + 900, { deviceTs: T0 + MIN, source: 'rest' }).status, 'duplicate');
  assert.equal(r(l, 505, T0 + MIN + 400, { deviceTs: T0 + MIN, source: 'mqtt' }).status, 'duplicate');
  assert.equal(l.usageBetween('breaker', T0, T0 + MIN).exact, 5);
});

test('a late reading is kept out of the totals', () => {
  const l = new EnergyLedger();
  r(l, 100, T0, { deviceTs: T0 }); r(l, 110, T0 + 4 * MIN, { deviceTs: T0 + 4 * MIN });
  assert.equal(r(l, 104, T0 + 5 * MIN, { deviceTs: T0 + 2 * MIN }).status, 'late');
  assert.equal(l.usageBetween('breaker', T0, T0 + 4 * MIN).exact, 10);
});

test('a one-off decrease is a glitch: discarded, nothing lost or invented', () => {
  const l = new EnergyLedger();
  r(l, 100, T0); assert.equal(r(l, 50, T0 + 2 * MIN).status, 'quarantined');
  assert.equal(r(l, 102, T0 + 4 * MIN).status, 'glitch_discarded');
  assert.equal(l.usageBetween('breaker', T0, T0 + 4 * MIN).total, 2);
  assert.equal(l.status('breaker').pending, null);
});

test('a confirmed reset to zero leaves an UNKNOWN span, never zero use', () => {
  const l = new EnergyLedger();
  r(l, 1000, T0); r(l, 1004, T0 + 2 * MIN);
  assert.equal(r(l, 0, T0 + 4 * MIN).reason, 'reset_zero');
  assert.equal(r(l, 3, T0 + 6 * MIN).status, 'reset_confirmed');
  const u = l.usageBetween('breaker', T0, T0 + 6 * MIN);
  assert.equal(u.exact, 4 + 3); assert.equal(u.unknownMs, 2 * MIN);
  assert.ok(u.uncoveredMs === 0);
  assert.equal(l.status('breaker').anomalies.at(-1).kind, 'reset_confirmed');
});

test('an implausible jump is held; if the counter continues from it, the energy is kept as recovered', () => {
  const l = new EnergyLedger();
  r(l, 100, T0); r(l, 103, T0 + 2 * MIN);
  assert.equal(r(l, 5103, T0 + 4 * MIN).reason, 'jump');           // 50 kWh in 2 minutes
  assert.equal(r(l, 5106, T0 + 6 * MIN).status, 'jump_confirmed');
  const u = l.usageBetween('breaker', T0, T0 + 6 * MIN);
  assert.equal(u.recovered, 5000); assert.equal(u.exact, 3 + 3);
});

test('an implausible jump that does not continue is discarded', () => {
  const l = new EnergyLedger();
  r(l, 100, T0); r(l, 103, T0 + 2 * MIN); r(l, 99999, T0 + 4 * MIN);
  assert.equal(r(l, 105, T0 + 6 * MIN).status, 'glitch_discarded');
  assert.equal(l.usageBetween('breaker', T0, T0 + 6 * MIN).total, 5);
});

test('a long silence gives a RECOVERED total; a day cut inside it is estimated, not exact', () => {
  const l = new EnergyLedger();
  r(l, 1000, T0 + 22 * H); r(l, 1010, T0 + 22 * H + 2 * MIN);
  r(l, 1090, T0 + 26 * H);                                           // back after a 4 h outage, crossing local midnight? (UTC+5 offset below)
  const whole = l.usageBetween('breaker', T0 + 22 * H, T0 + 27 * H);
  assert.equal(whole.exact, 10); assert.equal(whole.recovered, 80);
  const part = l.usageBetween('breaker', T0 + 22 * H + 2 * MIN, T0 + 24 * H);
  assert.equal(part.recovered, 0); assert.ok(part.estimated > 0 && part.estimated < 80);
});

test('a period with no readings is UNAVAILABLE, not zero', () => {
  const l = new EnergyLedger();
  r(l, 1000, T0); r(l, 1005, T0 + 2 * MIN);
  const u = l.usageBetween('breaker', T0 + 5 * H, T0 + 6 * H);
  assert.equal(u.unavailable, true); assert.equal(u.total, null); assert.equal(u.uncoveredMs, H);
  assert.equal(new EnergyLedger().usageBetween('nobody', T0, T0 + H).unavailable, true);
});

test('daily totals use the local day (UTC+5) and add up to the whole', () => {
  const l = new EnergyLedger({ tzOffsetMin: 300 });
  const local = Date.UTC(2026, 11, 12, 19, 0, 0);                    // 00:00 on 13 December local time
  for (let i = 0; i <= 48; i++) r(l, 1000 + i * 10, local - 12 * H + i * 30 * MIN);
  const d = l.dailyTotals('breaker', local - 12 * H, local + 12 * H);
  assert.equal(d.length, 2);
  assert.equal(d[0].dayStart, local - 24 * H);
  assert.equal(Math.round(d[0].total + d[1].total), 480);
});

test('journal: restart rebuilds the same totals and anomalies; a second writer is refused', () => {
  const f = tmp();
  let l = new EnergyLedger({ file: f });
  r(l, 1000, T0); r(l, 1004, T0 + 2 * MIN); r(l, 0, T0 + 4 * MIN); r(l, 2, T0 + 6 * MIN);
  const before = l.usageBetween('breaker', T0, T0 + 6 * MIN);
  assert.throws(() => new EnergyLedger({ file: f }), /in use/);
  l.close();
  l = new EnergyLedger({ file: f });
  assert.deepEqual(l.usageBetween('breaker', T0, T0 + 6 * MIN), before);
  assert.equal(r(l, 2, T0 + 6 * MIN, { key: undefined }).status, 'duplicate');   // replay of the same reading is harmless
  l.close();
  const lines = fs.readFileSync(f, 'utf8').trim().split('\n').map(JSON.parse);
  assert.ok(lines.every(x => x.type === 'reading' && 'decision' in x));       // raw audit trail kept
});

test('torn final line is repaired and a corrupt journal is refused', () => {
  const f = tmp();
  let l = new EnergyLedger({ file: f }); r(l, 10, T0); r(l, 12, T0 + MIN); l.close();
  fs.appendFileSync(f, '{"v":1,"type":"read');                      // power cut mid-write
  l = new EnergyLedger({ file: f });
  assert.equal(l.usageBetween('breaker', T0, T0 + MIN).exact, 2); l.close();
  fs.appendFileSync(f, 'garbage\n{"x":1}\n');
  assert.throws(() => new EnergyLedger({ file: f }), /corrupt/);
});

test('bad input is rejected', () => {
  const l = new EnergyLedger();
  for (const bad of [{ counter: -1 }, { counter: 1.5 }, { counter: '7' }, { stream: '../x' }, { source: 'LAN!' }, { recvTs: NaN }])
    assert.equal(l.ingest({ stream: 'breaker', source: 'rest', counter: 1, recvTs: T0, ...bad }).status, 'rejected');
});
