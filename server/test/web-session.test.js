'use strict';
// The phone's web view: an enrolled device gets a READ-ONLY token; it reads live data but can never touch owner routes.
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const http = require('node:http');
const { create } = require('../server');
const { Authority } = require('../authority');
const { Sessions } = require('../auth');

function call(port, method, url, headers, body) {
  return new Promise((ok, fail) => {
    const r = http.request({ port, host: '127.0.0.1', method, path: url, headers: headers || {} },
      (res) => { let t = ''; res.on('data', (c) => (t += c)); res.on('end', () => ok({ code: res.statusCode, json: t ? JSON.parse(t) : null })); });
    r.on('error', fail); r.end(body);
  });
}

test('read-only token: reads live data, refused on owner routes and for other methods, expires', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'ws-'));
  const authority = new Authority({ file: path.join(dir, 'a.jsonl') });
  const en = authority.enroll('phone-test-0001', 'Test phone');
  const { server } = create({ apiKey: 'x', passcodeHash: 'x', authority });
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  const port = server.address().port;
  try {
    assert.equal((await call(port, 'POST', '/api/device/web-session', {})).code, 401);
    const s = await call(port, 'POST', '/api/device/web-session', { 'x-device-token': en.token });
    assert.equal(s.code, 200); assert.match(s.json.token, /^[a-f0-9]{48}$/);
    const auth = { authorization: 'Bearer ' + s.json.token };
    assert.equal((await call(port, 'GET', '/api/status', auth)).code, 200);
    assert.equal((await call(port, 'GET', '/api/loads?hours=24', auth)).code, 200);
    assert.equal((await call(port, 'GET', '/api/series?minutes=60', auth)).code, 200);
    assert.equal((await call(port, 'GET', '/api/authority/devices', auth)).code, 401);
    assert.equal((await call(port, 'GET', '/api/ai/intensive', auth)).code, 401);
    assert.equal((await call(port, 'POST', '/api/status', auth)).code === 200, false);
    assert.equal((await call(port, 'GET', '/api/status', { authorization: 'Bearer ' + 'a'.repeat(48) })).code, 401);
  } finally { server.close(); }
});

test('read-only tokens expire after a day and are not owner sessions', () => {
  const s = new Sessions(); const t0 = 1_000_000;
  const t = s.issueReadOnly(t0);
  assert.equal(s.validReadOnly(t, t0 + 1000), true);
  assert.equal(s.valid(t, t0 + 1000), false);
  assert.equal(s.validReadOnly(t, t0 + 25 * 3600_000), false);
});

test('phones read graph points and the inverter record from the server with the device token only', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'ws2-'));
  const authority = new Authority({ file: path.join(dir, 'a.jsonl') });
  const en = authority.enroll('phone-test-0002', 'Test phone');
  const { server } = create({ apiKey: 'x', passcodeHash: 'x', authority });
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  const port = server.address().port;
  try {
    assert.equal((await call(port, 'GET', '/api/device/series?minutes=60', {})).code, 401);
    const s = await call(port, 'GET', '/api/device/series?minutes=60', { 'x-device-token': en.token });
    assert.equal(s.code, 200); assert.ok(Array.isArray(s.json.series));
    assert.equal((await call(port, 'GET', '/api/device/usage', {})).code, 401);
    const u = await call(port, 'GET', '/api/device/usage', { 'x-device-token': en.token });
    assert.equal(u.code, 200); assert.ok(u.json.today && u.json.yesterday && u.json.month);
    const ev = await call(port, 'GET', '/api/device/events', { 'x-device-token': en.token });
    assert.equal(ev.code, 200); assert.ok(Array.isArray(ev.json.switches) && Array.isArray(ev.json.outages));
    assert.equal((await call(port, 'POST', '/api/device/bill-read', { 'x-device-token': en.token }, '{"jpegBase64":"AAAA"}')).code, 404);
    assert.equal((await call(port, 'GET', '/api/device/vendor/status', { 'x-device-token': en.token })).code, 200);
  } finally { server.close(); }
});
