'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const { IntelligenceProjection, HOLD } = require('../intelligence');
const T = Date.UTC(2026, 11, 9, 8), A = 'phone-master-0001', B = 'phone-viewer-0002', EQ = 'a'.repeat(32);
function sample(at = T, extra = {}) {
  return { schema: 1, issuedAt: at, equipment: EQ,
    forecast: { days: [{ date: '2026-12-10', lowKwh: 6.1, kwh: 8.4, referenceKwh: 11 }], quality: { days: 21, errorPct: 14 } },
    night: { fromMinute: 29_000_000, toMinute: 29_000_660, lowKwh: 2, typicalKwh: 2.6, highKwh: 3.2, nights: 14 },
    reserve: { requiredPct: 54, reasons: ['NIGHT_DEMAND_HIGH'], lowPct: 71, uncertaintyPct: 9, calibration: 'CALIBRATED' },
    recovery: { active: false, tierA: null, reason: 'WAITING' },
    plan: { chosen: 'SOLAR_BATTERY_THEN_GRID', why: 'Least grid energy.', outcomes: [{ strategy: 'GRID_ON', feasible: true, dawnLowPct: 71, gridKwhHigh: 3.2, blockedBy: [] }] },
    decision: { action: 'HOLD', reason: 'Simulation.', change: 'Nothing.', codes: ['SIMULATION'], atMs: at - 1000 },
    maintenance: [{ id: 'panels.clean', title: 'Clean panels', status: 'DUE', dueMs: at }],
    pump: { evidence: 'CLEAR', abnormal: [] },
    reports: [{ kind: 'daily', period: '2026-12-09', text: 'A sunny day.', source: 'local', atMs: at - 5000 }], ...extra };
}
function fixture() {
  const clock = { wall: T, mono: 1000 }; let generation = 1, owner = A, equipment = EQ;
  const p = new IntelligenceProjection({ now: () => clock.wall, mono: () => clock.mono, equipmentOf: () => equipment, isController: (id, g) => id === owner && g === generation });
  return { p, clock, transfer() { generation++; owner = B; }, replace(e) { equipment = e; },
    put(s, id = A, g = generation) { return p.publish(id, { generation: g, snapshot: s }); } };
}

test('only the current controller publishes, and the schema is strict', () => {
  const f = fixture();
  assert.equal(f.put(sample(), B).reason, 'not_controller');
  assert.equal(f.put({ ...sample(), latitude: 33 }).reason, 'invalid');
  assert.equal(f.put(sample(T, { reserve: { ...sample().reserve, requiredPct: 140 } })).reason, 'invalid');
  assert.equal(f.put(sample(T, { plan: { ...sample().plan, chosen: 'CLOSE_BREAKER' } })).reason, 'invalid');
  assert.equal(f.put(sample(T, { reports: [{ ...sample().reports[0], text: 'x'.repeat(5000) }] })).reason, 'invalid');
  assert.ok(f.put(sample()).ok);
  const r = f.p.read();
  assert.equal(r.snapshot.by, A); assert.equal(r.snapshot.data.forecast.days[0].kwh, 8.4);
});

test('repeated delivery is idempotent; older and conflicting snapshots are refused', () => {
  const f = fixture();
  assert.ok(f.put(sample()).ok); assert.ok(f.put(sample()).ok);
  assert.equal(f.put(sample(T, { pump: { evidence: 'PUMP_ACTIVE', abnormal: [] } })).reason, 'conflict');
  f.clock.wall += 60_000; f.clock.mono += 60_000;
  assert.ok(f.put(sample(T + 60_000)).ok);
  assert.equal(f.put(sample(T)).reason, 'older');
});

test('transfer, equipment replacement and age withdraw the shared view', () => {
  let f = fixture(); assert.ok(f.put(sample()).ok);
  f.transfer(); assert.equal(f.p.read().snapshot, null);
  f = fixture(); assert.ok(f.put(sample()).ok);
  f.replace('b'.repeat(32)); assert.equal(f.p.read().snapshot, null);
  assert.equal(f.put(sample()).reason, 'equipment_changed');
  f = fixture(); assert.ok(f.put(sample()).ok);
  f.clock.mono += HOLD; f.clock.wall += HOLD; assert.equal(f.p.read().snapshot, null);
  f = fixture(); f.clock.mono = 5000; assert.ok(f.put(sample()).ok); f.clock.mono = 10; assert.equal(f.p.read().snapshot, null);
});

test('withdrawal by the controller clears the shared view', () => {
  const f = fixture(); assert.ok(f.put(sample()).ok); assert.ok(f.put(null).ok); assert.equal(f.p.read().snapshot, null);
});
