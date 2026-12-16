'use strict';
const test = require('node:test');
const assert = require('node:assert');
const fs = require('fs'), os = require('os'), path = require('path');
const { createBreakerRuntime } = require('../breaker-runtime');
const { createCommandSender } = require('../command-sender');

const SETTINGS = { reservePct: 45, runwayFloorPct: 20, minRunwayMin: 120, solarOnW: 400, solarOffW: 500, heavyExternalW: 1500, dwellMin: 10, maxChargeA: 40, baseChargeA: 10, maxTransitionsPerHour: 4 };
const data = (o = {}) => ({ PV_Watt: '1800', Output_Load_W: '700', Batt_Status: '90', AC_Volt: '230', AC_Watt: '650', ...o });
function rig(over = {}) {
  let t = 1_000_000_000_000, latest = { fetchedAt: t, data: data() };
  const clock = { now: () => t, tick: (ms) => { t += ms; } };
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'br-'));
  const known = { externalLoadW: 100, pumpEvidence: 'CLEAR', meterReconnectAllowed: true, chargeA: 10 };
  const sender = over.senderFactory ? over.senderFactory(clock) : (over.sender || null);
  const rt = createBreakerRuntime({ now: clock.now, getLatest: () => latest, getSettings: () => SETTINGS, stateFile: path.join(tmp, 's.json'), logFile: path.join(tmp, 'l.jsonl'),
    bankWh: 5000, flags: over.flags || {}, sender, extra: over.extra || (() => known) });
  const step = async (ms, d) => { t += ms; latest = { fetchedAt: t, data: d || latest.data }; return rt.tick(); };
  return { rt, sender, step, clock, setT: (x) => { t = x; }, tmp, getLatest: () => latest };
}

test('with nothing switched on it only reports what it would do', async () => {
  const r = rig();
  let out; for (let i = 0; i < 14; i++) out = await r.step(60_000);   // 14 minutes of steady sun (dwell is 10)
  assert.equal(out.action, 'hold');
  assert.match(out.reason, /disabled/);
  assert.equal(out.wouldHaveDone && out.wouldHaveDone.action, 'cut_grid');
  assert.equal(r.rt.status().mode, 'dry-run (no sender)');
});

test('unknown pump or load or battery size means hold, never cut', async () => {
  const r = rig({ flags: { enabled: true, breakerSwitchingApproved: true }, extra: () => ({}) });
  let out; for (let i = 0; i < 14; i++) out = await r.step(60_000);
  assert.equal(out.action, 'hold');
});

test('old readings mean hold', async () => {
  const r = rig({ flags: { enabled: true, breakerSwitchingApproved: true } });
  await r.step(60_000);
  r.setT(r.clock.now() + 10 * 60_000);          // no new reading for ten minutes
  const out = await r.rt.tick();
  assert.equal(out.action, 'hold'); assert.match(out.reason, /stale/);
});

test('a gap in readings restarts the sunshine counter', async () => {
  const r = rig({ flags: { enabled: true, breakerSwitchingApproved: true } });
  for (let i = 0; i < 12; i++) await r.step(60_000);
  await r.step(10 * 60_000);                     // ten minutes of nothing, then one reading
  const out = await r.step(60_000);
  assert.equal(out.action, 'hold');
});

function liveSender(rb, log, clock) {
  const connector = { fence: 1, appendLedger() {}, async sendCommand(c) { log.push(c); return { key: c.idempotencyKey, outcome: 'sent' }; } };
  return createCommandSender({ connector, fence: 1, clock, readBreaker: rb, sleep: async (ms) => clock.tick(ms), enabled: true, breakerSwitchingApproved: true, commandsEnabled: true, dryRun: false,
    readbackTimeoutMs: 3000, readbackPollMs: 10, maxAgeMs: 120_000 });
}

test('all gates open and every check good: it cuts once, confirms by the inverter, and remembers', async () => {
  const log = []; let closed = true;
  const rb = async () => ({ closed, ageMs: 0, source: 'vendor-grid-input' });
  const r = rig({ flags: { enabled: true, breakerSwitchingApproved: true }, senderFactory: (clock) => {
    const sd = liveSender(rb, log, clock);
    return sd;
  } });
  const origPush = log.push.bind(log); log.push = (c) => { origPush(c); closed = c.value; return log.length; };
  for (let i = 0; i < 14; i++) await r.step(60_000);
  assert.equal(log.length >= 1, true, 'a command was sent');
  assert.deepEqual([log[0].code, log[0].value, log[0].breakerSwitch], ['switch', false, true]);
  assert.equal(r.rt.status().cutByUs, true);
  assert.equal(log.filter((c) => c.value === false).length, 1, 'only one cut');
});

test('a failed read-back latches a fault and the loop stops sending', async () => {
  const log = [];
  const rb = async () => ({ closed: true, ageMs: 0, source: 'vendor-grid-input' });   // the grid never goes away
  const r = rig({ flags: { enabled: true, breakerSwitchingApproved: true }, senderFactory: (clock) => liveSender(rb, log, clock) });
  const sender = r.sender;
  for (let i = 0; i < 16; i++) await r.step(60_000);
  assert.ok(sender.fault, 'fault latched');
  const cuts = log.filter((c) => c.value === false).length;
  for (let i = 0; i < 5; i++) await r.step(60_000);
  assert.equal(log.filter((c) => c.value === false).length, cuts, 'no second cut');
});

test('gates closed in the sender: nothing is sent even if the loop asks', async () => {
  const log = [];
  const connector = { fence: 1, appendLedger() {}, async sendCommand(c) { log.push(c); return { outcome: 'sent' }; } };
  const sender = createCommandSender({ connector, fence: 1, readBreaker: async () => ({ closed: true, ageMs: 0, source: 'x' }) });
  const r = rig({ flags: { enabled: true, breakerSwitchingApproved: true }, sender });
  for (let i = 0; i < 14; i++) await r.step(60_000);
  assert.equal(log.length, 0);
  assert.match(r.rt.status().mode, /dry-run/);
});

test('the cut is written to disk BEFORE the OFF command is sent', async () => {
  const log = []; let sawOnDisk = null; let r;
  const rb = async () => ({ closed: log.length ? log[log.length - 1].value : true, ageMs: 0, source: 'vendor-grid-input' });
  r = rig({ flags: { enabled: true, breakerSwitchingApproved: true }, senderFactory: (clock) => {
    const connector = { fence: 1, appendLedger() {}, async sendCommand(c) {
      if (c.value === false) sawOnDisk = JSON.parse(fs.readFileSync(path.join(r.tmp, 's.json'), 'utf8')).cutByUs;
      log.push(c); return { key: c.idempotencyKey, outcome: 'sent' }; } };
    return createCommandSender({ connector, fence: 1, clock, readBreaker: rb, sleep: async (ms) => clock.tick(ms), enabled: true, breakerSwitchingApproved: true, commandsEnabled: true, dryRun: false,
      readbackTimeoutMs: 3000, readbackPollMs: 10, maxAgeMs: 120_000 });
  } });
  for (let i = 0; i < 14; i++) await r.step(60_000);
  assert.equal(sawOnDisk, true);
});

test('a fault is remembered across a restart, blocks sending, and the clear file lifts it', async () => {
  const log = [];
  const rb = async () => ({ closed: true, ageMs: 0, source: 'vendor-grid-input' });
  const r = rig({ flags: { enabled: true, breakerSwitchingApproved: true }, senderFactory: (clock) => liveSender(rb, log, clock) });
  for (let i = 0; i < 16; i++) await r.step(60_000);
  assert.ok(r.sender.fault);
  // a "restart": a new runtime and a new sender on the same state file
  const log2 = [];
  const clearFile = path.join(r.tmp, 'clear');
  let t = r.clock.now() + 3_600_000;
  const clock2 = { now: () => t, tick: (ms) => { t += ms; } };
  const rt2 = createBreakerRuntime({ now: clock2.now, getLatest: () => ({ fetchedAt: t, data: data() }), getSettings: () => SETTINGS, stateFile: path.join(r.tmp, 's.json'),
    logFile: path.join(r.tmp, 'l2.jsonl'), clearFaultFile: clearFile, bankWh: 5000, flags: { enabled: true, breakerSwitchingApproved: true }, sender: liveSender(async () => ({ closed: log2.length ? log2[log2.length - 1].value : true, ageMs: 0, source: 'vendor-grid-input' }), log2, clock2),
    extra: () => ({ externalLoadW: 100, pumpEvidence: 'CLEAR', meterReconnectAllowed: true, chargeA: 10 }) });
  assert.ok(rt2.status().fault, 'fault still known after restart');
  assert.equal(rt2.faulted(), true);
  for (let i = 0; i < 16; i++) { t += 60_000; await rt2.tick(); }
  assert.equal(log2.length, 0, 'nothing sent while the fault is remembered');
  fs.writeFileSync(clearFile, '');
  t += 60_000; await rt2.tick();
  assert.equal(rt2.faulted(), false, 'owner cleared it');
});

test('the supervised test is not blocked by Keep ON / Keep OFF', async () => {
  const seen = [];
  const sender = { fault: null, config: () => ({ enabled: true, breakerSwitchingApproved: true, commandsEnabled: true, dryRun: false }),
    async armTest(p, ctx) { seen.push(ctx.state.manualOverride); return { outcome: 'refused', reason: 'test only' }; }, async send() { return { outcome: 'refused' }; } };
  const r = rig({ sender, flags: { enabled: true, breakerSwitchingApproved: true }, extra: () => ({ manualOverride: true, externalLoadW: 100, pumpEvidence: 'CLEAR', meterReconnectAllowed: true }) });
  const rt = createBreakerRuntime({ now: r.clock.now, getLatest: r.getLatest, getSettings: () => SETTINGS, stateFile: path.join(r.tmp, 's2.json'), logFile: path.join(r.tmp, 'l3.jsonl'),
    armTestFile: path.join(r.tmp, 'arm'), bankWh: 5000, flags: { enabled: true, breakerSwitchingApproved: true }, sender, extra: () => ({ manualOverride: true }) });
  fs.writeFileSync(path.join(r.tmp, 'arm'), '');
  await rt.tick();
  assert.deepEqual(seen, [false]);
});

test('error codes stay readable while token-like strings are hidden', () => {
  const { safeError } = require('../tuya-connector');
  assert.match(safeError(new Error('commands_not_implemented_for_safety')), /commands_not_implemented_for_safety/);
  assert.doesNotMatch(safeError(new Error('bad token Abcdef0123456789Abcdef0123456789Zz')), /Abcdef0123/);
});

test('a short dip below the cover line does not restart the sunshine counter, a long one does', async () => {
  const { createBreakerRuntime } = require('../breaker-runtime');
  let t = Date.parse('2026-12-15T05:00:00Z'); let fetched = t;
  let pv = '1800', load = '1900';
  const rt = createBreakerRuntime({
    getLatest: () => ({ fetchedAt: fetched, data: { PV_Watt: pv, Output_Load_W: load, Batt_Status: '90', AC_Volt: '230', AC_Watt: '650' } }),
    getSettings: () => ({ reservePct: 45, runwayFloorPct: 20, minRunwayMin: 120, solarOnW: 400, solarOffW: 500, heavyExternalW: 1500, dwellMin: 10, maxChargeA: 40, baseChargeA: 10, maxTransitionsPerHour: 4 }),
    stateFile: require('path').join(require('fs').mkdtempSync(require('path').join(require('os').tmpdir(), 'rt-')), 'rt.json'),
    flags: {}, now: () => t, bankWh: 5520, extra: () => ({}),
  });
  const step = async (min, p, l) => { t += min * 60_000; fetched = t; pv = p; load = l; await rt.tick(); return rt.snapshot().state.solarSustainedMin; };
  await step(0, '1800', '1900');
  let m = await step(1, '1800', '1900');
  m = await step(1, '1000', '1900');              // one-minute dip
  m = await step(1, '1800', '1900');
  assert.ok(m >= 3, 'counter kept running after a short dip, got ' + m);
  await step(1, '1000', '1900'); await step(1, '1000', '1900'); await step(1, '1000', '1900'); await step(1, '1000', '1900');
  m = await step(1, '1800', '1900');              // dip longer than 2.5 minutes restarts it
  assert.ok(m < 1, 'counter restarted after a long dip, got ' + m);
});
test('events lists real actions only, newest first, never holds',()=>{
  const fs=require('fs'),os=require('os'),path=require('path');
  const f=path.join(fs.mkdtempSync(path.join(os.tmpdir(),'ev-')),'d.jsonl');
  fs.writeFileSync(f,[{at:1,action:'hold',reason:'a'},{at:2,action:'cut_grid',reason:'sun'},{at:3,action:'hold',reason:'b'},{at:4,action:'restore_grid',reason:'low'}].map(x=>JSON.stringify(x)).join('\n')+'\n');
  const rt=require('../breaker-runtime').createBreakerRuntime({getLatest:()=>null,getSettings:()=>({}),stateFile:path.join(path.dirname(f),'s.json'),logFile:f,flags:{},now:()=>10,bankWh:5000,extra:()=>({})});
  const e=rt.events(10);
  assert.deepEqual(e.map(x=>x.action),['restore_grid','cut_grid']);
});
