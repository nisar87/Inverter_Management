'use strict';
const test = require('node:test');
const assert = require('node:assert');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { Authority, HEARTBEAT_FRESH_MS, TAKEOVER_STALE_MS, TRANSFER_TTL_MS } = require('../authority');

const A = 'phone-A-0001', B = 'phone-B-0002', C = 'phone-C-0003';
const setup = (file = null) => {
  const clock = { t: Date.UTC(2026, 11, 9, 6) };
  const a = new Authority({ file, now: () => clock.t });
  return { a, clock };
};
const op = (n) => `op-${String(n).padStart(6, '0')}`;
const tmp = () => path.join(fs.mkdtempSync(path.join(os.tmpdir(), 'auth-')), 'authority.jsonl');

test('the first phone becomes the controller and later phones are viewers', () => {
  const { a } = setup();
  assert.deepStrictEqual(a.enroll(A, 'Nisar'), { ok: true, role: 'controller' });
  assert.deepStrictEqual(a.enroll(B), { ok: true, role: 'viewer' });
  assert.deepStrictEqual(a.enroll(B), { ok: true, role: 'viewer' });
  assert.strictEqual(a.status().controllerId, A);
  assert.strictEqual(a.enroll('bad id!').ok, false);
});

test('controller health is unknown until it speaks and goes stale without anyone taking over', () => {
  const { a, clock } = setup();
  a.enroll(A); a.enroll(B);
  assert.strictEqual(a.status().controllerHealthy, false);
  assert.strictEqual(a.status().heartbeatAgeMs, null);
  assert.strictEqual(a.heartbeat(B, 1).ok, false);
  assert.strictEqual(a.heartbeat(A, a.generation).ok, true);
  assert.strictEqual(a.status().controllerHealthy, true);
  clock.t += HEARTBEAT_FRESH_MS + 1;
  assert.strictEqual(a.status().controllerHealthy, false);
  assert.strictEqual(a.status().controllerId, A);   // stale is reported, never silently replaced
});

test('transfer needs both phones, increments the generation and fences the old controller', () => {
  const { a } = setup();
  a.enroll(A); a.enroll(B);
  const oldGen = a.generation;
  assert.strictEqual(a.beginTransfer(B, A).ok, false);
  const { nonce } = a.beginTransfer(A, B);
  assert.strictEqual(a.status().state, 'transferring');
  assert.deepStrictEqual(a.authorizeAutomatic({ deviceId: A, controllerGeneration: oldGen, intentGen: 0 }), { allowed: false, reason: 'transfer_in_progress' });
  assert.strictEqual(a.acceptTransfer(B, 'wrong').ok, false);
  assert.strictEqual(a.acceptTransfer(C, nonce).ok, false);
  assert.strictEqual(a.acceptTransfer(B, nonce).ok, true);
  assert.strictEqual(a.status().controllerId, B);
  assert.strictEqual(a.generation, oldGen + 1);
  assert.strictEqual(a.authorizeAutomatic({ deviceId: A, controllerGeneration: oldGen, intentGen: 0 }).reason, 'not_controller');
  assert.strictEqual(a.authorizeAutomatic({ deviceId: B, controllerGeneration: oldGen, intentGen: 0 }).reason, 'not_controller');
  assert.strictEqual(a.authorizeAutomatic({ deviceId: B, controllerGeneration: a.generation, intentGen: 0 }).allowed, true);
  assert.strictEqual(a.status().controllerHealthy, false);   // the new controller must speak first
});

test('an unanswered transfer expires and can be cancelled without changing the controller', () => {
  const { a, clock } = setup();
  a.enroll(A); a.enroll(B);
  const { nonce } = a.beginTransfer(A, B);
  assert.strictEqual(a.beginTransfer(A, B).reason, 'transfer_in_progress');
  clock.t += TRANSFER_TTL_MS + 1;
  assert.strictEqual(a.acceptTransfer(B, nonce).reason, 'expired');
  assert.strictEqual(a.status().controllerId, A);
  assert.strictEqual(a.status().state, 'active');
  a.beginTransfer(A, B);
  assert.strictEqual(a.cancelTransfer(C).ok, false);
  assert.strictEqual(a.cancelTransfer(B).ok, true);
  assert.strictEqual(a.status().controllerId, A);
});

test('takeover is explicit, acknowledged, never from a recently active controller, and fences the old one', () => {
  const { a, clock } = setup();
  a.enroll(A); a.enroll(B);
  a.heartbeat(A, a.generation);
  assert.strictEqual(a.takeover(B).reason, 'acknowledgement_required');
  assert.strictEqual(a.takeover(B, { acknowledged: true }).reason, 'controller_recently_active');
  clock.t += TAKEOVER_STALE_MS + 1;
  assert.strictEqual(a.takeover(B, { acknowledged: 'yes' }).reason, 'acknowledgement_required');
  const old = a.generation;
  assert.strictEqual(a.takeover(B, { acknowledged: true }).ok, true);
  assert.strictEqual(a.heartbeat(A, old).ok, false);
  assert.strictEqual(a.authorizeAutomatic({ deviceId: A, controllerGeneration: old, intentGen: 0 }).allowed, false);
  assert.strictEqual(a.takeover(B, { acknowledged: true }).reason, 'already_controller');
});

test('after a restart the controller is unknown, not healthy, and nobody is promoted', () => {
  const file = tmp();
  const one = setup(file);
  one.a.enroll(A); one.a.enroll(B); one.a.heartbeat(A, one.a.generation);
  const two = new Authority({ file, now: () => one.clock.t });
  assert.strictEqual(two.status().controllerId, A);
  assert.strictEqual(two.status().controllerHealthy, false);
  assert.strictEqual(two.generation, one.a.generation);
});

test('Keep ON and Keep OFF persist indefinitely and only an explicit AUTO resumes automation', () => {
  const file = tmp();
  const { a, clock } = setup(file);
  a.enroll(A); a.enroll(B);
  const g = a.generation;
  assert.strictEqual(a.authorizeAutomatic({ deviceId: A, controllerGeneration: g, intentGen: 0 }).allowed, true);
  const r = a.submitIntent({ deviceId: B, opId: op(1), mode: 'KEEP_ON' });   // a viewer phone may request intent
  assert.strictEqual(r.ok, true);
  assert.strictEqual(r.intent.gen, 1);
  clock.t += 90 * 24 * 3600_000;                                              // three months, midnights, sunshine
  assert.strictEqual(a.status().intent.mode, 'KEEP_ON');
  assert.strictEqual(a.authorizeAutomatic({ deviceId: A, controllerGeneration: g, intentGen: 1 }).reason, 'manual_hold');
  const restarted = new Authority({ file, now: () => clock.t });
  assert.strictEqual(restarted.status().intent.mode, 'KEEP_ON');
  restarted.submitIntent({ deviceId: A, opId: op(2), mode: 'KEEP_OFF' });
  assert.strictEqual(restarted.authorizeAutomatic({ deviceId: A, controllerGeneration: g, intentGen: 2 }).reason, 'manual_hold');
  restarted.submitIntent({ deviceId: A, opId: op(3), mode: 'AUTO' });
  assert.strictEqual(restarted.authorizeAutomatic({ deviceId: A, controllerGeneration: g, intentGen: 3 }).allowed, true);
});

test('an automatic action prepared before a newer user intent is refused at dispatch', () => {
  const { a } = setup();
  a.enroll(A); a.enroll(B);
  const prepared = { deviceId: A, controllerGeneration: a.generation, intentGen: a.status().intent.gen };
  a.submitIntent({ deviceId: B, opId: op(1), mode: 'KEEP_ON' });
  a.submitIntent({ deviceId: B, opId: op(2), mode: 'AUTO' });                 // back to AUTO, but a different generation
  assert.deepStrictEqual(a.authorizeAutomatic(prepared), { allowed: false, reason: 'stale_intent' });
});

test('duplicate requests, including after restart, change nothing and return the original result', () => {
  const file = tmp();
  const { a, clock } = setup(file);
  a.enroll(A); a.enroll(B);
  const first = a.submitIntent({ deviceId: B, opId: op(7), mode: 'KEEP_OFF' });
  const again = a.submitIntent({ deviceId: B, opId: op(7), mode: 'KEEP_OFF' });
  assert.strictEqual(again.duplicate, true);
  assert.strictEqual(again.intent.gen, first.intent.gen);
  const restarted = new Authority({ file, now: () => clock.t });
  assert.strictEqual(restarted.submitIntent({ deviceId: B, opId: op(7), mode: 'KEEP_ON' }).intent.mode, 'KEEP_OFF');
  assert.strictEqual(restarted.status().intent.gen, 1);
});

test('unknown devices, bad modes and bad ids are refused', () => {
  const { a } = setup();
  a.enroll(A);
  assert.strictEqual(a.submitIntent({ deviceId: C, opId: op(1), mode: 'KEEP_ON' }).reason, 'not_enrolled');
  assert.strictEqual(a.submitIntent({ deviceId: A, opId: op(1), mode: 'OFF_NOW' }).reason, 'invalid');
  assert.strictEqual(a.submitIntent({ deviceId: A, opId: 'x', mode: 'AUTO' }).reason, 'invalid');
  assert.strictEqual(a.status().intent.gen, 0);
});

test('revoking the controller leaves authority vacant and fenced until an explicit takeover', () => {
  const { a } = setup();
  a.enroll(A); a.enroll(B);
  const g = a.generation;
  a.revoke(A);
  assert.strictEqual(a.status().state, 'vacant');
  assert.strictEqual(a.authorizeAutomatic({ deviceId: A, controllerGeneration: g, intentGen: 0 }).allowed, false);
  assert.strictEqual(a.submitIntent({ deviceId: A, opId: op(1), mode: 'AUTO' }).reason, 'not_enrolled');
  assert.strictEqual(a.takeover(B, { acknowledged: true }).ok, true);
  assert.ok(a.generation > g);
});

test('journal replay reproduces the controller, generation and intent after transfers', () => {
  const file = tmp();
  const { a, clock } = setup(file);
  a.enroll(A); a.enroll(B);
  const { nonce } = a.beginTransfer(A, B); a.acceptTransfer(B, nonce);
  a.submitIntent({ deviceId: A, opId: op(1), mode: 'KEEP_ON' });
  const r = new Authority({ file, now: () => clock.t });
  assert.deepStrictEqual({ c: r.controllerId, g: r.generation, i: r.intent.gen }, { c: B, g: a.generation, i: 1 });
  assert.strictEqual(fs.statSync(file).mode & 0o077, 0);
});

const { create } = require('../server');
const { hashPasscode } = require('../auth');

test('authority routes need a session and drive enrollment, intent, transfer and fencing over HTTP', async () => {
  const authority = new Authority({ file: null });
  const { server } = create({ apiKey: 'K', passcodeHash: hashPasscode('abcdef'), authority, fetchImpl: async () => ({ ok: true, status: 200, json: async () => ({ data: {} }) }) });
  await new Promise((r) => server.listen(0, r));
  const base = `http://127.0.0.1:${server.address().port}`;
  try {
    assert.strictEqual((await fetch(base + '/api/authority/status')).status, 401);
    const { token } = await (await fetch(base + '/api/login', { method: 'POST', body: JSON.stringify({ passcode: 'abcdef' }) })).json();
    const h = { Authorization: 'Bearer ' + token };
    const post = async (u, b) => { const r = await fetch(base + u, { method: 'POST', headers: h, body: JSON.stringify(b) }); return { code: r.status, body: await r.json() }; };
    assert.strictEqual((await post('/api/authority/enroll', { deviceId: A, name: 'Nisar' })).body.role, 'controller');
    assert.strictEqual((await post('/api/authority/enroll', { deviceId: B })).body.role, 'viewer');
    const gen = (await (await fetch(base + '/api/authority/status', { headers: h })).json()).generation;
    assert.strictEqual((await post('/api/authority/authorize', { deviceId: A, controllerGeneration: gen, intentGen: 0 })).code, 200);
    assert.strictEqual((await post('/api/authority/intent', { deviceId: B, opId: op(1), mode: 'KEEP_ON' })).code, 200);
    assert.strictEqual((await post('/api/authority/authorize', { deviceId: A, controllerGeneration: gen, intentGen: 0 })).body.reason, 'stale_intent');
    assert.strictEqual((await post('/api/authority/intent', { deviceId: C, opId: op(2), mode: 'AUTO' })).code, 409);
    const begin = await post('/api/authority/transfer/begin', { from: A, to: B });
    assert.strictEqual((await post('/api/authority/transfer/accept', { to: B, nonce: begin.body.nonce })).code, 200);
    assert.strictEqual((await post('/api/authority/authorize', { deviceId: A, controllerGeneration: gen, intentGen: 1 })).body.reason, 'not_controller');
    assert.strictEqual((await post('/api/authority/takeover', { to: A })).body.reason, 'acknowledgement_required');
    assert.strictEqual((await fetch(base + '/api/authority/nothing', { method: 'POST', headers: h, body: '{}' })).status, 404);
  } finally { server.close(); }
});

test('without configuration the authority routes do not exist', async () => {
  const { server } = create({ apiKey: 'K', passcodeHash: hashPasscode('abcdef'), fetchImpl: async () => ({ ok: true, status: 200, json: async () => ({ data: {} }) }) });
  await new Promise((r) => server.listen(0, r));
  const base = `http://127.0.0.1:${server.address().port}`;
  try {
    const { token } = await (await fetch(base + '/api/login', { method: 'POST', body: JSON.stringify({ passcode: 'abcdef' }) })).json();
    assert.strictEqual((await fetch(base + '/api/authority/status', { headers: { Authorization: 'Bearer ' + token } })).status, 404);
  } finally { server.close(); }
});
