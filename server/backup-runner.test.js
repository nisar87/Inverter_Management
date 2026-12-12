'use strict';
const test = require('node:test');
const assert = require('node:assert');
const fs = require('fs');
const os = require('os');
const path = require('path');
const crypto = require('crypto');
const { createBackupRunner, restoreCheck } = require('./backup-runner');
const { newKeys } = require('./vault');

const INST = 'inst-' + 'a'.repeat(32);
function setup(extra = {}) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'bkrun-'));
  const keys = newKeys(100000);
  fs.writeFileSync(path.join(dir, 'config.jsonl'), '{"a":1}\n');
  fs.writeFileSync(path.join(dir, 'vault.json'), JSON.stringify(keys.wrap));
  const clock = { t: 1_700_000_000_000 };
  const calls = [];
  let uploadResult = (b, m) => ({ ok: true, sha256: m.sha256 });
  const uploader = async (b, m) => { calls.push(m); return uploadResult(b, m); };
  const opts = { enabled: true, now: () => clock.t, stateFile: path.join(dir, 'state.json'), files: { config: path.join(dir, 'config.jsonl') },
    vaultStateFile: path.join(dir, 'vault.json'), getDataKey: () => keys.dataKey, installation: INST, uploader, logger: { log() {} }, ...extra };
  return { dir, keys, clock, calls, opts, runner: () => createBackupRunner(opts), setUpload: (f) => { uploadResult = f; } };
}

test('disabled by default', async () => {
  const s = setup({ enabled: undefined });
  const r = createBackupRunner(s.opts);
  assert.equal(await r.tick(), 'disabled');
  assert.equal(r.status().state, 'disabled');
  assert.equal(s.calls.length, 0);
});

test('due on first run, then ok until the interval passes', async () => {
  const s = setup(); const r = s.runner();
  assert.equal(r.status().state, 'due');
  assert.equal(await r.tick(), 'completed');
  assert.equal(r.status().state, 'ok');
  assert.equal(r.status().lastSuccessAt, s.clock.t);
  assert.equal(await r.tick(), 'not_due');
  s.clock.t += 24 * 3600 * 1000;
  assert.equal(r.status().state, 'due');
  assert.equal(await r.tick(), 'completed');
  assert.equal(s.calls.length, 2);
  assert.equal((fs.statSync(s.opts.stateFile).mode & 0o777), 0o600);
});

test('failure retries after retryMs, then success clears the error', async () => {
  const s = setup(); const r = s.runner();
  s.setUpload(() => ({ ok: false }));
  assert.equal(await r.tick(), 'failed');
  const st = r.status();
  assert.equal(st.state, 'failing'); assert.equal(st.lastSuccessAt, null); assert.equal(st.nextDueAt, s.clock.t + 3600000);
  s.clock.t += 1000;
  assert.equal(await r.tick(), 'not_due');
  s.clock.t += 3600000;
  s.setUpload((b, m) => ({ ok: true, sha256: m.sha256 }));
  assert.equal(await r.tick(), 'completed');
  assert.equal(r.status().state, 'ok'); assert.equal(r.status().lastError, null);
});

test('a mismatching uploader hash or no uploader is never a success', async () => {
  const s = setup(); let r = s.runner();
  s.setUpload(() => ({ ok: true, sha256: 'x' }));
  assert.equal(await r.tick(), 'failed');
  const s2 = setup({ uploader: null });
  assert.equal(await createBackupRunner(s2.opts).tick(), 'failed');
  assert.equal(createBackupRunner(s2.opts).status().lastSuccessAt, null);
});

test('overlap guard: second tick while running does nothing', async () => {
  const s = setup(); const r = s.runner();
  let release; s.setUpload((b, m) => new Promise((res) => { release = () => res({ ok: true, sha256: m.sha256 }); }));
  const p1 = r.tick();
  assert.equal(await r.tick(), 'busy');
  await new Promise((x) => setImmediate(x));
  release();
  assert.equal(await p1, 'completed');
  assert.equal(s.calls.length, 1);
});

test('locked key: reports locked, no attempt, no error recorded', async () => {
  const s = setup({ getDataKey: () => null }); const r = createBackupRunner(s.opts);
  assert.equal(await r.tick(), 'locked');
  assert.equal(await r.tick(), 'locked');
  assert.equal(r.status().state, 'locked');
  assert.equal(r.status().lastError, null);
  assert.equal(s.calls.length, 0);
  assert.equal(fs.existsSync(s.opts.stateFile), false);
});

test('state persists across a restart', async () => {
  const s = setup(); await s.runner().tick();
  const again = s.runner();
  assert.equal(again.status().state, 'ok');
  assert.equal(await again.tick(), 'not_due');
  assert.equal(s.calls.length, 1);
});

test('error text is secret free', async () => {
  const secret = 'S3cr3tTokenValue' + 'x'.repeat(30);
  const s = setup(); s.setUpload(() => { throw new Error('token ' + secret); });
  const r = s.runner(); await r.tick();
  assert.ok(!JSON.stringify(r.status()).includes(secret));
  assert.ok(!fs.readFileSync(s.opts.stateFile, 'utf8').includes(secret));
  const s2 = setup({ files: { config: '/nonexistent/' + secret + '.jsonl' } });
  const r2 = createBackupRunner(s2.opts); await r2.tick();
  assert.ok(!r2.status().lastError.includes(secret));
});

test('restoreCheck verifies a bundle and writes nothing', async () => {
  const s = setup(); let bundle;
  s.setUpload((b, m) => { bundle = b; return { ok: true, sha256: m.sha256 }; });
  await s.runner().tick();
  const before = fs.readdirSync(s.dir).sort();
  assert.equal(restoreCheck({ bundleText: bundle, key: { dataKey: s.keys.dataKey }, installation: INST }).ok, true);
  assert.equal(restoreCheck({ bundleText: bundle, key: { recovery: s.keys.recovery }, installation: INST }).ok, true);
  assert.equal(restoreCheck({ bundleText: bundle, key: { dataKey: crypto.randomBytes(32) }, installation: INST }).ok, false);
  assert.equal(restoreCheck({ bundleText: bundle.slice(0, -5), key: { dataKey: s.keys.dataKey }, installation: INST }).ok, false);
  assert.deepEqual(fs.readdirSync(s.dir).sort(), before);
});
