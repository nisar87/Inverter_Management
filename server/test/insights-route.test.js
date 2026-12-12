'use strict';
// Meter and playbook routes: off unless configured; the owner's meter B scenario works; bad readings are refused; no token = 401.
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const http = require('node:http');
const { create } = require('../server');
const { Authority } = require('../authority');
const { buildMeter, buildPlaybook } = require('../insights-wiring');

function call(port, method, url, token, body) {
  return new Promise((ok, fail) => {
    const data = body ? JSON.stringify(body) : null;
    const r = http.request({ port, host: '127.0.0.1', method, path: url, headers: { 'x-device-token': token || '', ...(data ? { 'content-type': 'application/json', 'content-length': Buffer.byteLength(data) } : {}) } },
      (res) => { let t = ''; res.on('data', (c) => (t += c)); res.on('end', () => ok({ code: res.statusCode, json: t ? JSON.parse(t) : null })); });
    r.on('error', fail); if (data) r.write(data); r.end();
  });
}

test('not configured: both routes are 404', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'ins0-'));
  const authority = new Authority({ file: path.join(dir, 'a.jsonl') });
  const en = authority.enroll('phone-test-0001', 'Test phone');
  const { server } = create({ apiKey: 'x', passcodeHash: 'x', authority });
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  const port = server.address().port;
  try {
    assert.equal((await call(port, 'GET', '/api/device/meter', en.token)).code, 404);
    assert.equal((await call(port, 'GET', '/api/device/playbook', en.token)).code, 404);
  } finally { server.close(); }
});

test('meter B scenario: 57 used at 13776, limit 170; add reading, bad reading refused, 401 without token', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'ins1-'));
  const now = Date.parse('2026-12-14T08:00:00Z');
  const e = { METER_ID: 'B', METER_FILE: path.join(dir, 'meter.json'), METER_START_READING: '13776', METER_START_USED: '57', METER_LIMIT: '170', METER_READING_DAY: '28', METER_START_DATE: '2026-12-12', PLAYBOOK_FILE: path.join(dir, 'pb.json') };
  const meter = buildMeter(e, { now: () => now }), playbook = buildPlaybook(e, { now: () => now });
  const authority = new Authority({ file: path.join(dir, 'a.jsonl') });
  const en = authority.enroll('phone-test-0001', 'Test phone');
  const { server } = create({ apiKey: 'x', passcodeHash: 'x', authority, meter, playbook });
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  const port = server.address().port;
  try {
    assert.equal((await call(port, 'GET', '/api/device/meter', null)).code, 401);
    const g = await call(port, 'GET', '/api/device/meter', en.token);
    assert.equal(g.code, 200); assert.equal(g.json.meter, 'B'); assert.equal(g.json.used, 57);
    const ok = await call(port, 'POST', '/api/device/meter-reading', en.token, { date: '2026-12-14', reading: 13790 });
    assert.equal(ok.code, 200);
    const bad = await call(port, 'POST', '/api/device/meter-reading', en.token, { date: '2026-12-15', reading: 13700 });
    assert.equal(bad.code, 400);
    assert.equal(JSON.parse(fs.readFileSync(e.METER_FILE, 'utf8')).readings.length, 1);
    assert.equal(fs.statSync(e.METER_FILE).mode & 0o077, 0, 'meter file is private');
    const p = await call(port, 'GET', '/api/device/playbook', en.token);
    assert.equal(p.code, 200); assert.equal(p.json.items, 0); assert.ok(p.json.aiNeed.score >= 0);
  } finally { server.close(); }
});
