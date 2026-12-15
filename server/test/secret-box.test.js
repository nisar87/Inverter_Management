'use strict';
const test = require('node:test');
const assert = require('node:assert');
const fs = require('fs'), os = require('os'), path = require('path');
const { createSecretBox } = require('../secret-box');
const { create } = require('../server');

const box = () => createSecretBox({ file: path.join(fs.mkdtempSync(path.join(os.tmpdir(), 'sb-')), 'isetting-pass') });

test('saves privately, reports only that it exists, and can be removed', () => {
  const b = box();
  assert.deepEqual(b.status(), { saved: false });
  assert.equal(b.save('s3cret!x').ok, true);
  assert.deepEqual(b.status(), { saved: true });
  assert.equal(b.read(), 's3cret!x');
  assert.equal(JSON.stringify(b.status()).includes('s3cret'), false);
  b.clear(); assert.deepEqual(b.status(), { saved: false }); assert.equal(b.read(), null);
});

test('refuses empty, too long, and multi-line values', () => {
  const b = box();
  for (const v of ['', 'x'.repeat(65), 'a\nb', 7, null, undefined]) assert.equal(b.save(v).ok, false);
  assert.deepEqual(b.status(), { saved: false });
});

test('the file is mode 600', () => {
  const file = path.join(fs.mkdtempSync(path.join(os.tmpdir(), 'sb-')), 'p');
  createSecretBox({ file }).save('abc');
  assert.equal((fs.statSync(file).mode & 0o777).toString(8), '600');
});

// Over HTTP: owner session saves it, nobody else can, and the value never comes back.
const http = require('node:http');
const { hashPasscode } = require('../auth');
const { Authority } = require('../authority');
function call(port, method, url, headers, body) {
  return new Promise((ok, fail) => {
    const r = http.request({ port, host: '127.0.0.1', method, path: url, headers: headers || {} },
      (res) => { let t = ''; res.on('data', (c) => (t += c)); res.on('end', () => ok({ code: res.statusCode, text: t, json: t ? JSON.parse(t) : null })); });
    r.on('error', fail); r.end(body ? JSON.stringify(body) : undefined);
  });
}
test('route: only the owner session can save; value is never returned', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'sbr-'));
  const file = path.join(dir, 'isetting-pass');
  const authority = new Authority({ file: path.join(dir, 'a.jsonl') });
  const en = authority.enroll('phone-test-0001', 'Test phone');
  const { server } = create({ apiKey: 'x', passcodeHash: hashPasscode('owner-pass-1'), authority, secretBox: createSecretBox({ file }), idBox: createSecretBox({ file: path.join(dir, 'isetting-id') }) });
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  const port = server.address().port;
  try {
    assert.equal((await call(port, 'GET', '/api/owner/isetting-password')).code, 401);
    assert.equal((await call(port, 'POST', '/api/owner/isetting-password', {}, { password: 'zzz' })).code, 401);
    const ro = (await call(port, 'POST', '/api/device/web-session', { 'x-device-token': en.token })).json.token;
    assert.equal((await call(port, 'GET', '/api/owner/isetting-password', { authorization: 'Bearer ' + ro })).code, 401);
    assert.equal((await call(port, 'POST', '/api/owner/isetting-password', { authorization: 'Bearer ' + ro }, { password: 'zzz' })).code, 401);
    assert.equal(fs.existsSync(file), false);
    const tok = (await call(port, 'POST', '/api/login', {}, { passcode: 'owner-pass-1' })).json.token;
    const h = { authorization: 'Bearer ' + tok };
    assert.deepEqual((await call(port, 'GET', '/api/owner/isetting-password', h)).json, { saved: false });
    const sv = await call(port, 'POST', '/api/owner/isetting-password', h, { password: 'hunter-77' });
    assert.equal(sv.code, 200); assert.equal(sv.text.includes('hunter'), false);
    const st = await call(port, 'GET', '/api/owner/isetting-password', h);
    assert.deepEqual(st.json, { saved: true }); assert.equal(st.text.includes('hunter'), false);
    assert.equal(fs.readFileSync(file, 'utf8').trim(), 'hunter-77');
    assert.equal((await call(port, 'POST', '/api/owner/isetting-password', h, { password: '' })).code, 400);
    assert.deepEqual((await call(port, 'POST', '/api/owner/isetting-password', h, { clear: true })).json, { ok: true, saved: false });
    assert.equal(fs.existsSync(file), false);
    assert.equal((await call(port, 'GET', '/api/owner/isetting-id')).code, 401);
    assert.equal((await call(port, 'POST', '/api/owner/isetting-id', h, { deviceId: ' ABC123 ' })).code, 200);
    assert.equal(fs.readFileSync(path.join(dir, 'isetting-id'), 'utf8').trim(), 'ABC123');
    const gi = await call(port, 'GET', '/api/owner/isetting-id', h);
    assert.deepEqual(gi.json, { saved: true }); assert.equal(gi.text.includes('ABC'), false);
  } finally { server.close(); }
});
