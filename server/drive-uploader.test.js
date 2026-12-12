'use strict';
const test = require('node:test');
const assert = require('node:assert');
const fs = require('fs');
const os = require('os');
const path = require('path');
const crypto = require('crypto');
const D = require('./drive-uploader');

const CREDS = { clientId: 'fake-client-id', clientSecret: 'fake-client-secret' };
const BUNDLE = '{"v":1,"kind":"solar-master-backup-bundle","data":"fake"}';
const hex = (alg, s) => crypto.createHash(alg).update(s).digest('hex');
const reply = (status, body, headers = {}) => ({ ok: status < 300, status, json: async () => body, headers: { get: (k) => headers[k.toLowerCase()] || null } });
const tmp = () => path.join(fs.mkdtempSync(path.join(os.tmpdir(), 'drive-')), 'token.json');

/** A small fake Google: oauth + drive. opts tweak behaviour. */
function fakeGoogle(opts = {}) {
  const g = { n: 0, files: [], calls: [], polls: 0, deleted: [] };
  g.fetch = async (url, o = {}) => {
    g.calls.push({ url, o });
    if (opts.down) throw new Error('offline');
    const body = typeof o.body === 'string' && !url.includes('upload') ? o.body : '';
    if (url.endsWith('/device/code')) return reply(200, { device_code: 'dev-code', user_code: 'ABCD-EFGH', verification_url: 'https://www.google.com/device', expires_in: 600, interval: 1 });
    if (url.endsWith('/token')) {
      if (body.includes('device_code')) { g.polls++; return opts.poll ? opts.poll(g.polls) : reply(200, { refresh_token: 'fake-refresh' }); }
      return opts.refresh ? opts.refresh() : reply(200, { access_token: 'fake-access' });
    }
    if (o.headers.authorization !== 'Bearer fake-access') return reply(401, {});
    if (url.includes('/drive/v3/files?') && (o.method || 'GET') === 'GET' && url.includes('mimeType')) return reply(200, { files: g.folder ? [{ id: 'folder1' }] : [] });
    if (url.includes('/drive/v3/files?fields=id') && o.method === 'POST') { g.folder = true; return reply(200, { id: 'folder1' }); }
    if (url.includes('uploadType=resumable')) { g.meta = JSON.parse(o.body); return reply(200, {}, { location: 'https://upload.example/session1' }); }
    if (url === 'https://upload.example/session1') {
      if (opts.quota) return reply(403, { error: { errors: [{ reason: 'storageQuotaExceeded' }] } });
      const b = Buffer.from(o.body); const id = `f${++g.n}`;
      g.files.push({ id, size: String(opts.wrongSize ? b.length - 1 : b.length), md5Checksum: hex('md5', b), createdTime: String(1000 + g.n) });
      return reply(200, { id });
    }
    if (o.method === 'DELETE') { g.deleted.push(url.split('/').pop()); g.files = g.files.filter((f) => f.id !== url.split('/').pop()); return reply(204, {}); }
    if (url.includes('fields=id,size,md5Checksum')) return reply(200, g.files.find((f) => url.includes(`/${f.id}?`)));
    if (url.includes('appProperties')) return reply(200, { files: [...g.files].reverse() });
    return reply(404, {});
  };
  return g;
}

const make = (g, extra = {}) => D.createUploader({ ...CREDS, tokenFile: extra.tokenFile, folderName: 'solar-test', fetchImpl: g.fetch, ...extra });
const signedIn = () => { const f = tmp(); D.saveToken(f, 'fake-refresh'); return f; };
const meta = (b = BUNDLE) => ({ seq: 1, sha256: hex('sha256', b) });

test('device flow asks only for the drive.file scope and returns code and url', async () => {
  const g = fakeGoogle();
  const flow = await D.startDeviceFlow({ ...CREDS, fetchImpl: g.fetch });
  assert.strictEqual(flow.userCode, 'ABCD-EFGH');
  assert.strictEqual(flow.verificationUrl, 'https://www.google.com/device');
  assert.match(g.calls[0].o.body, /scope=https%3A%2F%2Fwww.googleapis.com%2Fauth%2Fdrive.file$/);
});

test('polling waits through pending and slow_down, then returns the refresh token', async () => {
  const g = fakeGoogle({ poll: (n) => (n === 1 ? reply(428, { error: 'authorization_pending' }) : n === 2 ? reply(400, { error: 'slow_down' }) : reply(200, { refresh_token: 'fake-refresh' })) });
  const flow = await D.startDeviceFlow({ ...CREDS, fetchImpl: g.fetch });
  const waits = [];
  const r = await D.pollDeviceFlow({ ...CREDS, flow, fetchImpl: g.fetch, sleep: async (ms) => waits.push(ms) });
  assert.strictEqual(r.refreshToken, 'fake-refresh');
  assert.deepStrictEqual(waits, [1000, 1000, 6000]);
});

test('polling reports denied and expired', async () => {
  for (const [err, code] of [['access_denied', 'denied'], ['expired_token', 'expired']]) {
    const g = fakeGoogle({ poll: () => reply(400, { error: err }) });
    const flow = await D.startDeviceFlow({ ...CREDS, fetchImpl: g.fetch });
    await assert.rejects(D.pollDeviceFlow({ ...CREDS, flow, fetchImpl: g.fetch, sleep: async () => {} }), { code });
  }
  const g = fakeGoogle();
  const flow = await D.startDeviceFlow({ ...CREDS, fetchImpl: g.fetch });
  await assert.rejects(D.pollDeviceFlow({ ...CREDS, flow, fetchImpl: g.fetch, sleep: async () => {}, now: () => flow.expiresAt + 1 }), { code: 'expired' });
});

test('token file holds only the refresh token, mode 0600', () => {
  const f = tmp(); D.saveToken(f, 'fake-refresh');
  assert.strictEqual(fs.statSync(f).mode & 0o777, 0o600);
  assert.deepStrictEqual(JSON.parse(fs.readFileSync(f, 'utf8')), { refreshToken: 'fake-refresh' });
  assert.strictEqual(D.loadToken(f), 'fake-refresh');
  assert.throws(() => D.loadToken(`${f}.missing`), { code: 'not_signed_in' });
});

test('refreshAccessToken works, and a revoked token means not_signed_in', async () => {
  assert.strictEqual(await D.refreshAccessToken({ ...CREDS, refreshToken: 'fake-refresh', fetchImpl: fakeGoogle().fetch }), 'fake-access');
  const g = fakeGoogle({ refresh: () => reply(400, { error: 'invalid_grant' }) });
  await assert.rejects(D.refreshAccessToken({ ...CREDS, refreshToken: 'fake-refresh', fetchImpl: g.fetch }), { code: 'not_signed_in' });
});

test('uploads into the app folder and returns ok only after size and md5 match', async () => {
  const g = fakeGoogle();
  const r = await make(g, { tokenFile: signedIn() })(BUNDLE, meta());
  assert.deepStrictEqual(r, { ok: true, sha256: hex('sha256', BUNDLE) });
  assert.strictEqual(g.files.length, 1);
  assert.deepStrictEqual(g.meta.parents, ['folder1']);
  assert.strictEqual(g.meta.appProperties.solarMaster, 'backup-bundle');
});

test('a size or md5 mismatch is an error, not ok', async () => {
  await assert.rejects(make(fakeGoogle({ wrongSize: true }), { tokenFile: signedIn() })(BUNDLE, meta()), { code: 'mismatch' });
  const g = fakeGoogle(); const orig = g.fetch;
  g.fetch = async (u, o) => { const r = await orig(u, o); return u.includes('fields=id,size,md5Checksum') ? reply(200, { ...(await r.json()), md5Checksum: 'f'.repeat(32) }) : r; };
  await assert.rejects(make(g, { tokenFile: signedIn() })(BUNDLE, meta()), { code: 'mismatch' });
});

test('refuses anything that is not a sealed bundle, before any request', async () => {
  const g = fakeGoogle();
  for (const text of ['plain text', '{"a":1}', '{"v":1,"kind":"other"}']) {
    await assert.rejects(make(g, { tokenFile: signedIn() })(text, meta(text)), { code: 'not_sealed' });
  }
  assert.strictEqual(g.calls.length, 0);
});

test('error codes: not signed in, quota, network', async () => {
  await assert.rejects(make(fakeGoogle(), { tokenFile: tmp() })(BUNDLE, meta()), { code: 'not_signed_in' });
  await assert.rejects(make(fakeGoogle({ quota: true }), { tokenFile: signedIn() })(BUNDLE, meta()), { code: 'quota' });
  await assert.rejects(make(fakeGoogle({ down: true }), { tokenFile: signedIn() })(BUNDLE, meta()), { code: 'network' });
});

test('keeps the newest N bundles and deletes only older tagged files', async () => {
  const g = fakeGoogle();
  const up = make(g, { tokenFile: signedIn(), keep: 3 });
  for (let i = 1; i <= 5; i++) await up(BUNDLE, { seq: i, sha256: hex('sha256', BUNDLE) });
  assert.deepStrictEqual(g.files.map((f) => f.id), ['f3', 'f4', 'f5']);
  assert.deepStrictEqual(g.deleted, ['f1', 'f2']);
  const list = g.calls.find((c) => c.url.includes('appProperties')).url;
  assert.match(decodeURIComponent(list), /solarMaster/);
});

test('works as the runBackup plug-in contract and no message leaks secrets', async () => {
  const g = fakeGoogle({ quota: true });
  try { await make(g, { tokenFile: signedIn() })(BUNDLE, meta()); assert.fail('should throw'); } catch (e) {
    for (const s of ['fake-access', 'fake-refresh', 'fake-client-secret']) assert.ok(!e.message.includes(s));
  }
});
