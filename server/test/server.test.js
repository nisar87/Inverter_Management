'use strict';
const test = require('node:test');
const assert = require('node:assert');
const { hashPasscode, verifyPasscode, lockMillis, Sessions } = require('../auth');
const { Poller, num, summary } = require('../poller');
const { create } = require('../server');

test('passcode is stored salted and verifies', () => {
  const a = hashPasscode('123456'), b = hashPasscode('123456');
  assert.notStrictEqual(a, b);                      // different salt every time
  assert.ok(verifyPasscode('123456', a));
  assert.ok(!verifyPasscode('654321', a));
  assert.ok(!verifyPasscode('123456', 'garbage'));
});

test('login lockout matches the phone', () => {
  assert.strictEqual(lockMillis(4), 0); assert.strictEqual(lockMillis(5), 60000);
  assert.strictEqual(lockMillis(6), 300000); assert.strictEqual(lockMillis(8), 900000);
  const s = new Sessions(); const h = hashPasscode('secret1');
  for (let i = 0; i < 5; i++) assert.strictEqual(s.login('1.1.1.1', 'bad', h, 1000).ok, false);
  assert.ok(s.login('1.1.1.1', 'secret1', h, 2000).locked);          // even the right one is refused while locked
  const r = s.login('1.1.1.1', 'secret1', h, 1000 + 61000);
  assert.ok(r.ok && s.valid(r.token, 1000 + 61000));
  assert.ok(!s.valid(r.token, 1000 + 61000 + 13 * 3600_000));        // session expires
});

test('poller sends at most one request a minute and never exposes the key in results', async () => {
  let calls = 0, t = 1_000_000;
  const p = new Poller({ apiKey: 'KEY', now: () => t, fetchImpl: async (url, o) => { calls++; assert.strictEqual(o.headers['X-API-KEY'], 'KEY');
    return { ok: true, status: 200, json: async () => ({ data: { PV_Watt: '1200 W', Output_Load_W: '800', Batt_Status: '90' } }) }; } });
  assert.strictEqual(await p.tick(), 'ok');
  assert.strictEqual(await p.tick(), 'too-soon'); assert.strictEqual(calls, 1);
  t += 61_000; assert.strictEqual(await p.tick(), 'ok'); assert.strictEqual(calls, 2);
  assert.ok(!JSON.stringify(p.latest).includes('KEY'));
  assert.strictEqual(p.history[0].pv, 1200);
});

test('a 403 pauses the poller for 65 minutes', async () => {
  let calls = 0, t = 5_000_000;
  const p = new Poller({ apiKey: 'K', now: () => t, fetchImpl: async () => { calls++; return { ok: false, status: 403 }; } });
  assert.strictEqual(await p.tick(), '403');
  t += 30 * 60_000; assert.strictEqual(await p.tick(), 'paused');
  t += 36 * 60_000; await p.tick(); assert.strictEqual(calls, 2);
});

test('helpers', () => {
  assert.strictEqual(num("1200 W"), 1200);
  assert.strictEqual(num(null), null); assert.strictEqual(num("n/a"), null); assert.strictEqual(num(""), null);
  assert.strictEqual(summary([{ pv: 60000, load: 30000 }], 5).solarKwh, 1);
});

test('web api needs a session and rejects unknown paths', async () => {
  const hash = hashPasscode('abcdef');
  const { server } = create({ apiKey: 'K', passcodeHash: hash, fetchImpl: async () => ({ ok: true, status: 200, json: async () => ({ data: {} }) }) });
  await new Promise((r) => server.listen(0, r));
  const base = `http://127.0.0.1:${server.address().port}`;
  try {
    assert.strictEqual((await fetch(base + '/api/status')).status, 401);
    assert.strictEqual((await fetch(base + '/api/login', { method: 'POST', body: JSON.stringify({ passcode: 'nope' }) })).status, 401);
    const ok = await fetch(base + '/api/login', { method: 'POST', body: JSON.stringify({ passcode: 'abcdef' }) });
    const { token } = await ok.json();
    const st = await fetch(base + '/api/status', { headers: { Authorization: 'Bearer ' + token } });
    assert.strictEqual(st.status, 200);
    assert.strictEqual((await fetch(base + '/api/nothing', { headers: { Authorization: 'Bearer ' + token } })).status, 404);
    assert.strictEqual((await fetch(base + '/')).status, 200);
  } finally { server.close(); }
});

test('many addresses cannot add up to unlimited guesses; the home network can still sign in', () => {
  const stored = hashPasscode('123456');
  const s = new Sessions();
  const now = Date.now();
  for (let i = 0; i < 30; i++) s.login(`203.0.113.${i}`, 'wrong', stored, now);
  assert.strictEqual(s.login('203.0.113.99', 'wrong', stored, now).locked, true);   // a new outside address is refused
  assert.strictEqual(s.login('203.0.113.99', '123456', stored, now).locked, true);  // even with the right passcode, until the count drops
  assert.ok(s.login('192.168.1.20', '123456', stored, now).ok);                      // the owner at home still gets in
  assert.ok(s.login('203.0.113.99', '123456', stored, now + 3600_001).ok);           // an hour later it is open again
});
