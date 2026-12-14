'use strict';
// The owner's "Request grid ON/OFF": answered by the server controller, with fake breaker and sender. Nothing physical.
const test = require('node:test');
const assert = require('node:assert');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { Authority } = require('../authority');
const { SharedLog } = require('../shared');
const { createGridRequestHandler } = require('../grid-requests');

const HOST = 'host-collector-1', B = 'phone-B-0002', T = Date.UTC(2026, 11, 14, 6);
let n = 0; const op = () => `op-${String(++n).padStart(8, '0')}`;

function boot({ closed = true, batt = 90, pump = 'CLEAR', gates = true, dryRun = false, fault = null, sendResult = { outcome: 'confirmed' }, loadW = 300, ageMs = 5000 } = {}) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'greq-'));
  const authority = new Authority({ file: path.join(dir, 'a.jsonl') });
  authority.enroll(B, 'B'); authority.heartbeat(B, authority.generation);
  const hostOk = (id, g) => id === HOST && g === authority.generation;
  const shared = new SharedLog({ file: path.join(dir, 's.jsonl'), now: () => T, generation: () => authority.generation, intentGen: () => authority.intent.gen,
    isController: (id, g) => hostOk(id, g) || (id === authority.controllerId && g === authority.generation && authority.status().controllerHealthy) });
  const calls = []; const noted = [];
  const sender = { fault, config: () => ({ enabled: gates, breakerSwitchingApproved: gates, commandsEnabled: gates, dryRun }),
    sendManual: async (action, id) => { calls.push(action); return sendResult; } };
  const live = { closed };
  const snapshot = () => ({ now: T, settings: { reservePct: 45, runwayFloorPct: 20, minRunwayMin: 120 },
    state: { authorityGeneration: 1, pumpEvidence: pump, inverter: { ageMs, loadW, solarW: 900 }, breaker: { closed: live.closed }, batteryLowPct: batt, bankWh: 5520 } });
  const h = createGridRequestHandler({ shared, authority, hostId: HOST, sender, snapshot, extra: () => ({ pumpEvidence: pump }),
    readBreaker: async () => ({ closed: live.closed }), now: () => T, onSwitched: (on) => noted.push(on) });
  const ask = (value, id = 'r' + (++n)) => { const r = shared.write({ deviceId: B, generation: authority.generation, opId: op(), type: 'request.submit', payload: { requestId: id, kind: 'grid', target: 'grid', value } }); assert.ok(r.ok, r.reason); return id; };
  return { shared, authority, h, ask, calls, noted, live, close: () => { authority.close(); shared.close(); } };
}
const state = (s, id) => s.shared.requests.get(id);

test('grid ON with open gates: sent once, confirmed by read-back, closed as CONFIRMED', async () => {
  const s = boot({ closed: false });
  s.live.closed = false;
  const id = s.ask('ON'); await s.h.tick();
  assert.deepStrictEqual(s.calls, ['restore_grid']);
  assert.strictEqual(state(s, id).state, 'CONFIRMED');
  assert.deepStrictEqual(s.noted, [true]);
  await s.h.tick(); assert.strictEqual(s.calls.length, 1);   // never a second attempt
  s.close();
});

test('gates closed: refused plainly as not_commissioned, nothing sent', async () => {
  const s = boot({ closed: false, gates: false });
  const id = s.ask('ON'); await s.h.tick();
  assert.strictEqual(s.calls.length, 0);
  assert.strictEqual(state(s, id).state, 'REJECTED');
  assert.strictEqual(state(s, id).reason, 'not_commissioned');
  s.close();
});

test('dry run is refused as not_commissioned too', async () => {
  const s = boot({ closed: false, dryRun: true });
  const id = s.ask('ON'); await s.h.tick();
  assert.strictEqual(s.calls.length, 0); assert.strictEqual(state(s, id).reason, 'not_commissioned');
  s.close();
});

test('grid ON when it is already on: confirmed without sending anything', async () => {
  const s = boot({ closed: true });
  const id = s.ask('ON'); await s.h.tick();
  assert.strictEqual(s.calls.length, 0); assert.strictEqual(state(s, id).state, 'CONFIRMED');
  s.close();
});

test('grid OFF is refused when the pump may be running, the battery is low, or data is old', async () => {
  for (const [opts, why] of [[{ pump: 'RUNNING' }, 'pump'], [{ batt: 30 }, 'battery'], [{ ageMs: 120000 }, 'old'], [{ pump: null }, 'pump unknown']]) {
    const s = boot({ closed: true, ...opts });
    const id = s.ask('OFF'); await s.h.tick();
    assert.strictEqual(s.calls.length, 0, why);
    assert.strictEqual(state(s, id).state, 'REJECTED', why);
    assert.match(state(s, id).reason, /^interlock:/, why);
    s.close();
  }
});

test('grid OFF with everything safe is sent, and a failed read-back is UNCONFIRMED, never done', async () => {
  const s = boot({ closed: true, sendResult: { outcome: 'fault', ok: false } });
  const id = s.ask('OFF'); await s.h.tick();
  assert.deepStrictEqual(s.calls, ['cut_grid']);
  assert.strictEqual(state(s, id).state, 'UNCONFIRMED');
  assert.deepStrictEqual(s.noted, []);
  s.close();
});

test('a latched fault refuses every request', async () => {
  const s = boot({ closed: false, fault: { code: 'readback_timeout' } });
  const id = s.ask('ON'); await s.h.tick();
  assert.strictEqual(s.calls.length, 0); assert.strictEqual(state(s, id).state, 'REJECTED');
  s.close();
});

test('a sender that throws leaves the request UNCONFIRMED and the handler alive', async () => {
  const s = boot({ closed: false });
  const dir = s;
  s.h = createGridRequestHandler({ shared: s.shared, authority: s.authority, hostId: HOST, sender: { fault: null, config: () => ({ enabled: true, breakerSwitchingApproved: true, commandsEnabled: true, dryRun: false }), sendManual: async () => { throw new Error('boom'); } },
    snapshot: () => ({ now: T, settings: {}, state: { authorityGeneration: 1, inverter: { ageMs: 1000, loadW: 100 }, breaker: { closed: false }, batteryLowPct: 90, bankWh: 5520 } }), readBreaker: async () => ({ closed: false }), now: () => T });
  const id = s.ask('ON'); await s.h.tick();
  assert.strictEqual(state(s, id).state, 'UNCONFIRMED');
  s.close();
});
