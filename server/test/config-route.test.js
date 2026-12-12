'use strict';
// The settings route: a phone reads versioned settings and writes with the version it saw; no secrets are carried.
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const http = require('node:http');
const { create } = require('../server');
const { Authority } = require('../authority');
const { ConfigSync } = require('../config-sync');

function call(port, method, url, token, body) {
  return new Promise((ok, fail) => {
    const data = body ? JSON.stringify(body) : null;
    const r = http.request({ port, host: '127.0.0.1', method, path: url, headers: { 'x-device-token': token || '', ...(data ? { 'content-type': 'application/json', 'content-length': Buffer.byteLength(data) } : {}) } },
      (res) => { let t = ''; res.on('data', (c) => (t += c)); res.on('end', () => ok({ code: res.statusCode, json: t ? JSON.parse(t) : null })); });
    r.on('error', fail); if (data) r.write(data); r.end();
  });
}

test('config route: read, write with version, conflict, bad key, no token', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'cfgroute-'));
  const authority = new Authority({ file: path.join(dir, 'a.jsonl') });
  const configSync = new ConfigSync({ file: path.join(dir, 'c.jsonl') });
  const enrolled = authority.enroll('phone-test-0001', 'Test phone');
  assert.ok(enrolled.ok, JSON.stringify(enrolled));
  const { server } = create({ apiKey: 'x', passcodeHash: 'x', authority, configSync });
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  const port = server.address().port;
  try {
    assert.equal((await call(port, 'GET', '/api/device/config', null)).code, 401);
    const g = await call(port, 'GET', '/api/device/config', enrolled.token);
    assert.equal(g.code, 200); assert.equal(g.json.version, 0);
    const w = await call(port, 'POST', '/api/device/config', enrolled.token, { expectedVersion: 0, patch: { dwellMin: 12 } });
    assert.equal(w.code, 200); assert.equal(w.json.version, 1);
    const c = await call(port, 'POST', '/api/device/config', enrolled.token, { expectedVersion: 0, patch: { dwellMin: 13 } });
    assert.equal(c.code, 409); assert.equal(c.json.values.dwellMin, 12);
    const bad = await call(port, 'POST', '/api/device/config', enrolled.token, { expectedVersion: 1, patch: { apiKey: 'nope' } });
    assert.equal(bad.code, 400);
  } finally { server.close(); configSync.close(); }
});
