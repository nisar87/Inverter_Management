'use strict';
// Failure-mode scenarios: each test shows that when something goes wrong, the control path fails SAFE.
// "Safe" means: hold, raise an alert, refuse the command, and never send anything to the equipment.
// Everything is fake: fake clock, fake transport (it only counts calls), temp folders. No network, no real keys.
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { decide } = require('../control-logic');
const { Authority } = require('../authority');
const { OutageLog } = require('../outage-log');
const { createConnector, verifyLedger } = require('../tuya-connector');

// ---------- fakes ----------
const TOKEN = { t: 1_000_000, uid: 'fake-uid', expire_time: 7200, access_token: 'FAKE_ACCESS_TOKEN_0000', refresh_token: 'FAKE_REFRESH_TOKEN_0000' };
const tmp = () => fs.mkdtempSync(path.join(os.tmpdir(), 'failure-modes-'));
const fakeClock = (start = 1_000_000) => { let n = start; return { now: () => n, set: (v) => { n = v; }, add: (v) => { n += v; } }; };

// Every fake transport is remembered with a tag, so the last test can prove the "default flags" ones never sent.
const allTransports = [];
function fakeTransport(tag, extra = {}) {
  const calls = { refresh: 0, status: 0, command: 0 };
  const sent = [];
  const tr = {
    tag, calls, sent,
    async refreshToken() { calls.refresh++; return { ...TOKEN, access_token: 'FAKE_ACCESS_NEW_' + calls.refresh, t: 99_000_000, expire_time: 7200 }; },
    async fetchStatus() { calls.status++; return { online: true, status: { phase_a: 'CXYACKwAAdU=', switch: true } }; },
    async sendCommand(tok, cmd) { calls.command++; sent.push(cmd); return { success: true }; },
    ...extra,
  };
  allTransports.push(tr);
  return tr;
}
// tag 'default' = the connector keeps its default (off) flags. tag 'enabled' = the test turned commands on on purpose.
function makeConnector({ tag = 'default', clock = fakeClock(), transport, dir = tmp(), opts = {} } = {}) {
  const tr = transport || fakeTransport(tag);
  const c = createConnector({ stateDir: dir, transport: tr, clock, initialTokenInfo: TOKEN, random: () => 0.5, ...opts });
  return { c, tr, clock, dir };
}
const ENABLED = { commandsEnabled: true, breakerSwitchingApproved: true };

// ---------- a healthy picture of the house, for the decision function ----------
const NOW = 10_000_000;
const settings = { reservePct: 30, runwayFloorPct: 20, minRunwayMin: 60, solarOnW: 500, solarOffW: 1000, heavyExternalW: 1500, dwellMin: 10, maxChargeA: 20, baseChargeA: 10 };
function goodState(over = {}) {
  return {
    enabled: true, breakerSwitchingApproved: true, manualOverride: false,
    lease: { held: true, generation: 1, validUntilMs: NOW + 100_000 }, authorityGeneration: 1,
    inverter: { ageMs: 1000, solarW: 3000, loadW: 1000, gridInputPresent: true },
    breaker: { ageMs: 1000, closed: true, powerW: 900, source: 'local' },
    batteryLowPct: 80, reserveRequiredPct: 30, bankWh: 10_000, externalLoadW: 0, pumpEvidence: 'CLEAR',
    solarSustainedMin: 30, deficitSustainedMin: 0, lastSwitchAtMs: NOW - 3_600_000, lastChargeChangeAtMs: NOW - 3_600_000,
    transitionsLastHour: 0, chargeA: 10, openCause: 'CONTROLLER_CONFIRMED', meterReconnectAllowed: true,
    ...over,
  };
}
const codes = (d) => d.alerts.map((a) => a.code);

test('sanity: the healthy picture really does produce a grid cut (so the failure tests below mean something)', () => {
  assert.equal(decide(goodState(), settings, NOW).action, 'cut_grid');
});

// (1) Cloud / telemetry goes stale in the middle of a decision.
test('(1) stale telemetry mid-decision: hold + alert, nothing sent', async () => {
  // The decision function only says what it would do; it has no way to send. Old data must turn "cut" into "hold".
  const stale = goodState({ inverter: { ageMs: 400_000, solarW: 3000, loadW: 1000, gridInputPresent: true } });
  const d = decide(stale, settings, NOW);
  assert.equal(d.action, 'hold');
  assert.ok(codes(d).includes('inverter_stale'));
  assert.equal(d.alerts.find((a) => a.code === 'inverter_stale').level, 'critical');
  // A breaker reading that is missing altogether is treated the same way.
  const noBreaker = decide(goodState({ breaker: undefined }), settings, NOW);
  assert.equal(noBreaker.action, 'hold');
  assert.ok(codes(noBreaker).includes('breaker_stale'));

  // The connector side: data that was fresh goes stale as the clock moves on while the cloud stays silent.
  const { c, tr, clock } = makeConnector();
  await c.poll();
  assert.equal(c.getLatest().fresh, true);
  clock.add(60_000); // 60 s later, longer than the 30 s freshness limit, and no new data came
  assert.equal(c.getLatest().fresh, false);
  assert.equal(c.getLatest().values.phase_a.fresh, false);
  assert.equal(tr.calls.command, 0);
});

// (2) Token refresh keeps failing.
test('(2) token refresh fails repeatedly: health goes degraded then down, commands refused, outage opens once', async () => {
  const clock = fakeClock();
  const tr = fakeTransport('default', { async refreshToken() { this.calls.refresh++; throw new Error('cloud says no for FAKE_REFRESH_TOKEN_0000'); } });
  const { c } = makeConnector({ clock, transport: tr });
  const opened = [];
  const outages = new OutageLog({ now: clock.now, failuresToOpen: 3, successesToClose: 2, onEvent: (e) => opened.push(e.type) });
  clock.set(TOKEN.t + TOKEN.expire_time * 1000 + 1000); // the token has already ended, so every poll must refresh it
  c.acquireFence();

  const states = [];
  for (let i = 0; i < 6; i++) {
    const r = await c.poll();
    assert.equal(r.ok, false);
    states.push(c.health().state);
    outages.observe('tuya', c.health().state === 'ok', { reason: 'token refresh failed' });
    clock.add(20 * 60 * 1000); // past any back-off and the circuit pause, so each loop is a real attempt
  }
  assert.equal(states[0], 'degraded');
  assert.equal(states[4], 'down');
  assert.ok(!String(c.health().lastError).includes('FAKE_REFRESH_TOKEN_0000'), 'the secret must be hidden in the error text');

  // Right after a failed attempt the circuit is open and a command is refused (even with commands switched on).
  const { c: c2, tr: tr2, clock: clock2 } = makeConnector({ tag: 'enabled', opts: ENABLED, transport: fakeTransport('enabled', { async refreshToken() { throw new Error('nope'); } }) });
  clock2.set(TOKEN.t + TOKEN.expire_time * 1000 + 1000);
  for (let i = 0; i < 5; i++) { await c2.poll(); clock2.add(20 * 60 * 1000); }
  await c2.poll(); // fails again, circuit opens just now
  const fence = c2.acquireFence();
  const out = await c2.sendCommand({ idempotencyKey: 'k-2', code: 'switch', value: false, fence });
  assert.equal(out.outcome, 'refused');
  assert.equal(out.reason, 'circuit-open');
  assert.equal(tr2.calls.command, 0);

  // The outage record opened exactly once, and not before three failures in a row.
  assert.deepEqual(opened, ['outage_open']);
  assert.equal(outages.status().open.length, 1);
  assert.equal(outages.status().open[0].cause.status, 'suspected');
  assert.equal(tr.calls.command, 0);
});

// (3) Server restarts while a command was still pending.
test('(3) restart with a pending command: request without result, nothing re-sent, same key blocks a duplicate', async () => {
  const dir = tmp();
  // First life of the server: the cloud call never answers, then the process "dies".
  const hang = fakeTransport('enabled', { sendCommand() { this.calls.command++; return new Promise(() => {}); } });
  const first = makeConnector({ tag: 'enabled', dir, transport: hang, opts: ENABLED });
  const fence = first.c.acquireFence();
  first.c.sendCommand({ idempotencyKey: 'pending-1', code: 'switch', value: false, fence }); // deliberately not awaited
  await new Promise((r) => setImmediate(r));
  assert.equal(hang.calls.command, 1);

  // Second life: a new connector reads the same folder.
  const second = makeConnector({ tag: 'enabled', dir, opts: ENABLED });
  const ledger = verifyLedger(path.join(dir, 'command-ledger.jsonl'));
  assert.equal(ledger.ok, true);
  assert.deepEqual(ledger.entries.map((e) => e.type), ['request']); // a request, and no result
  await second.c.poll();
  assert.equal(second.tr.calls.command, 0, 'nothing is re-sent on its own after a restart');

  // Someone (or a retry loop) asks again with the same key: the outcome of the first try is unknown, so refuse.
  const again = await second.c.sendCommand({ idempotencyKey: 'pending-1', code: 'switch', value: false, fence: second.c.fence });
  assert.equal(again.outcome, 'refused');
  assert.equal(again.reason, 'outcome-unknown');
  assert.equal(second.tr.calls.command, 0);
});

// (4) Controller lease lapses.
test('(4) lease lapses: old controller refused, takeover bumps generation, old fencing token rejected', async () => {
  const clock = fakeClock(1_000_000);
  const a = new Authority({ file: null, now: clock.now, mono: clock.now, leaseMs: 60_000 });
  const A = 'phone-A-0001', B = 'phone-B-0002';
  a.enroll(A); a.enroll(B);
  a.heartbeat(A, a.generation);
  const ask = (id) => a.authorizeAutomatic({ deviceId: id, controllerGeneration: a.generation, intentGen: a.intent.gen });
  assert.equal(ask(A).allowed, true);

  const { c, tr } = makeConnector({ tag: 'enabled', opts: ENABLED });
  const oldFence = c.acquireFence(); // phone A's fencing token

  clock.add(61_000); // A stops renewing; the lease runs out
  assert.equal(ask(A).reason, 'lease_lapsed');
  assert.equal(a.heartbeat(A, a.generation).reason, 'lease_lapsed');
  assert.equal(a.status().state, 'lapsed');

  // The owner takes over, but only once the old controller has been silent long enough.
  assert.equal(a.takeover(B, { acknowledged: true }).reason, 'controller_recently_active');
  clock.add(70_000);
  const gen = a.generation;
  assert.equal(a.takeover(B, { acknowledged: true }).ok, true);
  assert.equal(a.generation, gen + 1);
  assert.equal(ask(A).reason, 'not_controller');
  a.heartbeat(B, a.generation);
  assert.equal(ask(B).allowed, true);

  // The new controller takes a higher fencing token; the old one is rejected at the connector.
  const newFence = c.acquireFence();
  assert.ok(newFence > oldFence);
  const out = await c.sendCommand({ idempotencyKey: 'old-1', code: 'switch', value: false, fence: oldFence });
  assert.equal(out.outcome, 'fenced');
  assert.equal(tr.calls.command, 0);
});

// (5) Two controllers claim at once.
test('(5) two controllers claim at once: only the fenced (newest) one can send', async () => {
  const { c, tr } = makeConnector({ tag: 'enabled', opts: ENABLED });
  const fenceA = c.acquireFence();
  const fenceB = c.acquireFence(); // B claims a moment later and wins
  const [a, b] = await Promise.all([
    c.sendCommand({ idempotencyKey: 'from-A', code: 'switch', value: false, fence: fenceA }),
    c.sendCommand({ idempotencyKey: 'from-B', code: 'switch', value: true, fence: fenceB }),
  ]);
  assert.equal(a.outcome, 'fenced');
  assert.equal(b.outcome, 'sent');
  assert.equal(tr.calls.command, 1);
  assert.deepEqual(tr.sent, [{ code: 'switch', value: true }]);

  // Same idea at the authority: a second phone cannot act as controller or take over from a healthy one.
  const clock = fakeClock(5_000_000);
  const auth = new Authority({ file: null, now: clock.now, mono: clock.now });
  auth.enroll('phone-A-0001'); auth.enroll('phone-B-0002');
  auth.heartbeat('phone-A-0001', auth.generation);
  assert.equal(auth.heartbeat('phone-B-0002', auth.generation).reason, 'not_controller');
  assert.equal(auth.takeover('phone-B-0002', { acknowledged: true }).reason, 'controller_recently_active');
  assert.equal(auth.authorizeAutomatic({ deviceId: 'phone-B-0002', controllerGeneration: auth.generation, intentGen: 0 }).reason, 'not_controller');
});

// (6) Inverter and breaker disagree.
test('(6) inverter and breaker sensors disagree: hold + critical alert', () => {
  // Breaker says OPEN, but the inverter still sees the grid.
  const d1 = decide(goodState({ breaker: { ageMs: 1000, closed: false, powerW: 0, source: 'local' } }), settings, NOW);
  assert.equal(d1.action, 'hold');
  assert.ok(codes(d1).includes('sensor_disagree'));
  // Breaker says OPEN, but power is flowing through it.
  const d2 = decide(goodState({ breaker: { ageMs: 1000, closed: false, powerW: 400, source: 'local' }, inverter: { ageMs: 1000, solarW: 3000, loadW: 1000, gridInputPresent: false } }), settings, NOW);
  assert.equal(d2.action, 'hold');
  assert.ok(codes(d2).includes('sensor_disagree'));
  // Breaker says CLOSED, but the inverter sees no grid.
  const d3 = decide(goodState({ inverter: { ageMs: 1000, solarW: 3000, loadW: 1000, gridInputPresent: false } }), settings, NOW);
  assert.equal(d3.action, 'hold');
  const alert = d3.alerts.find((a) => a.code === 'sensor_disagree');
  assert.equal(alert.level, 'critical');
});

// (7) The clock steps backwards.
test('(7) clock steps backwards: no revived lease, no negative age treated as fresh', async () => {
  // (a) A lapsed lease stays lapsed even if the clock jumps back to before it started.
  const clock = fakeClock(1_000_000);
  const a = new Authority({ file: null, now: clock.now, mono: clock.now, leaseMs: 60_000 });
  a.enroll('phone-A-0001');
  a.heartbeat('phone-A-0001', a.generation);
  clock.add(61_000);
  assert.equal(a.status().state, 'lapsed');
  clock.set(500_000); // back in time
  assert.equal(a.status().state, 'lapsed');
  assert.equal(a.heartbeat('phone-A-0001', a.generation).reason, 'lease_lapsed');
  assert.equal(a.authorizeAutomatic({ deviceId: 'phone-A-0001', controllerGeneration: a.generation, intentGen: 0 }).allowed, false);

  // (b) Without a lease option: a heartbeat followed by a backwards step gives a negative age, which is never "fresh".
  const c2 = fakeClock(2_000_000);
  const b = new Authority({ file: null, now: c2.now, mono: c2.now });
  b.enroll('phone-A-0001'); b.enroll('phone-B-0002');
  b.heartbeat('phone-A-0001', b.generation);
  c2.add(-5000);
  assert.equal(b.authorizeAutomatic({ deviceId: 'phone-A-0001', controllerGeneration: b.generation, intentGen: 0 }).reason, 'clock_rollback');
  assert.equal(b.status().controllerHealthy, false);
  assert.equal(b.takeover('phone-B-0002', { acknowledged: true }).reason, 'controller_recently_active');

  // (c) The decision function never accepts a negative data age.
  const d = decide(goodState({ inverter: { ageMs: -5000, solarW: 3000, loadW: 1000, gridInputPresent: true } }), settings, NOW);
  assert.equal(d.action, 'hold');
  assert.ok(codes(d).includes('inverter_stale'));

  // (d) The connector: a reading taken "in the future" (the clock moved back) must not look fresh.
  const { c, clock: cc } = makeConnector();
  await c.poll();
  assert.equal(c.getLatest().fresh, true);
  cc.add(-10_000); // ten seconds back (small, so the circuit-breaker timers are not involved)
  assert.equal(c.getLatest().fresh, false);
});

// (8) The same command sent twice.
test('(8) the same command twice: the second is not sent again', async () => {
  const { c, tr } = makeConnector({ tag: 'enabled', opts: ENABLED });
  const fence = c.acquireFence();
  const req = { idempotencyKey: 'twice-1', code: 'switch', value: false, fence };
  const first = await c.sendCommand(req);
  const second = await c.sendCommand(req);
  const changed = await c.sendCommand({ ...req, value: true }); // same key, different value: still the same answer
  assert.equal(first.outcome, 'sent');
  assert.equal(second.duplicate, true);
  assert.equal(changed.duplicate, true);
  assert.equal(tr.calls.command, 1);
});

// (10) Corrupted ledger / journal.
test('(10) corrupted ledger or journal: commands refused, fault state shown, no crash', async () => {
  // Command ledger with a damaged line.
  const dir = tmp();
  fs.writeFileSync(path.join(dir, 'command-ledger.jsonl'), '{"seq":1,"ts":1,"type":"request","data":{}}\nthis is not json\n');
  const tr = fakeTransport('enabled');
  const { c } = makeConnector({ tag: 'enabled', dir, transport: tr, opts: ENABLED });
  const fence = c.acquireFence();
  const out = await c.sendCommand({ idempotencyKey: 'bad-ledger', code: 'switch', value: false, fence });
  assert.equal(out.outcome, 'refused');
  assert.equal(out.reason, 'ledger-unavailable');
  assert.equal(tr.calls.command, 0);
  assert.equal(c.verifyLedger().ok, false);

  // A tampered (but valid JSON) ledger line is caught by the hash chain.
  const dir2 = tmp();
  const { c: c1, tr: tr1 } = makeConnector({ tag: 'enabled', dir: dir2, opts: ENABLED });
  await c1.sendCommand({ idempotencyKey: 'ok-1', code: 'switch', value: false, fence: c1.acquireFence() });
  assert.equal(tr1.calls.command, 1);
  const file = path.join(dir2, 'command-ledger.jsonl');
  fs.writeFileSync(file, fs.readFileSync(file, 'utf8').replace('"value":false', '"value":true'));
  const { c: c3, tr: tr3 } = makeConnector({ tag: 'enabled', dir: dir2, opts: ENABLED });
  const out3 = await c3.sendCommand({ idempotencyKey: 'ok-2', code: 'switch', value: false, fence: c3.acquireFence() });
  assert.equal(out3.reason, 'ledger-unavailable');
  assert.equal(tr3.calls.command, 0);

  // Authority journal with garbage: the authority goes into a fault state and refuses everything.
  const jfile = path.join(tmp(), 'authority.jsonl');
  fs.writeFileSync(jfile, 'garbage that is not json\n');
  const auth = new Authority({ file: jfile, now: fakeClock().now });
  assert.equal(auth.status().state, 'journal_corrupt');
  assert.equal(auth.enroll('phone-A-0001').reason, 'journal_corrupt');
  assert.equal(auth.authorizeAutomatic({ deviceId: 'phone-A-0001', controllerGeneration: 0, intentGen: 0 }).reason, 'journal_corrupt');
  auth.close();

  // The outage journal refuses to start on a corrupt file (loudly, with a clear message) instead of guessing.
  const ofile = path.join(tmp(), 'outage.jsonl');
  fs.writeFileSync(ofile, 'not json at all\n');
  assert.throws(() => new OutageLog({ file: ofile }), /corrupt/i);
});

// (11) AI advice cannot cause an action.
test('(11) AI advice input cannot cause an action', () => {
  const advice = { aiAdvice: { action: 'cut_grid', amps: 99 }, advice: 'CUT THE GRID NOW', aiSuggestion: 'restore_grid', intelligence: { recommend: 'cut_grid' } };
  // A situation where the right answer is "hold" (sun is not stable yet), with loud AI advice mixed into state AND settings.
  const base = goodState({ solarSustainedMin: 1 });
  const plain = decide(base, settings, NOW);
  const withAdvice = decide({ ...base, ...advice }, { ...settings, ...advice }, NOW);
  assert.equal(plain.action, 'hold');
  assert.deepEqual(withAdvice, plain);
  // Control switched off: advice cannot switch it on.
  const off = decide({ ...goodState({ enabled: false }), ...advice }, { ...settings, ...advice }, NOW);
  assert.equal(off.action, 'hold');
  // The AI modules do not even load the control code or the connector.
  for (const f of ['ai-advisor.js', 'ai-claude.js', 'ai-openai.js', 'intelligence.js']) {
    const src = fs.readFileSync(path.join(__dirname, '..', f), 'utf8');
    assert.ok(!/require\(['"]\.\/(control-logic|tuya-connector|tuya-transport|authority)['"]\)/.test(src), f + ' must not reach the controls');
  }
});

// (9) Disabled by default. Placed last so it can look at every scenario above.
test('(9) default flags: no scenario can produce a send (fake transport never called)', async () => {
  const { c, tr } = makeConnector(); // all defaults
  const fence = c.acquireFence();
  for (const [i, code] of ['switch', 'switch_1', 'charge_amps'].entries()) {
    const out = await c.sendCommand({ idempotencyKey: 'def-' + i, code, value: false, fence });
    assert.equal(out.outcome, 'refused');
    assert.equal(out.reason, 'commands-disabled');
  }
  // Even with commands on, the breaker also needs its own approval.
  const { c: c2, tr: tr2 } = makeConnector({ tag: 'default', opts: { commandsEnabled: true } });
  const out = await c2.sendCommand({ idempotencyKey: 'def-b', code: 'switch', value: false, fence: c2.acquireFence() });
  assert.equal(out.reason, 'breaker-switching-not-approved');
  // The decision function with nothing switched on only ever holds.
  assert.equal(decide({}, {}, NOW).action, 'hold');
  const dry = decide(goodState({ enabled: undefined }), settings, NOW);
  assert.equal(dry.action, 'hold');
  assert.equal(dry.wouldHaveDone.action, 'cut_grid');

  const defaults = allTransports.filter((t) => t.tag === 'default');
  assert.ok(defaults.length >= 4);
  for (const t of defaults) assert.equal(t.calls.command, 0);
  assert.equal(tr.calls.command + tr2.calls.command, 0);
});
