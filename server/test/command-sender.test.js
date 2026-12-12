'use strict';
// Fakes only: fake clock, fake transport, fake breaker reader, temp ledger folder. No network, no credentials.
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { decide } = require('../control-logic');
const { createConnector, verifyLedger } = require('../tuya-connector');
const { createCommandSender } = require('../command-sender');

const TOKEN = { t: 1_000_000, uid: 'fake-uid', expire_time: 7200, access_token: 'FAKE_ACCESS_TOKEN_0000', refresh_token: 'FAKE_REFRESH_TOKEN_0000' };
const NOW = 10_000_000;
const settings = { reservePct: 30, runwayFloorPct: 20, minRunwayMin: 60, solarOnW: 500, solarOffW: 1000, heavyExternalW: 1500, dwellMin: 10, maxChargeA: 20, baseChargeA: 10 };
function goodState(over = {}) {
  return {
    enabled: true, breakerSwitchingApproved: true, manualOverride: false,
    lease: { held: true, generation: 1, validUntilMs: NOW + 1e10 }, authorityGeneration: 1,
    inverter: { ageMs: 1000, solarW: 3000, loadW: 1000, gridInputPresent: true },
    breaker: { ageMs: 1000, closed: true, powerW: 900, source: 'local' },
    batteryLowPct: 80, reserveRequiredPct: 30, bankWh: 10_000, externalLoadW: 0, pumpEvidence: 'CLEAR',
    solarSustainedMin: 30, deficitSustainedMin: 0, lastSwitchAtMs: NOW - 3_600_000, lastChargeChangeAtMs: NOW - 3_600_000,
    transitionsLastHour: 0, chargeA: 10, openCause: 'CONTROLLER_CONFIRMED', meterReconnectAllowed: true, ...over,
  };
}
const openState = (over = {}) => goodState({ breaker: { ageMs: 1000, closed: false, powerW: 0, source: 'local' }, inverter: { ageMs: 1000, solarW: 100, loadW: 1000, gridInputPresent: false }, batteryLowPct: 10, ...over });

// A little house: the fake transport moves the breaker (unless told not to); the reader reports it independently.
function rig(o = {}) {
  let t = NOW;
  const clock = { now: () => t, add: (v) => { t += v; } };
  const house = { closed: true, stuck: false, readerDown: false, sends: [] };
  const transport = {
    async refreshToken() { return { ...TOKEN, t: 99_000_000 }; },
    async fetchStatus() { return { online: true, status: {} }; },
    async sendCommand(tok, cmd) {
      house.sends.push(cmd);
      if (o.transportThrows) throw new Error('network gone');
      if (!house.stuck && cmd.code === 'switch') house.closed = cmd.value;
      return { success: true };
    },
  };
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'cmd-sender-'));
  const connector = createConnector({ stateDir: dir, transport, clock, initialTokenInfo: TOKEN, random: () => 0.5, commandsEnabled: o.connectorOn !== false, breakerSwitchingApproved: o.connectorOn !== false });
  const fence = connector.acquireFence();
  const alerts = [];
  const sender = createCommandSender({
    connector, fence: o.fence === undefined ? fence : o.fence, clock, sleep: async (ms) => clock.add(ms),
    readBreaker: async () => { if (house.readerDown) throw new Error('reader down'); return { closed: house.closed, ageMs: 0, source: 'local' }; },
    alert: (a) => alerts.push(a),
    enabled: true, breakerSwitchingApproved: true, commandsEnabled: true, dryRun: false, ...(o.cfg || {}),
  });
  return { sender, house, clock, connector, dir, alerts, fence, ctx: (state, over) => ({ state: state || goodState(), settings, now: clock.now(), ...(over || {}) }) };
}
const dec = (state, id = 'd1') => ({ ...decide(state, settings, NOW), id });
const types = (dir) => verifyLedger(path.join(dir, 'command-ledger.jsonl')).entries.map((e) => e.type + ':' + (e.data.step || e.data.outcome || ''));

test('sanity: healthy state decides cut_grid; open+low battery decides restore_grid', () => {
  assert.equal(decide(goodState(), settings, NOW).action, 'cut_grid');
  assert.equal(decide(openState(), settings, NOW).action, 'restore_grid');
});

test('default config (no flags at all): never sends, even with a valid decision', async () => {
  const r = rig({ cfg: {} });
  const s = createCommandSender({ connector: r.connector, fence: r.fence, clock: r.clock, readBreaker: async () => ({}) });
  const out = await s.send(dec(goodState()), r.ctx());
  assert.equal(out.outcome, 'dry-run');
  assert.equal(out.gatesOpen, false);
  assert.equal(r.house.sends.length, 0);
});

for (const gate of ['enabled', 'breakerSwitchingApproved', 'commandsEnabled']) {
  test('gate ' + gate + ' not true: nothing sent (also not for truthy non-true values)', async () => {
    for (const v of [false, 'true', 1, undefined]) {
      const r = rig({ cfg: { [gate]: v } });
      const out = await r.sender.send(dec(goodState()), r.ctx());
      assert.equal(out.outcome, 'refused');
      assert.equal(out.reason, 'gates-closed');
      assert.deepEqual(out.blockedBy, [gate]);
      assert.equal(r.house.sends.length, 0);
      const t = await r.sender.armTest({ owner_ok: true, batteryHigh: true, gridPresent: true, loadLowW: 100 }, r.ctx());
      assert.equal(t.outcome, 'refused');
      assert.equal(r.house.sends.length, 0);
    }
  });
}

test('dry run (default ON) returns exactly what would be sent and sends nothing', async () => {
  const r = rig({ cfg: { dryRun: undefined } });
  const d = dec(goodState());
  const out = await r.sender.send(d, r.ctx());
  assert.equal(out.outcome, 'dry-run');
  assert.deepEqual(out.wouldSend, { idempotencyKey: out.wouldSend.idempotencyKey, code: 'switch', value: false, fence: r.fence, breakerSwitch: true });
  assert.equal(r.house.sends.length, 0);
  assert.equal(r.house.closed, true);
});

test('happy path cut: sends once, reads back open, ledger has the steps and stays valid', async () => {
  const r = rig();
  const out = await r.sender.send(dec(goodState()), r.ctx());
  assert.equal(out.outcome, 'confirmed');
  assert.deepEqual(r.house.sends, [{ code: 'switch', value: false }]);
  assert.equal(r.house.closed, false);
  assert.equal(r.sender.fault, null);
  assert.equal(verifyLedger(path.join(r.dir, 'command-ledger.jsonl')).ok, true);
  assert.deepEqual(types(r.dir), ['step:send', 'request:', 'result:sent', 'step:sent', 'step:readback']);
});

test('restore_grid works and is not held back by the cool-down', async () => {
  const r = rig();
  r.house.closed = false;
  await r.sender.send(dec(goodState(), 'c1'), r.ctx()); // pretend a cut just happened (breaker already open in the house, resend is harmless)
  r.house.sends.length = 0;
  const st = openState();
  const out = await r.sender.send(dec(st, 'r1'), r.ctx(st));
  assert.equal(out.outcome, 'confirmed');
  assert.deepEqual(r.house.sends, [{ code: 'switch', value: true }]);
});

test('stale state, stale inner telemetry, and decision no longer current: refused', async () => {
  const r = rig();
  const d = dec(goodState());
  assert.equal((await r.sender.send(d, { ...r.ctx(), now: NOW - 60_000 })).reason, 'state-stale');
  const stale = goodState({ inverter: { ageMs: 999_999, solarW: 3000, loadW: 1000, gridInputPresent: true } });
  assert.equal((await r.sender.send(d, r.ctx(stale))).reason, 'decision-no-longer-current');
  const changed = goodState({ batteryLowPct: 10 });
  assert.equal((await r.sender.send(d, r.ctx(changed))).reason, 'decision-no-longer-current');
  assert.equal(r.house.sends.length, 0);
});

test('state goes stale between the first check and the send (fresh re-check): refused', async () => {
  const r = rig();
  const d = dec(goodState());
  const out = await r.sender.send(d, r.ctx(undefined, { getFreshState: async () => r.ctx(goodState({ breaker: { ageMs: 500_000, closed: true, powerW: 900, source: 'local' } })) }));
  assert.equal(out.reason, 'recheck-decision-no-longer-current');
  assert.equal(r.house.sends.length, 0);
});

test('fencing lost (another controller took a higher token): refused, nothing sent', async () => {
  const r = rig();
  r.connector.acquireFence();
  assert.equal((await r.sender.send(dec(goodState()), r.ctx())).reason, 'fencing-lost');
  const r2 = rig({ fence: null });
  assert.equal((await r2.sender.send(dec(goodState()), r2.ctx())).reason, 'fencing-lost');
  assert.equal(r.house.sends.length + r2.house.sends.length, 0);
});

test('lease lost / generation mismatch / manual override / no id / AI input: refused', async () => {
  const r = rig();
  const noLease = goodState({ lease: { held: false, generation: 1, validUntilMs: NOW + 1000 } });
  assert.equal((await r.sender.send(dec(goodState()), r.ctx(noLease))).reason, 'decision-no-longer-current');
  assert.equal((await r.sender.send(dec(goodState()), r.ctx(goodState({ manualOverride: true })))).reason, 'manual-override');
  assert.equal((await r.sender.send({ action: 'cut_grid' }, r.ctx())).reason, 'no-decision-id');
  assert.equal((await r.sender.send({ ...dec(goodState()), source: 'ai' }, r.ctx())).reason, 'ai-input-rejected');
  assert.equal((await r.sender.send({ id: 'x', action: 'cut_grid', advice: 'cut now please' }, r.ctx())).reason, 'ai-input-rejected');
  assert.equal((await r.sender.send({ id: 'x', action: 'hold' }, r.ctx())).reason, 'not-an-action');
  assert.equal(r.house.sends.length, 0);
});

test('dwell not elapsed: control-logic holds, so the sender refuses', async () => {
  const r = rig();
  const st = goodState({ lastSwitchAtMs: NOW - 60_000 });
  assert.equal(decide(st, settings, NOW).action, 'hold');
  assert.equal((await r.sender.send(dec(goodState()), r.ctx(st))).reason, 'decision-no-longer-current');
  assert.equal(r.house.sends.length, 0);
});

test('read-back mismatch after a cut: FAULT, alert, one restore attempt, then nothing more', async () => {
  const r = rig();
  r.house.stuck = true; r.house.closed = true;               // command accepted but breaker does not move... then we look
  r.house.stuck = false;
  const origSend = r.house.sends;
  // breaker moves to a wrong place: simulate by a transport that ignores the cut but reader says closed
  r.house.stuck = true;
  const out = await r.sender.send(dec(goodState()), r.ctx());
  assert.equal(out.outcome, 'fault');
  assert.equal(r.sender.fault.code, 'readback_mismatch');
  assert.ok(r.alerts.some((a) => a.code === 'readback_mismatch' && a.level === 'critical'));
  assert.deepEqual(origSend.map((c) => c.value), [false, true]);   // the cut, then the single restore attempt
  const again = await r.sender.send(dec(goodState(), 'd2'), r.ctx());
  assert.equal(again.reason, 'fault-latched');
  assert.equal(origSend.length, 2);
});

test('read-back timeout (reader down): FAULT + restore attempt, no endless waiting', async () => {
  const r = rig();
  r.house.readerDown = true;
  const t0 = r.clock.now();
  const out = await r.sender.send(dec(goodState()), r.ctx());
  assert.equal(out.outcome, 'fault');
  assert.equal(r.sender.fault.code, 'readback_timeout');
  assert.deepEqual(r.house.sends.map((c) => c.value), [false, true]);
  assert.ok(r.clock.now() - t0 < 60_000);
  assert.ok(r.alerts.some((a) => a.code === 'restore_failed')); // reader is down, so the restore could not be confirmed
});

test('read-back of a restore that does not match: FAULT and no further sends (no restore-of-restore)', async () => {
  const r = rig();
  r.house.closed = false; r.house.stuck = true;
  const st = openState();
  const out = await r.sender.send(dec(st), r.ctx(st));
  assert.equal(out.outcome, 'fault');
  assert.equal(r.house.sends.length, 1);
});

test('a stale-timestamp reading (older than the send) is not accepted as proof', async () => {
  const r = rig();
  const s = createCommandSender({ connector: r.connector, fence: r.fence, clock: r.clock, sleep: async (ms) => r.clock.add(ms),
    readBreaker: async () => ({ closed: false, ageMs: 600_000, source: 'local' }), enabled: true, breakerSwitchingApproved: true, commandsEnabled: true, dryRun: false });
  assert.equal((await s.send(dec(goodState()), r.ctx())).outcome, 'fault');
  assert.equal(s.fault.code, 'readback_timeout');
});

test('a cloud-source reading is not an independent read-back', async () => {
  const r = rig();
  const s = createCommandSender({ connector: r.connector, fence: r.fence, clock: r.clock, sleep: async (ms) => r.clock.add(ms),
    readBreaker: async () => ({ closed: false, ageMs: 0, source: 'cloud' }), enabled: true, breakerSwitchingApproved: true, commandsEnabled: true, dryRun: false });
  assert.equal((await s.send(dec(goodState()), r.ctx())).outcome, 'fault');
});

test('transport error = outcome unknown: fault, restore attempt, same decision never resent', async () => {
  const r = rig({ transportThrows: true });
  const d = dec(goodState());
  const out = await r.sender.send(d, r.ctx());
  assert.equal(out.outcome, 'fault');
  assert.equal(r.sender.fault.code, 'send_outcome_unknown');
  const n = r.house.sends.length;
  r.sender.clearFault({ owner_ok: true });
  const again = await r.sender.send(d, r.ctx());
  assert.equal(again.reason, 'duplicate-or-outcome-unknown');
  assert.equal(r.house.sends.length, n);
});

test('same decision id + generation = same key: a repeat is never sent twice; new generation = new key', async () => {
  const r = rig();
  const d = dec(goodState());
  const first = await r.sender.send(d, r.ctx());
  assert.equal(first.outcome, 'confirmed');
  const dup = await r.sender.send(d, r.ctx(goodState({ lastSwitchAtMs: NOW - 9e9 }), { now: r.clock.now() }));
  assert.equal(dup.duplicate, true);
  assert.equal(r.house.sends.length, 1);
  const k1 = (await createCommandSender({ connector: r.connector, fence: r.fence, clock: r.clock, readBreaker: async () => ({}) }).send(d, r.ctx())).wouldSend.idempotencyKey;
  const g2 = goodState({ authorityGeneration: 2, lease: { held: true, generation: 2, validUntilMs: NOW + 1e10 } });
  const k2 = (await createCommandSender({ connector: r.connector, fence: r.fence, clock: r.clock, readBreaker: async () => ({}) }).send(d, r.ctx(g2))).wouldSend.idempotencyKey;
  assert.notEqual(k1, k2);
});

test('an unknown-outcome request left in the ledger (restart) is never resent by the connector', async () => {
  const r = rig();
  const d = dec(goodState());
  const key = (await createCommandSender({ connector: r.connector, fence: r.fence, clock: r.clock, readBreaker: async () => ({}) }).send(d, r.ctx())).wouldSend.idempotencyKey;
  r.connector.appendLedger('request', { key, code: 'switch', value: false }); // request with no result
  const out = await r.sender.send(d, r.ctx());
  assert.equal(out.outcome, 'refused');
  assert.equal(out.reason, 'outcome-unknown');
  assert.equal(r.house.sends.length, 0);
  assert.ok(r.alerts.some((a) => a.code === 'send_refused'));
});

test('rate limit: default 4 transitions per hour, then cuts are refused; cool-down between cuts', async () => {
  const r = rig({ cfg: { cooldownMs: 60_000 } });
  const cut = async (id) => r.sender.send(dec(goodState(), id), r.ctx(goodState(), { now: r.clock.now() }));
  r.house.closed = true;
  // cool-down: second cut right after the first is refused
  assert.equal((await cut('a')).outcome, 'confirmed');
  r.house.closed = true;
  assert.equal((await cut('b')).reason, 'cool-down');
  // 4 transitions in an hour
  const r2 = rig({ cfg: { cooldownMs: 1000 } });
  const outs = [];
  for (let i = 0; i < 6; i++) { r2.house.closed = true; r2.clock.add(2000); outs.push((await r2.sender.send(dec(goodState(), 'x' + i), r2.ctx(goodState(), { now: r2.clock.now() }))).outcome === 'confirmed'); }
  assert.deepEqual(outs, [true, true, true, true, false, false]);
  assert.equal(r2.house.sends.length, 4);
  r2.clock.add(3_600_000); r2.house.closed = true;
  assert.equal((await r2.sender.send(dec(goodState(), 'later'), r2.ctx(goodState(), { now: r2.clock.now() }))).outcome, 'confirmed');
});

test('set_charge_amps: refused until the DP code is configured; then sent, capped by settings', async () => {
  const st = goodState({ batteryLowPct: 25, chargeA: 10 });
  const d = dec(st);
  assert.equal(d.action, 'set_charge_amps');
  const r = rig();
  assert.equal((await r.sender.send(d, r.ctx(st))).reason, 'charge-code-not-configured');
  const r2 = rig({ cfg: { chargeAmpsCode: 'charge_current_set' } });
  const out = await r2.sender.send(d, r2.ctx(st));
  assert.equal(out.outcome, 'sent');
  assert.deepEqual(r2.house.sends, [{ code: 'charge_current_set', value: 20 }]);
  assert.equal((await r2.sender.send({ ...d, id: 'zz', amps: 99 }, r2.ctx(st))).reason, 'decision-no-longer-current');
});

test('connector gates still apply underneath (connector off = refused, faults, nothing sent)', async () => {
  const r = rig({ connectorOn: false });
  const out = await r.sender.send(dec(goodState()), r.ctx());
  assert.notEqual(out.outcome, 'confirmed');
  assert.equal(r.house.sends.length, 0);
});

// ---------- armTest ----------
const GOOD_ARM = { owner_ok: true, batteryHigh: true, gridPresent: true, loadLowW: 150 };
const armState = () => goodState({ inverter: { ageMs: 1000, solarW: 300, loadW: 150, gridInputPresent: true } });

test('armTest happy path: exactly one off then on, both read back, ledger logged; second use refused', async () => {
  const r = rig();
  const out = await r.sender.armTest({ ...GOOD_ARM, testId: 't1' }, r.ctx(armState()));
  assert.equal(out.outcome, 'armtest-ok');
  assert.deepEqual(r.house.sends, [{ code: 'switch', value: false }, { code: 'switch', value: true }]);
  assert.equal(r.house.closed, true);
  assert.equal(verifyLedger(path.join(r.dir, 'command-ledger.jsonl')).ok, true);
  const t = types(r.dir);
  assert.ok(t.includes('step:armtest_start') && t.includes('step:armtest_end'));
  r.clock.add(3_600_000);
  assert.equal((await r.sender.armTest({ ...GOOD_ARM, testId: 't2' }, r.ctx(armState(), { now: r.clock.now() }))).reason, 'armtest-already-used');
  assert.equal(r.house.sends.length, 2);
});

test('armTest needs every explicit condition', async () => {
  for (const bad of [{ owner_ok: 'yes' }, { owner_ok: false }, { batteryHigh: false }, { gridPresent: undefined }, { loadLowW: '100' }, { loadLowW: NaN }, { loadLowW: 5000 }]) {
    const r = rig();
    const out = await r.sender.armTest({ ...GOOD_ARM, ...bad }, r.ctx(armState()));
    assert.equal(out.outcome, 'refused');
    assert.equal(r.house.sends.length, 0);
  }
  const r = rig();
  assert.equal((await r.sender.armTest(undefined, r.ctx(armState()))).outcome, 'refused');
  assert.equal((await r.sender.armTest(GOOD_ARM, r.ctx(goodState({ breaker: { ageMs: 1000, closed: false, powerW: 0, source: 'local' } })))).outcome, 'refused');
  assert.equal((await r.sender.armTest(GOOD_ARM, r.ctx(goodState({ inverter: { ageMs: 1000, solarW: 300, loadW: 3000, gridInputPresent: true } })))).reason, 'armtest-load-too-high');
  assert.equal(r.house.sends.length, 0);
});

test('armTest dry run shows the plan and does not use up the one shot', async () => {
  const r = rig({ cfg: { dryRun: true } });
  const out = await r.sender.armTest(GOOD_ARM, r.ctx(armState()));
  assert.equal(out.outcome, 'dry-run');
  assert.equal(out.wouldSend.length, 2);
  assert.equal(r.house.sends.length, 0);
});

test('armTest: OFF does not read back -> fault and restore attempt', async () => {
  const r = rig();
  r.house.stuck = true;
  const out = await r.sender.armTest(GOOD_ARM, r.ctx(armState()));
  assert.equal(out.outcome, 'armtest-failed');
  assert.equal(out.step, 'off');
  assert.equal(r.sender.fault.code, 'readback_mismatch');
  assert.deepEqual(r.house.sends.map((c) => c.value), [false, true]);
});

test('armTest: ON step read-back fails -> fault, automatic restore attempted, nothing else', async () => {
  const r = rig();
  const realSend = r.connector.sendCommand;
  let n = 0;
  const flaky = { ...r.connector, get fence() { return r.connector.fence; }, sendCommand: async (q) => { n++; if (n === 2) { r.house.sends.push({ code: q.code, value: q.value }); return { outcome: 'sent', key: q.idempotencyKey }; } return realSend(q); } };
  // the 2nd command (ON) is "accepted" but the breaker stays open; the restore (3rd) works
  const s = createCommandSender({ connector: flaky, fence: r.fence, clock: r.clock, sleep: async (ms) => r.clock.add(ms),
    readBreaker: async () => ({ closed: r.house.closed, ageMs: 0, source: 'local' }), enabled: true, breakerSwitchingApproved: true, commandsEnabled: true, dryRun: false });
  const out = await s.armTest(GOOD_ARM, r.ctx(armState()));
  assert.equal(out.outcome, 'armtest-failed');
  assert.equal(out.step, 'on');
  assert.equal(s.fault.code, 'armtest_on_failed');
  assert.deepEqual(r.house.sends.map((c) => c.value), [false, true, true]);
  assert.equal(r.house.closed, true);
  assert.ok(s.alerts.some((a) => a.code === 'restore_ok'));
});

test('armTest: ON command errors -> fault and restore attempted', async () => {
  const r = rig();
  const realSend = r.connector.sendCommand;
  let n = 0;
  const flaky = { ...r.connector, get fence() { return r.connector.fence; }, sendCommand: async (q) => { n++; if (n === 2) throw new Error('boom'); return realSend(q); } };
  const s = createCommandSender({ connector: flaky, fence: r.fence, clock: r.clock, sleep: async (ms) => r.clock.add(ms),
    readBreaker: async () => ({ closed: r.house.closed, ageMs: 0, source: 'local' }), enabled: true, breakerSwitchingApproved: true, commandsEnabled: true, dryRun: false });
  const out = await s.armTest(GOOD_ARM, r.ctx(armState()));
  assert.equal(out.step, 'on');
  assert.equal(r.house.closed, true);
  assert.ok(s.alerts.some((a) => a.code === 'restore_ok'));
});

test('the transport is only reachable through the connector: sender source never calls it directly', () => {
  const src = fs.readFileSync(path.join(__dirname, '..', 'command-sender.js'), 'utf8');
  assert.equal(/transport/i.test(src.replace(/^\/\/.*$/gm, '').replace(/\/\/.*$/gm, '')), false);
});
