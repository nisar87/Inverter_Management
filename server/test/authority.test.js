'use strict';
const test = require('node:test');
const assert = require('node:assert');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { Authority, HEARTBEAT_FRESH_MS, TAKEOVER_STALE_MS, TRANSFER_TTL_MS } = require('../authority');
const { create } = require('../server');
const { hashPasscode } = require('../auth');

const A = 'phone-A-0001', B = 'phone-B-0002', C = 'phone-C-0003';
const op = (n) => `op-${String(n).padStart(6, '0')}`;
const tmp = () => path.join(fs.mkdtempSync(path.join(os.tmpdir(), 'auth-')), 'authority.jsonl');
const T0 = Date.UTC(2026, 11, 9, 6);
const setup = (file = null) => {
  const clock = { t: T0 };
  const a = new Authority({ file, now: () => clock.t });
  return { a, clock };
};
const enrolled = (file) => {
  const s = setup(file);
  s.tokA = s.a.enroll(A, 'Nisar').token; s.tokB = s.a.enroll(B).token;
  return s;
};
const intent = (a, o) => a.submitIntent({ expectedGen: a.intent.gen, ...o });
const live = (s, id = A) => { s.a.heartbeat(id, s.a.generation); };

test('enrollment issues each credential once, the first phone controls, others view', () => {
  const { a } = setup();
  const r1 = a.enroll(A), r2 = a.enroll(B);
  assert.deepStrictEqual([r1.role, r2.role], ['controller', 'viewer']);
  assert.match(r1.token, /^[0-9a-f]{64}$/);
  assert.notStrictEqual(r1.token, r2.token);
  assert.strictEqual(a.enroll(B).reason, 'already_enrolled');
  assert.strictEqual(a.enroll('bad id!').reason, 'invalid_device');
  assert.strictEqual(a.authenticate(r1.token), A);
  assert.strictEqual(a.authenticate(r2.token), B);
});

test('credentials are stored only as hashes', () => {
  const file = tmp();
  const { a } = setup(file);
  const { token } = a.enroll(A);
  assert.ok(!fs.readFileSync(file, 'utf8').includes(token));
  a.close();
  assert.strictEqual(new Authority({ file }).authenticate(token), A);
});

test('impersonation: guessed, truncated, empty, foreign and non-string credentials identify nobody', () => {
  const s = enrolled();
  for (const bad of [undefined, null, '', 'x', s.tokA.slice(0, 40), s.tokA + 'x', s.tokA.toUpperCase(), 12345, {}, [s.tokA]]) assert.strictEqual(s.a.authenticate(bad), null);
});

test('a revoked or rotated credential stops working immediately', () => {
  const s = enrolled();
  const fresh = s.a.rotate(B).token;
  assert.strictEqual(s.a.authenticate(s.tokB), null);
  assert.strictEqual(s.a.authenticate(fresh), B);
  s.a.revoke(B);
  assert.strictEqual(s.a.authenticate(fresh), null);
  assert.strictEqual(s.a.rotate(B).reason, 'unknown_device');
  assert.strictEqual(intent(s.a, { deviceId: B, opId: op(1), mode: 'KEEP_ON' }).reason, 'not_enrolled');
});

test('automatic action needs an existing controller, its generation and a fresh heartbeat', () => {
  const s = enrolled();
  const ask = (o = {}) => s.a.authorizeAutomatic({ deviceId: A, controllerGeneration: s.a.generation, intentGen: 0, ...o });
  assert.strictEqual(ask().reason, 'heartbeat_stale');           // no heartbeat since enrollment or restart
  live(s);
  assert.strictEqual(ask().allowed, true);
  assert.strictEqual(ask({ controllerGeneration: s.a.generation - 1 }).reason, 'not_controller');
  assert.strictEqual(ask({ deviceId: B }).reason, 'not_controller');
  assert.strictEqual(ask({ deviceId: undefined }).reason, 'not_controller');
  s.clock.t += HEARTBEAT_FRESH_MS + 1;
  assert.strictEqual(ask().reason, 'heartbeat_stale');
  live(s);
  intent(s.a, { deviceId: B, opId: op(1), mode: 'KEEP_OFF' });
  assert.strictEqual(ask().reason, 'stale_intent');
  assert.strictEqual(ask({ intentGen: 1 }).reason, 'manual_hold');
});

test('with no valid controller nothing is authorized, including null and undefined callers', () => {
  const s = enrolled();
  live(s);
  s.a.revoke(A);
  assert.strictEqual(s.a.status().state, 'vacant');
  for (const dev of [A, B, null, undefined]) assert.strictEqual(s.a.authorizeAutomatic({ deviceId: dev, controllerGeneration: s.a.generation, intentGen: 0 }).reason, 'no_controller');
  assert.strictEqual(s.a.heartbeat(null, s.a.generation).reason, 'not_controller');
  assert.strictEqual(s.a.heartbeat(undefined, s.a.generation).reason, 'not_controller');
  assert.strictEqual(s.a.beginTransfer(undefined, B).reason, 'not_controller');
});

test('a clock rolled back after the heartbeat blocks automation and takeover', () => {
  const s = enrolled();
  live(s);
  s.clock.t -= 10 * 60_000;
  assert.strictEqual(s.a.authorizeAutomatic({ deviceId: A, controllerGeneration: s.a.generation, intentGen: 0 }).reason, 'clock_rollback');
  assert.strictEqual(s.a.status().controllerHealthy, false);
  assert.strictEqual(s.a.takeover(B, { acknowledged: true }).reason, 'controller_recently_active');
});

test('transfer: both phones act, the generation fences the old controller and the new one must speak first', () => {
  const s = enrolled();
  live(s);
  const old = s.a.generation;
  assert.strictEqual(s.a.beginTransfer(B, A).reason, 'not_controller');
  const { nonce } = s.a.beginTransfer(A, B);
  assert.strictEqual(s.a.authorizeAutomatic({ deviceId: A, controllerGeneration: old, intentGen: 0 }).reason, 'not_controller');   // beginning a transfer already fenced the old generation
  assert.strictEqual(s.a.authorizeAutomatic({ deviceId: A, controllerGeneration: s.a.generation, intentGen: 0 }).reason, 'transfer_in_progress');
  assert.strictEqual(s.a.acceptTransfer(B, 'wrong').ok, false);
  assert.strictEqual(s.a.acceptTransfer(C, nonce).ok, false);
  assert.strictEqual(s.a.acceptTransfer(B, nonce).ok, true);
  assert.strictEqual(s.a.acceptTransfer(B, nonce).ok, false);     // a nonce is single use
  assert.strictEqual(s.a.authorizeAutomatic({ deviceId: A, controllerGeneration: old, intentGen: 0 }).reason, 'not_controller');
  assert.strictEqual(s.a.authorizeAutomatic({ deviceId: B, controllerGeneration: s.a.generation, intentGen: 0 }).reason, 'heartbeat_stale');
  live(s, B);
  assert.strictEqual(s.a.authorizeAutomatic({ deviceId: B, controllerGeneration: s.a.generation, intentGen: 0 }).allowed, true);
});

test('concurrent transfers: a second begin is refused and an old nonce cannot be reused', () => {
  const s = enrolled();
  s.a.enroll(C);
  const first = s.a.beginTransfer(A, B);
  assert.strictEqual(s.a.beginTransfer(A, C).reason, 'transfer_in_progress');
  assert.strictEqual(s.a.acceptTransfer(C, first.nonce).ok, false);
  s.a.cancelTransfer(A);
  const second = s.a.beginTransfer(A, C);
  assert.strictEqual(s.a.acceptTransfer(B, first.nonce).ok, false);
  assert.strictEqual(s.a.acceptTransfer(C, first.nonce).ok, false);
  assert.strictEqual(s.a.acceptTransfer(C, second.nonce).ok, true);
});

test('revoking a transfer target or source cancels the transfer and nothing can accept it', () => {
  let s = enrolled();
  let { nonce } = s.a.beginTransfer(A, B);
  s.a.revoke(B);
  assert.strictEqual(s.a.status().state, 'active');
  assert.strictEqual(s.a.acceptTransfer(B, nonce).ok, false);
  assert.strictEqual(s.a.beginTransfer(A, B).reason, 'invalid_target');
  s = enrolled();
  ({ nonce } = s.a.beginTransfer(A, B));
  s.a.revoke(A);
  assert.strictEqual(s.a.acceptTransfer(B, nonce).ok, false);
  assert.strictEqual(s.a.status().controllerId, null);
});

test('an unanswered transfer expires; takeover is refused while it is live', () => {
  const s = enrolled();
  live(s);
  const { nonce } = s.a.beginTransfer(A, B);
  s.clock.t += TAKEOVER_STALE_MS + 1;
  assert.strictEqual(s.a.takeover(B, { acknowledged: true }).reason, 'transfer_in_progress');
  s.clock.t += TRANSFER_TTL_MS;
  assert.strictEqual(s.a.acceptTransfer(B, nonce).ok, false);
  assert.strictEqual(s.a.status().controllerId, A);
});

test('takeover: owner-acknowledged, never from a recently active controller, and it fences the old one', () => {
  const s = enrolled();
  live(s);
  s.clock.t += 60_000;
  assert.strictEqual(s.a.takeover(B).reason, 'acknowledgement_required');
  assert.strictEqual(s.a.takeover(B, { acknowledged: 'yes' }).reason, 'acknowledgement_required');
  assert.strictEqual(s.a.takeover(B, { acknowledged: true }).reason, 'controller_recently_active');
  s.clock.t += TAKEOVER_STALE_MS;
  const old = s.a.generation;
  assert.strictEqual(s.a.takeover(B, { acknowledged: true }).ok, true);
  assert.strictEqual(s.a.heartbeat(A, old).ok, false);
  assert.strictEqual(s.a.authorizeAutomatic({ deviceId: A, controllerGeneration: old, intentGen: 0 }).allowed, false);
  assert.strictEqual(s.a.takeover(B, { acknowledged: true }).reason, 'already_controller');
});

test('takeover refuses a revoked target and, after a restart, waits until the controller can be known silent', () => {
  const file = tmp();
  const s = enrolled(file);
  live(s);
  s.a.revoke(B);
  assert.strictEqual(s.a.takeover(B, { acknowledged: true }).reason, 'invalid_target');
  const t = enrolled(tmp());
  t.a.enroll(C);
  live(t);
  const clock = { t: t.clock.t + 10_000 };
  t.a.close();
  const restarted = new Authority({ file: t.a.file, now: () => clock.t });
  assert.strictEqual(restarted.status().controllerHealthy, false);
  assert.strictEqual(restarted.takeover(C, { acknowledged: true }).reason, 'controller_status_unknown');
  clock.t += TAKEOVER_STALE_MS + 1;
  assert.strictEqual(restarted.takeover(C, { acknowledged: true }).ok, true);
});

test('Keep ON and Keep OFF never expire, survive restart and only explicit AUTO resumes', () => {
  const file = tmp();
  const s = enrolled(file);
  intent(s.a, { deviceId: B, opId: op(1), mode: 'KEEP_ON' });
  s.clock.t += 90 * 24 * 3600_000;
  s.a.close();
  const r = new Authority({ file, now: () => s.clock.t });
  assert.strictEqual(r.status().intent.mode, 'KEEP_ON');
  r.heartbeat(A, r.generation);
  assert.strictEqual(r.authorizeAutomatic({ deviceId: A, controllerGeneration: r.generation, intentGen: 1 }).reason, 'manual_hold');
  intent(r, { deviceId: A, opId: op(2), mode: 'AUTO' });
  assert.strictEqual(r.authorizeAutomatic({ deviceId: A, controllerGeneration: r.generation, intentGen: 2 }).allowed, true);
});

test('idempotency is durable: duplicates replay the result, conflicting reuse is refused, across restarts', () => {
  const file = tmp();
  const s = enrolled(file);
  const first = intent(s.a, { deviceId: B, opId: op(7), mode: 'KEEP_OFF', expectedGen: 0 });
  assert.strictEqual(intent(s.a, { deviceId: B, opId: op(7), mode: 'KEEP_OFF', expectedGen: 0 }).duplicate, true);
  assert.strictEqual(intent(s.a, { deviceId: B, opId: op(7), mode: 'KEEP_ON', expectedGen: 0 }).reason, 'op_conflict');
  assert.strictEqual(intent(s.a, { deviceId: A, opId: op(7), mode: 'KEEP_OFF', expectedGen: 0 }).reason, 'op_conflict');
  s.a.close();
  const r = new Authority({ file, now: () => s.clock.t });
  assert.strictEqual(intent(r, { deviceId: B, opId: op(7), mode: 'KEEP_OFF', expectedGen: 0 }).intent.gen, first.intent.gen);
  assert.strictEqual(intent(r, { deviceId: B, opId: op(7), mode: 'KEEP_ON', expectedGen: 0 }).reason, 'op_conflict');
  assert.strictEqual(r.status().intent.gen, 1);
  for (const bad of [{ opId: 'x', mode: 'AUTO' }, { opId: op(8), mode: 'OFF_NOW' }]) assert.strictEqual(intent(r, { deviceId: B, ...bad }).reason, 'invalid');
});

test('a corrupted journal fails closed; a torn final line does not', () => {
  const file = tmp();
  const s = enrolled(file);
  intent(s.a, { deviceId: B, opId: op(1), mode: 'KEEP_ON' });
  const good = fs.readFileSync(file, 'utf8');
  fs.writeFileSync(file, good + '{"t":"intent","mode":"KEE');
  s.a.close();
  const torn = new Authority({ file });
  assert.strictEqual(torn.status().intent.mode, 'KEEP_ON'); torn.close();
  const lines = good.trim().split('\n'); lines.splice(1, 0, '{{not json'); fs.writeFileSync(file, lines.join('\n') + '\n');
  const bad = new Authority({ file });
  assert.strictEqual(bad.status().state, 'journal_corrupt');
  assert.strictEqual(bad.authenticate(s.tokA), null);
  assert.strictEqual(bad.authorizeAutomatic({ deviceId: A, controllerGeneration: 1, intentGen: 0 }).reason, 'journal_corrupt');
  assert.strictEqual(bad.enroll(C).reason, 'journal_corrupt');
});

test('a journal that cannot be written changes nothing', () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'auth-gone-'));
  const a = new Authority({ file: path.join(dir, 'a.jsonl') });
  fs.rmSync(dir, { recursive: true });
  assert.throws(() => a.enroll(A));
  assert.strictEqual(a.devices.size, 0);
  assert.strictEqual(a.status().state, 'vacant');
  assert.throws(() => new Authority({ file: path.join(dir, 'sub', 'a.jsonl') }));   // an unusable location stops startup
});

test('HTTP: device identity comes from the credential, owner actions need the passcode session', async () => {
  const authority = new Authority({ file: null });
  const { server } = create({ apiKey: 'K', passcodeHash: hashPasscode('abcdef'), authority, fetchImpl: async () => ({ ok: true, status: 200, json: async () => ({ data: {} }) }) });
  await new Promise((r) => server.listen(0, r));
  const base = `http://127.0.0.1:${server.address().port}`;
  try {
    const { token } = await (await fetch(base + '/api/login', { method: 'POST', body: JSON.stringify({ passcode: 'abcdef' }) })).json();
    const owner = { Authorization: 'Bearer ' + token };
    const ownerPost = async (u, b) => { const r = await fetch(base + u, { method: 'POST', headers: owner, body: JSON.stringify(b) }); return { code: r.status, body: await r.json() }; };
    const dev = (tok) => async (u, b) => { const r = await fetch(base + u, { method: 'POST', headers: { 'X-Device-Token': tok }, body: JSON.stringify(b) }); return { code: r.status, body: await r.json() }; };
    // Nothing is possible without a session or credential.
    assert.strictEqual((await fetch(base + '/api/authority/status')).status, 401);
    assert.strictEqual((await fetch(base + '/api/device/status')).status, 401);
    assert.strictEqual((await dev('0'.repeat(64))('/api/device/intent', { opId: op(1), mode: 'KEEP_ON' })).code, 401);
    const ea = await ownerPost('/api/authority/enroll', { deviceId: A, name: 'Nisar' });
    const eb = await ownerPost('/api/authority/enroll', { deviceId: B });
    assert.deepStrictEqual([ea.body.role, eb.body.role], ['controller', 'viewer']);
    const asA = dev(ea.body.token), asB = dev(eb.body.token);
    // A device credential is not an owner session: it cannot enroll, revoke or take over.
    for (const u of ['/api/authority/enroll', '/api/authority/revoke', '/api/authority/takeover']) {
      const r = await fetch(base + u, { method: 'POST', headers: { 'X-Device-Token': ea.body.token, Authorization: 'Bearer ' + ea.body.token }, body: JSON.stringify({ deviceId: C, to: B, acknowledged: true }) });
      assert.strictEqual(r.status, 401);
    }
    // Claiming to be the controller in the body does not make a viewer one.
    assert.strictEqual((await asB('/api/device/heartbeat', { deviceId: A, generation: 1 })).code, 409);
    assert.strictEqual((await asB('/api/device/transfer/begin', { from: A, to: B })).code, 409);
    assert.strictEqual((await asB('/api/device/authorize', { deviceId: A, controllerGeneration: 1, intentGen: 0 })).code, 409);
    assert.strictEqual((await asA('/api/device/heartbeat', { generation: 1 })).code, 200);
    assert.strictEqual((await asA('/api/device/authorize', { controllerGeneration: 1, intentGen: 0 })).code, 200);
    const intent = await asB('/api/device/intent', { deviceId: A, opId: op(1), mode: 'KEEP_ON', expectedGen: 0 });
    assert.strictEqual(intent.body.intent.by, B);
    assert.strictEqual((await asA('/api/device/authorize', { controllerGeneration: 1, intentGen: 0 })).body.reason, 'stale_intent');
    assert.strictEqual((await asA('/api/device/intent', { opId: op(1), mode: 'KEEP_OFF', expectedGen: 0 })).body.reason, 'op_conflict');
    // Revocation takes effect on the next request.
    assert.strictEqual((await ownerPost('/api/authority/revoke', { deviceId: B })).code, 200);
    assert.strictEqual((await asB('/api/device/intent', { opId: op(2), mode: 'AUTO', expectedGen: 1 })).code, 401);
    assert.strictEqual((await fetch(base + '/api/nothing', { headers: owner })).status, 404);
  } finally { server.close(); }
});

test('HTTP: an unwritable journal answers 503 instead of crashing or acting', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'auth-503-'));
  const authority = new Authority({ file: path.join(dir, 'a.jsonl') });
  fs.rmSync(dir, { recursive: true });
  const { server } = create({ apiKey: 'K', passcodeHash: hashPasscode('abcdef'), authority, fetchImpl: async () => ({ ok: true, status: 200, json: async () => ({ data: {} }) }) });
  await new Promise((r) => server.listen(0, r));
  const base = `http://127.0.0.1:${server.address().port}`;
  try {
    const { token } = await (await fetch(base + '/api/login', { method: 'POST', body: JSON.stringify({ passcode: 'abcdef' }) })).json();
    const r = await fetch(base + '/api/authority/enroll', { method: 'POST', headers: { Authorization: 'Bearer ' + token }, body: JSON.stringify({ deviceId: A }) });
    assert.strictEqual(r.status, 503);
    assert.strictEqual(authority.devices.size, 0);
  } finally { server.close(); }
});

test('without configuration the authority and device routes do not exist', async () => {
  const { server } = create({ apiKey: 'K', passcodeHash: hashPasscode('abcdef'), fetchImpl: async () => ({ ok: true, status: 200, json: async () => ({ data: {} }) }) });
  await new Promise((r) => server.listen(0, r));
  const base = `http://127.0.0.1:${server.address().port}`;
  try {
    const { token } = await (await fetch(base + '/api/login', { method: 'POST', body: JSON.stringify({ passcode: 'abcdef' }) })).json();
    assert.strictEqual((await fetch(base + '/api/authority/status', { headers: { Authorization: 'Bearer ' + token } })).status, 404);
    assert.strictEqual((await fetch(base + '/api/device/status', { headers: { 'X-Device-Token': 'a'.repeat(64) } })).status, 404);
  } finally { server.close(); }
});

// ---- Review checkpoint 2: journal recovery, single writer, stale intent, fencing ----
const jfile = () => tmp();
const lines = (file) => fs.readFileSync(file, 'utf8').split('\n').filter(Boolean);

test('a torn tail is repaired before the next append: valid intent, another crash, restart', () => {
  const file = jfile();
  const s = enrolled(file);
  intent(s.a, { deviceId: B, opId: op(1), mode: 'KEEP_ON' });
  s.a.close();
  fs.appendFileSync(file, '{"t":"intent","mode":"KEEP_O');                    // crash mid-write
  const r1 = new Authority({ file, now: () => s.clock.t });
  assert.strictEqual(r1.status().intent.mode, 'KEEP_ON');
  assert.ok(fs.readFileSync(file, 'utf8').endsWith('\n'), 'tail repaired on disk');
  assert.strictEqual(intent(r1, { deviceId: B, opId: op(2), mode: 'KEEP_OFF' }).ok, true);
  r1.close();
  fs.appendFileSync(file, '{"t":"intent","mo');                               // a second crash
  const r2 = new Authority({ file, now: () => s.clock.t });
  assert.strictEqual(r2.corrupt, null);
  assert.strictEqual(r2.status().intent.mode, 'KEEP_OFF');
  assert.strictEqual(r2.status().intent.gen, 2);
  r2.close();
  for (const l of lines(file)) JSON.parse(l);                                  // every stored line is whole JSON
});

test('a complete final record missing only its newline is kept and terminated', () => {
  const file = jfile();
  const s = enrolled(file);
  intent(s.a, { deviceId: B, opId: op(1), mode: 'KEEP_ON' });
  s.a.close();
  fs.writeFileSync(file, fs.readFileSync(file, 'utf8').replace(/\n$/, ''));
  const r = new Authority({ file });
  assert.strictEqual(r.status().intent.mode, 'KEEP_ON');
  intent(r, { deviceId: B, opId: op(2), mode: 'AUTO' });
  r.close();
  assert.strictEqual(new Authority({ file }).status().intent.gen, 2);
});

test('recovery rejects records that are well-formed JSON but invalid for the state', () => {
  const base = enrolled(jfile());
  base.a.close();
  const good = fs.readFileSync(base.a.file, 'utf8');
  const hash = 'a'.repeat(64);
  const cases = {
    'unknown type': { t: 'launch', at: 1 },
    'controller skipping a generation': { t: 'controller', id: B, gen: 99, at: 1 },
    'controller for an unknown device': { t: 'controller', id: 'ghost-0001', gen: 2, at: 1 },
    'intent with a gap in generations': { t: 'intent', mode: 'KEEP_ON', gen: 5, expectedGen: 0, by: B, opId: op(1), at: 1 },
    'intent by an unenrolled device': { t: 'intent', mode: 'KEEP_ON', gen: 1, expectedGen: 0, by: 'ghost-0001', opId: op(1), at: 1 },
    'intent with a bad mode': { t: 'intent', mode: 'OFF_NOW', gen: 1, expectedGen: 0, by: B, opId: op(1), at: 1 },
    'transfer from a non-controller': { t: 'transfer', from: B, to: A, nonce: 'a'.repeat(24), at: 1 },
    'cancel without a transfer': { t: 'transfer_cancel', at: 1 },
    'revoke of an unknown device': { t: 'revoke', id: 'ghost-0001', at: 1 },
    'enroll with a short token hash': { t: 'enroll', id: 'phone-Z-0009', name: '', tokenHash: 'abc', at: 1 },
    'enroll of an already active device': { t: 'enroll', id: A, name: '', tokenHash: hash, at: 1 },
    'record without a time': { t: 'revoke', id: B },
  };
  for (const [name, rec] of Object.entries(cases)) {
    const f = jfile();
    fs.writeFileSync(f, good + JSON.stringify(rec) + '\n');
    const r = new Authority({ file: f });
    assert.match(String(r.corrupt), /invalid record/, name);
    assert.strictEqual(r.status().state, 'journal_corrupt', name);
    assert.strictEqual(r.authenticate(base.tokA), null, name);
    assert.strictEqual(r.enroll(C).reason, 'journal_corrupt', name);
    r.close();
  }
});

test('a valid intent for an unenrolled device cannot be replayed from a forged journal line', () => {
  const s = enrolled(jfile());
  s.a.close();
  fs.appendFileSync(s.a.file, JSON.stringify({ t: 'intent', mode: 'KEEP_ON', gen: 1, expectedGen: 0, by: 'phone-X-0009', opId: op(3), at: 1 }) + '\n');
  assert.ok(new Authority({ file: s.a.file }).corrupt);
});

test('an uncertain write (short write or fsync error) faults the authority until restart; memory never runs ahead', () => {
  const file = jfile();
  const s = enrolled(file);
  intent(s.a, { deviceId: B, opId: op(1), mode: 'KEEP_ON' });
  const real = fs.fsyncSync;
  fs.fsyncSync = () => { throw new Error('disk error'); };
  try { assert.throws(() => intent(s.a, { deviceId: B, opId: op(2), mode: 'KEEP_OFF' })); } finally { fs.fsyncSync = real; }
  assert.strictEqual(s.a.status().intent.mode, 'KEEP_ON');                    // memory stayed behind the possibly-written record
  assert.strictEqual(s.a.status().state, 'journal_fault');
  assert.strictEqual(s.a.authenticate(s.tokA), null);
  assert.strictEqual(intent(s.a, { deviceId: B, opId: op(3), mode: 'AUTO' }).reason, 'journal_fault');
  assert.strictEqual(s.a.authorizeAutomatic({ deviceId: A, controllerGeneration: s.a.generation, intentGen: 1 }).reason, 'journal_fault');
  assert.strictEqual(s.a.enroll(C).reason, 'journal_fault');
  s.a.close();
  const r = new Authority({ file });                                           // restart reads what really reached the disk
  assert.strictEqual(r.corrupt, null);
  assert.strictEqual(r.status().intent.mode, 'KEEP_OFF');
  assert.strictEqual(intent(r, { deviceId: B, opId: op(2), mode: 'KEEP_OFF', expectedGen: 1 }).duplicate, true);   // the uncertain write had in fact reached the disk: the retry replays it
});

test('only one process may own the authority journal; a stale lock is replaced; an interrupted recovery fails closed', () => {
  const file = jfile();
  const first = new Authority({ file });
  assert.throws(() => new Authority({ file }), /in use/);
  first.close();
  fs.writeFileSync(file + '.lock', '2147483646:deadbeef');                     // owner process no longer exists
  const second = new Authority({ file });
  assert.ok(second.lock);
  second.close();
  assert.strictEqual(fs.existsSync(file + '.lock'), false);
  fs.writeFileSync(file + '.lock', '2147483646:deadbeef');
  fs.writeFileSync(file + '.lock.recover', 'x');                                // another process is (or died while) recovering
  assert.throws(() => new Authority({ file }), /recovery/);
  fs.unlinkSync(file + '.lock.recover'); fs.unlinkSync(file + '.lock');
  const lockedByLive = new Authority({ file });
  lockedByLive.lock.release();                                                 // release only removes our own lock
  fs.writeFileSync(file + '.lock', `${process.pid}:someoneelse`);
  assert.throws(() => new Authority({ file }), /in use/);
  fs.unlinkSync(file + '.lock');
});

test('a delayed manual intent cannot overwrite a newer instruction', () => {
  const s = enrolled();
  const seen = s.a.status().intent.gen;                                        // both phones composed their request here
  assert.strictEqual(s.a.submitIntent({ deviceId: B, opId: op(1), mode: 'KEEP_OFF', expectedGen: seen }).ok, true);
  const late = s.a.submitIntent({ deviceId: A, opId: op(2), mode: 'KEEP_ON', expectedGen: seen });
  assert.deepStrictEqual([late.ok, late.reason, late.currentGen], [false, 'stale_generation', 1]);
  assert.strictEqual(s.a.status().intent.mode, 'KEEP_OFF');
  for (const bad of [undefined, null, -1, 1.5, '0']) assert.strictEqual(s.a.submitIntent({ deviceId: A, opId: op(3), mode: 'AUTO', expectedGen: bad }).reason, 'invalid');
  assert.strictEqual(s.a.submitIntent({ deviceId: B, opId: op(1), mode: 'KEEP_OFF', expectedGen: seen }).duplicate, true);  // a retry still replays
});

test('wall-clock jumps do not affect heartbeat freshness; the monotonic clock does', () => {
  const wall = { t: T0 }, mono = { t: 1000 };
  const a = new Authority({ file: null, now: () => wall.t, mono: () => mono.t });
  a.enroll(A);
  a.heartbeat(A, a.generation);
  wall.t -= 3600_000;                                                          // NTP step backwards
  assert.strictEqual(a.authorizeAutomatic({ deviceId: A, controllerGeneration: a.generation, intentGen: 0 }).allowed, true);
  wall.t += 99 * 3600_000;                                                     // and far forwards
  assert.strictEqual(a.authorizeAutomatic({ deviceId: A, controllerGeneration: a.generation, intentGen: 0 }).allowed, true);
  mono.t += HEARTBEAT_FRESH_MS + 1;
  assert.strictEqual(a.authorizeAutomatic({ deviceId: A, controllerGeneration: a.generation, intentGen: 0 }).reason, 'heartbeat_stale');
});

test('beginning or cancelling a transfer fences earlier authority and demands a new heartbeat', () => {
  const s = enrolled();
  live(s);
  const g0 = s.a.generation;
  s.a.beginTransfer(A, B);
  assert.ok(s.a.generation > g0);
  assert.strictEqual(s.a.heartbeat(A, g0).ok, false);                          // heartbeat under the old generation is refused
  s.a.cancelTransfer(B);                                                       // the target may decline
  const g1 = s.a.generation;
  assert.ok(g1 > g0 + 1);
  assert.strictEqual(s.a.authorizeAutomatic({ deviceId: A, controllerGeneration: g0, intentGen: 0 }).reason, 'not_controller');
  assert.strictEqual(s.a.authorizeAutomatic({ deviceId: A, controllerGeneration: g1, intentGen: 0 }).reason, 'heartbeat_stale');
  assert.strictEqual(s.a.takeover(B, { acknowledged: true }).reason, 'controller_recently_active');   // cancelling did not make A look silent
  s.a.heartbeat(A, g1);
  assert.strictEqual(s.a.authorizeAutomatic({ deviceId: A, controllerGeneration: g1, intentGen: 0 }).allowed, true);
});

test('HTTP: a credential rotated or revoked while a request body is arriving is refused', async () => {
  const authority = new Authority({ file: null });
  const { server } = create({ apiKey: 'K', passcodeHash: hashPasscode('abcdef'), authority, fetchImpl: async () => ({ ok: true, status: 200, json: async () => ({ data: {} }) }) });
  await new Promise((r) => server.listen(0, r));
  const port = server.address().port;
  try {
    const { token: tok } = authority.enroll(A);
    const net = require('net');
    const sock = net.connect(port, '127.0.0.1');
    const body = JSON.stringify({ opId: op(1), mode: 'KEEP_ON', expectedGen: 0 });
    sock.write(`POST /api/device/intent HTTP/1.1\r\nHost: x\r\nX-Device-Token: ${tok}\r\nContent-Length: ${body.length}\r\n\r\n`);
    await new Promise((r) => setTimeout(r, 50));                               // headers arrived, body still pending
    authority.rotate(A);                                                       // owner rotates in the meantime
    sock.write(body);
    const reply = await new Promise((res) => { let d = ''; sock.on('data', (c) => { d += c; if (d.includes('\r\n\r\n') && /\}$/.test(d)) { sock.end(); res(d); } }); sock.on('close', () => res(d)); });
    assert.match(reply, /^HTTP\/1.1 401/);
    assert.strictEqual(authority.status().intent.gen, 0);
  } finally { server.close(); }
});

test('HTTP: a device credential cannot reach the AI cap or resume routes', async () => {
  const authority = new Authority({ file: null });
  const { AiBudget } = require('../ai-budget');
  const budget = new AiBudget({ file: null });
  const { server } = create({ apiKey: 'K', passcodeHash: hashPasscode('abcdef'), authority, ai: { budget, advisor: { enabled: true } }, fetchImpl: async () => ({ ok: true, status: 200, json: async () => ({ data: {} }) }) });
  await new Promise((r) => server.listen(0, r));
  const base = `http://127.0.0.1:${server.address().port}`;
  try {
    const { token } = authority.enroll(A);
    for (const u of ['/api/ai/cap', '/api/ai/resume']) {
      const r = await fetch(base + u, { method: 'POST', headers: { 'X-Device-Token': token, Authorization: 'Bearer ' + token }, body: JSON.stringify({ capMicroUsd: 99_000_000 }) });
      assert.strictEqual(r.status, 401);
    }
    assert.strictEqual(budget.cap, 500_000);
  } finally { server.close(); }
});

// ---- optional controller lease ----
const LEASE = 60_000;
const leased = (leaseMs) => {
  const clock = { t: T0 };
  const a = new Authority({ file: null, now: () => clock.t, leaseMs });
  a.enroll(A); a.enroll(B);
  return { a, clock };
};
const autoOk = (a, id = A) => a.authorizeAutomatic({ deviceId: id, controllerGeneration: a.generation, intentGen: a.intent.gen });

test('lease off: a silent controller stays active and behaves as before', () => {
  const { a, clock } = leased(undefined);
  a.heartbeat(A, a.generation);
  clock.t += 10 * 60 * 60_000;
  assert.strictEqual(a.status().state, 'active');
  assert.strictEqual(a.heartbeat(A, a.generation).ok, true);
  assert.strictEqual(a.workLease(A, a.generation).ok, true);
});

test('lease on and renewed: stays active past the lease length', () => {
  const { a, clock } = leased(LEASE);
  for (let i = 0; i < 5; i++) { clock.t += LEASE - 1000; assert.strictEqual(a.heartbeat(A, a.generation).ok, true); }
  assert.strictEqual(a.status().state, 'active');
  assert.strictEqual(autoOk(a).allowed, true);
});

test('lease expired: lapsed, generation unchanged, every command refused', () => {
  const { a, clock } = leased(LEASE);
  a.heartbeat(A, a.generation);
  const gen = a.generation;
  clock.t += LEASE + 1;
  assert.strictEqual(a.status().state, 'lapsed');
  assert.strictEqual(a.status().controllerHealthy, false);
  assert.strictEqual(a.generation, gen);
  assert.strictEqual(a.heartbeat(A, gen).reason, 'lease_lapsed');
  assert.strictEqual(a.workLease(A, gen).reason, 'lease_lapsed');
  assert.strictEqual(autoOk(a).reason, 'lease_lapsed');
  assert.strictEqual(a.beginTransfer(A, B).reason, 'lease_lapsed');
  assert.strictEqual(a.advisoryAuthorityTag(A, gen), null);
});

test('lease: takeover after a lapse still needs acknowledgement and the stale wait, and fences the old controller', () => {
  const { a, clock } = leased(LEASE);
  a.heartbeat(A, a.generation);
  clock.t += LEASE + 1;
  assert.strictEqual(a.status().state, 'lapsed');
  assert.strictEqual(a.takeover(B).reason, 'acknowledgement_required');
  assert.strictEqual(a.takeover(B, { acknowledged: true }).reason, 'controller_recently_active');
  clock.t += TAKEOVER_STALE_MS;
  const old = a.generation;
  assert.strictEqual(a.takeover(B, { acknowledged: true }).ok, true);
  assert.strictEqual(a.generation, old + 1);
  assert.strictEqual(a.status().state, 'active');
  assert.strictEqual(a.heartbeat(A, old).reason, 'not_controller');
  assert.strictEqual(a.heartbeat(B, a.generation).ok, true);
});

test('lease: a lapsed controller cannot revive itself, even by a heartbeat after the lapse', () => {
  const { a, clock } = leased(LEASE);
  a.heartbeat(A, a.generation);
  clock.t += LEASE + 1;
  assert.strictEqual(a.heartbeat(A, a.generation).ok, false);
  assert.strictEqual(a.status().state, 'lapsed');
});

test('lease: a clock going backwards never revives an expired lease', () => {
  const { a, clock } = leased(LEASE);
  a.heartbeat(A, a.generation);
  clock.t += LEASE + 1;
  assert.strictEqual(a.status().state, 'lapsed');
  clock.t = T0;                                           // clock stepped back to the moment of the last renewal
  assert.strictEqual(a.status().state, 'lapsed');
  assert.strictEqual(a.heartbeat(A, a.generation).ok, false);
  assert.strictEqual(autoOk(a).allowed, false);
});

test('lease: bad leaseMs is refused', () => {
  for (const bad of [0, -5, NaN, 'x']) assert.throws(() => new Authority({ file: null, leaseMs: bad }));
});
