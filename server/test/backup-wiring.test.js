'use strict';
// Backup glue: off by default; the vault key opens only from this machine; a wrong key is refused; status never shows secrets.
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const http = require('node:http');
const { create } = require('../server');
const { Authority } = require('../authority');
const { buildBackup, isLoopback } = require('../backup-wiring');
const { newKeys } = require('../vault');

function call(port, method, url, body, headers = {}) {
  return new Promise((ok, fail) => {
    const data = body ? JSON.stringify(body) : null;
    const r = http.request({ port, host: '127.0.0.1', method, path: url, headers: { ...headers, ...(data ? { 'content-type': 'application/json', 'content-length': Buffer.byteLength(data) } : {}) } },
      (res) => { let t = ''; res.on('data', (c) => (t += c)); res.on('end', () => ok({ code: res.statusCode, text: t })); });
    r.on('error', fail); if (data) r.write(data); r.end();
  });
}

test('backup is off unless BACKUP_ENABLED=1', () => {
  assert.equal(buildBackup({}, { vaultStateFile: '/nope', createUploader: () => null }), null);
  assert.equal(buildBackup({ BACKUP_ENABLED: '0' }, { vaultStateFile: '/nope', createUploader: () => null }), null);
});

test('isLoopback accepts only local addresses', () => {
  assert.ok(isLoopback('127.0.0.1')); assert.ok(isLoopback('::1')); assert.ok(isLoopback('::ffff:127.0.0.1'));
  assert.ok(!isLoopback('8.8.8.8')); assert.ok(!isLoopback('')); assert.ok(!isLoopback(undefined));
});

test('unlock: right key opens, wrong key refused, status has no secrets, server route works from loopback', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'bkwire-'));
  const k = newKeys(100000);
  const vaultFile = path.join(dir, 'vault.json');
  fs.writeFileSync(vaultFile, JSON.stringify({ v: 2, ...k.wrap }), { mode: 0o600 });
  const backup = buildBackup({ BACKUP_ENABLED: '1', BACKUP_DIR: dir, BACKUP_FILES: 'a.txt' }, { installation: 'inst-test', vaultStateFile: vaultFile, createUploader: () => ({}) });
  assert.ok(backup);
  assert.equal(backup.unlocked(), false);
  assert.equal(backup.unlock('wrong-key'), false);
  assert.equal(backup.unlocked(), false);
  const authority = new Authority({ file: path.join(dir, 'a.jsonl') });
  const { server } = create({ apiKey: 'x', passcodeHash: 'x', authority, backup });
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  const port = server.address().port;
  try {
    assert.equal((await call(port, 'POST', '/local/backup-unlock', { recovery: 'wrong' })).code, 403);
    assert.equal((await call(port, 'POST', '/local/backup-unlock', { recovery: k.recovery }, { 'x-forwarded-for': '1.2.3.4' })).code, 404, 'proxied request refused');
    const ok = await call(port, 'POST', '/local/backup-unlock', { recovery: k.recovery });
    assert.equal(ok.code, 200); assert.equal(backup.unlocked(), true);
    const s = JSON.stringify(backup.status());
    assert.ok(!s.includes(k.recovery));
    backup.lock(); assert.equal(backup.unlocked(), false);
  } finally { server.close(); }
});

test('without backup configured, the unlock route does not exist', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'bkwire2-'));
  const authority = new Authority({ file: path.join(dir, 'a.jsonl') });
  const { server } = create({ apiKey: 'x', passcodeHash: 'x', authority });
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  try { assert.equal((await call(server.address().port, 'POST', '/local/backup-unlock', { recovery: 'x' })).code, 404); } finally { server.close(); }
});
