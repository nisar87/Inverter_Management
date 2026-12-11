'use strict';
// Two phones against the real HTTP server, the real authority and the real shared journal. Nothing here is a fake transport.
const test = require('node:test');
const assert = require('node:assert');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { create } = require('../server');
const { Authority } = require('../authority');
const { SharedLog } = require('../shared');

const A = 'phone-A-0001', B = 'phone-B-0002';
const T = Date.UTC(2026, 11, 9, 6);
let n = 0; const op = () => `op-${String(++n).padStart(8, '0')}`;

async function boot(dir = fs.mkdtempSync(path.join(os.tmpdir(), 'shared-')), clock = { t: T }) {
  const authority = new Authority({ file: path.join(dir, 'authority.jsonl') });
  const shared = new SharedLog({ file: path.join(dir, 'shared.jsonl'), now: () => clock.t, generation: () => authority.generation, intentGen: () => authority.intent.gen,
    isController: (id, gen) => id === authority.controllerId && gen === authority.generation && authority.status().controllerHealthy });
  const tokens = fs.existsSync(path.join(dir, 'tokens.json')) ? JSON.parse(fs.readFileSync(path.join(dir, 'tokens.json'), 'utf8')) : null;
  const t = tokens || { a: authority.enroll(A, 'A').token, b: authority.enroll(B, 'B').token };
  if (!tokens) fs.writeFileSync(path.join(dir, 'tokens.json'), JSON.stringify(t));
  const { server } = create({ apiKey: 'k', passcodeHash: 'h', authority, shared, fetchImpl: async () => ({ ok: false, status: 500, json: async () => ({}) }) });
  await new Promise((ok) => server.listen(0, '127.0.0.1', ok));
  const base = `http://127.0.0.1:${server.address().port}`;
  const client = (tok) => ({
    get: async (p) => { const r = await fetch(base + p, { headers: { 'X-Device-Token': tok } }); return { code: r.status, body: await r.json() }; },
    post: async (p, b) => { const r = await fetch(base + p, { method: 'POST', headers: { 'X-Device-Token': tok, 'Content-Type': 'application/json' }, body: JSON.stringify(b) }); return { code: r.status, body: await r.json() }; },
  });
  const a = client(t.a), b = client(t.b);
  const beat = () => a.post('/api/device/heartbeat', { generation: authority.generation });
  await beat();
  const stop = async () => { await new Promise((ok) => server.close(ok)); authority.close(); shared.close(); };
  return { dir, clock, authority, shared, a, b, beat, stop, base };
}
const ev = (c, type, payload, extra = {}) => c.post('/api/device/shared/event', { opId: op(), type, payload, generation: extra.generation, expectedRev: extra.expectedRev });

test('the same meter observation uploaded by two phones is counted once; a different value for it is a conflict', async () => {
  const s = await boot();
  const obs = { meterId: 'iesco-1', atMs: T, hundredths: 12345 };
  const r1 = await ev(s.a, 'meter.observation', obs), r2 = await ev(s.b, 'meter.observation', obs);
  assert.strictEqual(r1.code, 200); assert.strictEqual(r2.code, 200); assert.strictEqual(r2.body.duplicate, true);
  const r3 = await ev(s.b, 'meter.observation', { ...obs, hundredths: 12399 });
  assert.strictEqual(r3.code, 409); assert.strictEqual(r3.body.reason, 'fact_conflict');
  const st = await s.b.get('/api/device/shared/state?since=0');
  assert.strictEqual(st.body.events.filter((e) => e.type === 'meter.observation').length, 1);
  await s.stop();
});

test('a retried operation id returns the original result and never writes twice; reusing it with other content is refused', async () => {
  const s = await boot();
  const body = { opId: 'op-fixed-0001', type: 'meter.select', payload: { meterId: 'm1' }, expectedRev: 0 };
  const r1 = await s.a.post('/api/device/shared/event', body), r2 = await s.a.post('/api/device/shared/event', body);
  assert.strictEqual(r1.code, 200); assert.strictEqual(r2.body.duplicate, true); assert.strictEqual(r2.body.rev, r1.body.rev);
  const r3 = await s.a.post('/api/device/shared/event', { ...body, payload: { meterId: 'm2' } });
  assert.strictEqual(r3.body.reason, 'op_conflict');
  assert.strictEqual((await s.a.get('/api/device/shared/state?since=0')).body.events.length, 1);
  await s.stop();
});

test('expected revisions: the second of two concurrent meter selections is told it is out of date', async () => {
  const s = await boot();
  const first = await ev(s.a, 'meter.select', { meterId: 'm1' }, { expectedRev: 0 });
  const second = await ev(s.b, 'meter.select', { meterId: 'm2' }, { expectedRev: 0 });
  assert.strictEqual(first.code, 200); assert.strictEqual(second.code, 409); assert.strictEqual(second.body.reason, 'conflict'); assert.strictEqual(second.body.currentRev, first.body.rev);
  assert.strictEqual((await ev(s.b, 'meter.select', { meterId: 'm2' }, { expectedRev: first.body.rev })).code, 200);
  assert.strictEqual((await ev(s.b, 'meter.correction', { meterId: 'm1', atMs: T, hundredths: 5 })).body.reason, 'expected_rev_required');
  await s.stop();
});

test('ordered synchronization pages through every record exactly once, in order', async () => {
  const s = await boot();
  for (let i = 0; i < 230; i++) assert.strictEqual((await ev(s.a, 'meter.observation', { meterId: 'm1', atMs: T + i * 60_000, hundredths: 100 + i })).code, 200);
  let since = 0, seen = [], pages = 0, more = true;
  while (more) { const r = (await s.b.get(`/api/device/shared/state?since=${since}`)).body; seen = seen.concat(r.events.map((e) => e.rev)); since = r.upTo; more = r.more; pages++; }
  assert.strictEqual(pages, 2); assert.deepStrictEqual(seen, Array.from({ length: 230 }, (_, i) => i + 1));
  await s.stop();
});

test('only the controller writes commands, only one command is open, and a lost result becomes UNCONFIRMED and blocks that setting until reviewed', async () => {
  const s = await boot();
  const gen = s.authority.generation;
  const viewer = await ev(s.b, 'command.begin', { commandId: 'c1', key: 'ac_charging_current', from: '20', to: '30' }, { generation: gen });
  assert.strictEqual(viewer.body.reason, 'not_controller');
  const begin = await ev(s.a, 'command.begin', { commandId: 'c1', key: 'ac_charging_current', from: '20', to: '30' }, { generation: gen });
  assert.strictEqual(begin.code, 200);
  const second = await ev(s.a, 'command.begin', { commandId: 'c2', key: 'other', from: '1', to: '2' }, { generation: gen });
  assert.strictEqual(second.body.reason, 'command_in_progress');
  assert.strictEqual((await ev(s.b, 'command.finish', { commandId: 'c1', outcome: 'CONFIRMED' }, { generation: gen })).body.reason, 'not_controller');
  // The phone dies before reporting a result.
  s.clock.t += 6 * 60_000; await s.beat();
  const other = await ev(s.a, 'command.begin', { commandId: 'c3', key: 'other', from: '1', to: '2' }, { generation: gen });
  assert.strictEqual(other.code, 200, 'a different setting may proceed once the old one is recorded as uncertain');
  await ev(s.a, 'command.finish', { commandId: 'c3', outcome: 'CONFIRMED' }, { generation: gen });
  const blocked = await ev(s.a, 'command.begin', { commandId: 'c4', key: 'ac_charging_current', from: '20', to: '30' }, { generation: gen });
  assert.strictEqual(blocked.body.reason, 'unconfirmed_command_needs_review');
  const st = (await s.b.get('/api/device/shared/state?since=0')).body;
  assert.deepStrictEqual(st.openCommands.map((c) => [c.commandId, c.state]), [['c1', 'UNCONFIRMED']]);
  assert.strictEqual((await ev(s.a, 'command.review', { commandId: 'c1', observed: '30' }, { generation: gen })).code, 200);
  assert.strictEqual((await ev(s.a, 'command.begin', { commandId: 'c4', key: 'ac_charging_current', from: '30', to: '20' }, { generation: gen })).code, 200);
  await s.stop();
});

test('a controller that was replaced can no longer write commands or telemetry', async () => {
  const s = await boot();
  const oldGen = s.authority.generation;
  assert.strictEqual((await s.a.post('/api/device/shared/telemetry', { generation: oldGen, snapshot: { atMs: T, pvW: 1200, loadW: 500 } })).code, 200);
  const nonce = (await s.a.post('/api/device/transfer/begin', { to: B })).body.nonce;
  const accepted = await s.b.post('/api/device/transfer/accept', { nonce });
  assert.strictEqual(accepted.code, 200);
  const stale = await ev(s.a, 'command.begin', { commandId: 'c9', key: 'k', from: '1', to: '2' }, { generation: oldGen });
  assert.strictEqual(stale.body.reason, 'not_controller');
  assert.strictEqual((await s.a.post('/api/device/shared/telemetry', { generation: oldGen, snapshot: { atMs: T, pvW: 1 } })).body.reason, 'not_controller');
  await s.b.post('/api/device/heartbeat', { generation: s.authority.generation });
  assert.strictEqual((await s.b.post('/api/device/shared/telemetry', { generation: s.authority.generation, snapshot: { atMs: T, pvW: 900 } })).code, 200);
  assert.strictEqual((await s.a.get('/api/device/shared/state?since=0')).body.telemetry.by, B);
  await s.stop();
});

test('everything survives a restart, duplicates stay duplicates, and a torn tail is repaired before the next write', async () => {
  const s = await boot();
  await ev(s.a, 'meter.observation', { meterId: 'm1', atMs: T, hundredths: 777 });
  const dir = s.dir, file = path.join(dir, 'shared.jsonl');
  await s.stop();
  fs.appendFileSync(file, '{"t":"ev","rev":2,"type":"meter.obser');           // a write cut off by a crash
  const s2 = await boot(dir);
  const dup = await ev(s2.b, 'meter.observation', { meterId: 'm1', atMs: T, hundredths: 777 });
  assert.strictEqual(dup.body.duplicate, true);
  const next = await ev(s2.b, 'meter.observation', { meterId: 'm1', atMs: T + 60_000, hundredths: 790 });
  assert.strictEqual(next.body.rev, 2);
  await s2.stop();
  const s3 = await boot(dir);
  assert.strictEqual((await s3.a.get('/api/device/shared/state?since=0')).body.events.length, 2);
  await s3.stop();
});

test('a corrupt or out-of-order journal refuses everything', async () => {
  const s = await boot(); await ev(s.a, 'meter.observation', { meterId: 'm1', atMs: T, hundredths: 1 });
  const dir = s.dir, file = path.join(dir, 'shared.jsonl'); await s.stop();
  const line = fs.readFileSync(file, 'utf8');
  fs.writeFileSync(file, line + line.replace('"rev":1', '"rev":5').replace('op-', 'zz-'));
  const s2 = await boot(dir);
  const r = await s2.a.get('/api/device/shared/state?since=0');
  assert.strictEqual(r.code, 409); assert.strictEqual(r.body.reason, 'journal_corrupt');
  assert.strictEqual((await ev(s2.a, 'meter.observation', { meterId: 'm1', atMs: T + 1000, hundredths: 2 })).body.reason, 'journal_corrupt');
  await s2.stop();
});

test('invalid, oversized or unknown content is refused and the credential is required', async () => {
  const s = await boot();
  assert.strictEqual((await ev(s.a, 'meter.observation', { meterId: 'm1', atMs: 5, hundredths: 1 })).code, 400);
  assert.strictEqual((await ev(s.a, 'meter.observation', { meterId: 'm1', atMs: T, hundredths: -1 })).code, 400);
  assert.strictEqual((await ev(s.a, 'meter.observation', { meterId: 'm1', atMs: T, hundredths: 1, extra: 1 })).code, 400);
  assert.strictEqual((await ev(s.a, 'nope', {})).code, 400);
  assert.strictEqual((await fetch(s.base + '/api/device/shared/state?since=0')).status, 401);
  assert.strictEqual((await fetch(s.base + '/api/device/shared/event', { method: 'POST', headers: { 'X-Device-Token': 'f'.repeat(64) }, body: '{}' })).status, 401);
  await s.stop();
});

test('viewers read the vendor status the host collects, with no vendor key of their own', async () => {
  const s = await boot();
  const r = await s.b.get('/api/device/vendor/status');
  assert.strictEqual(r.code, 200); assert.ok('status' in r.body);
  await s.stop();
});
