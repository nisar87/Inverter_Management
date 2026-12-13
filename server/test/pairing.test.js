'use strict';
// A new phone is paired with a single-use code and then works against the real server with no inverter, Tuya or OpenAI key.
const test = require('node:test');
const assert = require('node:assert');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { create } = require('../server');
const { Authority } = require('../authority');
const { SharedLog } = require('../shared');
const { Pairing } = require('../pairing');
const { hashPasscode } = require('../auth');

const T = Date.UTC(2026, 11, 9, 6);
let n = 0; const op = () => `op-${String(++n).padStart(8, '0')}`;

async function boot(t, { dir = fs.mkdtempSync(path.join(os.tmpdir(), 'pair-')), clock = { t: T }, apiKey = null } = {}) {
  const authority = new Authority({ file: path.join(dir, 'authority.jsonl'), now: () => clock.t });
  const shared = new SharedLog({ file: path.join(dir, 'shared.jsonl'), now: () => clock.t, generation: () => authority.generation, intentGen: () => authority.intent.gen,
    isController: (id, gen) => id === authority.controllerId && gen === authority.generation && authority.status().controllerHealthy });
  const pairing = new Pairing({ authority, now: () => clock.t });
  let vendorCalls = 0;
  const { server, tickVendor } = create({ apiKey, now: () => clock.t, passcodeHash: hashPasscode('abcdef'), authority, shared, pairing, publicUrl: 'https://solar.example.net',
    fetchImpl: async () => { vendorCalls++; return { ok: false, status: 500, json: async () => ({}) }; } });
  await new Promise((ok) => server.listen(0, '127.0.0.1', ok));
  const base = `http://127.0.0.1:${server.address().port}`;
  const call = async (method, p, body, headers = {}) => { const r = await fetch(base + p, { method, headers: { 'Content-Type': 'application/json', ...headers }, body: body === undefined ? undefined : JSON.stringify(body) }); return { code: r.status, body: await r.json() }; };
  const owner = (await call('POST', '/api/login', { passcode: 'abcdef' })).body.token;
  const o = (m, p, b) => call(m, p, b, { Authorization: `Bearer ${owner}` });
  const phone = (tok) => ({ get: (p) => call('GET', p, undefined, { 'X-Device-Token': tok }), post: (p, b) => call('POST', p, b, { 'X-Device-Token': tok }) });
  let stopped=false;
  const stop = async () => {
    if(stopped)return;stopped=true;
    server.closeAllConnections();
    await new Promise(ok=>server.close(ok));
    authority.close();shared.close();
  };
  t.after(stop);
  return { dir, clock, authority, shared, pairing, call, o, phone, stop, vendorCalls: () => vendorCalls, tickVendor };
}
const redeem = (s, code, deviceId, name = 'phone') => s.call('POST', '/api/pair/redeem', { code, deviceId, name });

test('owner issues a code; it redeems once; the phone gets its own credential and the QR link carries no secret key', async (t) => {
  const s = await boot(t);
  const made = (await s.o('POST', '/api/authority/pair', { name: 'Master' })).body;
  assert.ok(made.ok && made.link.startsWith('solarmaster://pair?s=https%3A%2F%2Fsolar.example.net&c='));
  assert.ok(!/key|token|secret/i.test(made.link));
  const first = await redeem(s, made.code, 'phone-AAAA-0001', 'Master');
  assert.strictEqual(first.code, 200); assert.strictEqual(first.body.role, 'controller'); assert.ok(first.body.token);
  const again = await redeem(s, made.code, 'phone-BBBB-0002');
  assert.strictEqual(again.code, 403, 'a used code is dead');
  assert.ok(!JSON.stringify((await s.o('GET', '/api/authority/devices')).body).includes(first.body.token));
  await s.stop();
});

test('codes expire, need the owner or the healthy master to create them, and failed guesses are rate limited', async (t) => {
  const s = await boot(t);
  const c = (await s.o('POST', '/api/authority/pair', {})).body;
  s.clock.t += 5 * 60_000 + 1;
  assert.strictEqual((await redeem(s, c.code, 'phone-AAAA-0001')).code, 403);
  assert.strictEqual((await s.call('POST', '/api/authority/pair', {})).code, 401, 'no owner session');
  const first = (await redeem(s, (await s.o('POST', '/api/authority/pair', {})).body.code, 'phone-AAAA-0001')).body;
  const master = s.phone(first.token);
  assert.strictEqual((await master.post('/api/device/pair/create', {})).code, 409, 'the master has not sent a heartbeat yet');
  await master.post('/api/device/heartbeat', { generation: s.authority.generation });
  const viaMaster = await master.post('/api/device/pair/create', {});
  assert.strictEqual(viaMaster.code, 200); assert.ok(viaMaster.body.link);
  const second = (await redeem(s, viaMaster.body.code, 'phone-BBBB-0002', 'Second')).body;
  assert.strictEqual(second.role, 'viewer');
  assert.strictEqual((await s.phone(second.token).post('/api/device/pair/create', {})).code, 409, 'a secondary phone cannot invite others');
  for (let i = 0; i < 10; i++) await redeem(s, 'x'.repeat(30), 'phone-CCCC-0003');
  assert.strictEqual((await redeem(s, 'y'.repeat(30), 'phone-CCCC-0003')).code, 429);
  await s.stop();
});

test('a newly paired secondary phone receives live data, history and preferences without any vendor key, and the host does not poll the vendor while the master collects', async (t) => {
  const s = await boot(t);
  const m = (await redeem(s, (await s.o('POST', '/api/authority/pair', {})).body.code, 'phone-AAAA-0001', 'Master')).body;
  const master = s.phone(m.token); const gen = s.authority.generation;
  await master.post('/api/device/heartbeat', { generation: gen });
  const published=await master.post('/api/device/shared/telemetry', { generation: gen, snapshot: { atMs: T, pvW: 1850, loadW: 640, battV: 51.2, battA: 3.5, status: { pvWatt: 1850, oPvW:1850, battPct: 82, oSoc:82, acVolt: 0, acKnown:true } } });
  assert.strictEqual(published.code,200,'typed telemetry must be accepted before the viewer reads it');
  await master.post('/api/device/shared/event', { opId: op(), type: 'pref.set', payload: { key: 'warn_levels', value: 'protected' }, generation: gen });
  await master.post('/api/device/shared/event', { opId: op(), type: 'meter.row', payload: { meter: 0, kind: 'observation', atMs: T - 1000, value: 5000, generation: 1, source: 'phone-AAAA-0001' }, generation: gen });
  s.tickVendor(); assert.strictEqual(s.vendorCalls(), 0, 'no vendor request while a master phone is collecting, and none without a key');
  // A second phone pairs later and syncs everything it needs.
  const b = (await redeem(s, (await master.post('/api/device/pair/create', {})).body.code, 'phone-BBBB-0002', 'Second')).body;
  const second = s.phone(b.token);
  const state = (await second.get('/api/device/shared/state?since=0')).body;
  assert.strictEqual(state.telemetry.pvW, 1850);
  assert.ok(state.events.some((e) => e.type === 'pref.set' && e.payload.value === 'protected'));
  assert.ok(state.events.some((e) => e.type === 'meter.row' && e.payload.value === 5000));
  const live = (await second.get('/api/device/vendor/status')).body;
  assert.deepStrictEqual([live.source, live.status.oSoc], ['master', 82]);
  // It can request a manual operation, and can change a shared preference, but cannot execute.
  assert.strictEqual((await second.post('/api/device/shared/event', { opId: op(), type: 'request.submit', payload: { requestId: 'r1', kind: 'grid', target: 'grid', value: 'ON' }, generation: gen })).code, 200);
  assert.strictEqual((await second.post('/api/device/shared/event', { opId: op(), type: 'request.authorize', payload: { requestId: 'r1' }, generation: gen })).body.reason, 'not_controller');
  assert.strictEqual((await second.post('/api/device/shared/event', { opId: op(), type: 'pref.set', payload: { key: 'warn_levels', value: 'standard' }, generation: gen })).code, 200);
  assert.strictEqual((await master.post('/api/device/shared/event', { opId: op(), type: 'request.authorize', payload: { requestId: 'r1' }, generation: gen })).code, 200);
  await s.stop();
});

test('re-enrollment replaces a phone credential; a revoked or replaced credential stops working at once and the master cannot silently return', async (t) => {
  const s = await boot(t);
  const m = (await redeem(s, (await s.o('POST', '/api/authority/pair', {})).body.code, 'phone-AAAA-0001', 'Master')).body;
  const b = (await redeem(s, (await s.o('POST', '/api/authority/pair', {})).body.code, 'phone-BBBB-0002', 'Second')).body;
  const rec = (await s.o('POST', '/api/authority/pair', { replace: 'phone-BBBB-0002' })).body;
  const fresh = (await redeem(s, rec.code, 'ignored-by-server-0')).body;
  assert.strictEqual(fresh.deviceId, 'phone-BBBB-0002'); assert.ok(fresh.recovered); assert.notStrictEqual(fresh.token, b.token);
  assert.strictEqual((await s.phone(b.token).get('/api/device/status')).code, 401, 'the old credential is dead');
  assert.strictEqual((await s.phone(fresh.token).get('/api/device/status')).code, 200);
  await s.o('POST', '/api/authority/revoke', { deviceId: 'phone-BBBB-0002' });
  assert.strictEqual((await s.phone(fresh.token).get('/api/device/status')).code, 401);
  assert.strictEqual((await s.phone(m.token).get('/api/device/status')).code, 200);
  await s.stop();
});

test('collector mode: once a master exists the host never asks the vendor, even if the master goes quiet', async (t) => {
  const s = await boot(t, { apiKey: 'HOST-KEY' });
  await s.tickVendor(); assert.strictEqual(s.vendorCalls(), 1, 'no master has ever been enrolled: a standalone host may poll');
  const m = (await redeem(s, (await s.o('POST', '/api/authority/pair', {})).body.code, 'phone-AAAA-0001')).body;
  const master = s.phone(m.token); const gen = s.authority.generation;
  await master.post('/api/device/heartbeat', { generation: gen });
  s.clock.t += 61_000; await master.post('/api/device/heartbeat', { generation: gen });
  await master.post('/api/device/shared/telemetry', { generation: gen, snapshot: { atMs: s.clock.t, pvW: 100 } });
  await s.tickVendor(); assert.strictEqual(s.vendorCalls(), 1, 'master is collecting: the host stands aside');
  s.clock.t += 6 * 60_000; await master.post('/api/device/heartbeat', { generation: gen });
  await s.tickVendor(); assert.strictEqual(s.vendorCalls(), 1, 'the master went quiet: the host still does NOT poll (one collector per installation)');
  const v = (await master.get('/api/device/vendor/status')).body;
  assert.strictEqual(v.status, null, 'a stale master reading is not served as current'); assert.strictEqual(v.source, 'master'); assert.ok(v.receivedAgeMs > 300_000);
  await s.stop();
});

test('ARCH-12: only the healthy master phone can receive the vendor credentials; viewers, revoked and stale phones get nothing', async (t) => {
  const s = await boot(t, { apiKey: 'HOST-KEY' });
  const a = (await redeem(s, (await s.o('POST', '/api/authority/pair', {})).body.code, 'phone-AAAA-0001')).body;
  const b = (await redeem(s, (await s.o('POST', '/api/authority/pair', {})).body.code, 'phone-BBBB-0002')).body;
  const master = s.phone(a.token), second = s.phone(b.token);
  assert.strictEqual((await master.get('/api/device/vendor/credentials')).code, 403, 'no fresh heartbeat yet');
  await master.post('/api/device/heartbeat', { generation: s.authority.generation });
  const got = await master.get('/api/device/vendor/credentials');
  assert.strictEqual(got.code, 200); assert.strictEqual(got.body.inverterKey, 'HOST-KEY');
  assert.strictEqual(got.body.you,a.deviceId);
  assert.strictEqual(got.body.generation,s.authority.generation);
  assert.strictEqual((await second.get('/api/device/vendor/credentials')).code, 403);
  assert.strictEqual((await s.call('GET', '/api/device/vendor/credentials', undefined, {})).code, 401);
  s.clock.t += 120_000;
  assert.strictEqual((await master.get('/api/device/vendor/credentials')).code, 403, 'a master that stopped heartbeating is no longer trusted with the key');
  await s.stop();
});

test('HOST_COLLECTS=1: the server stays the one collector after a phone is linked, and serves its own reading', async (t) => {
  process.env.HOST_COLLECTS = '1'; t.after(() => { delete process.env.HOST_COLLECTS; });
  const s = await boot(t, { apiKey: 'HOST-KEY' });
  const m = (await redeem(s, (await s.o('POST', '/api/authority/pair', {})).body.code, 'phone-AAAA-0001')).body;
  await s.tickVendor(); assert.strictEqual(s.vendorCalls(), 1, 'host still polls with a linked phone');
  const v = (await s.phone(m.token).get('/api/device/vendor/status')).body;
  assert.strictEqual(v.source, 'host');
  await s.stop();
});
