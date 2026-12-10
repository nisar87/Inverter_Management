'use strict';
// M05/M06/M08: server runtime configuration and the credential recovery vault.
const test = require('node:test');
const assert = require('node:assert');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { execFileSync, spawnSync } = require('child_process');
const envFile = require('../env-file');
const vault = require('../vault');

const tmp = () => fs.mkdtempSync(path.join(os.tmpdir(), 'sm-maint-'));
const FAKE = { SOLAR_API_KEY: 'vendor-key-for-tests-0001', TUYA_DEVICE_ID: 'tuya-id-for-tests', TUYA_LOCAL_KEY: '0123456789abcdef',
  PASSCODE_HASH: 'scrypt$salt$hash', OPENAI_API_KEY: 'openai-key-for-tests', AI_ENABLED: '1', AI_MODEL: 'model-x' };

test('the configuration file is refused unless only its owner can read it', { skip: process.platform === 'win32' }, () => {
  const d = tmp(); const f = path.join(d, 'server.env');
  envFile.write(f, FAKE);
  assert.strictEqual(fs.statSync(f).mode & 0o777, 0o600);
  const env = {}; envFile.load(f, env);
  assert.strictEqual(env.SOLAR_API_KEY, FAKE.SOLAR_API_KEY);
  fs.chmodSync(f, 0o644);
  assert.throws(() => envFile.load(f, {}), /chmod 600/);
});

test('existing environment wins, unknown and non-OpenAI providers are refused, errors never contain values', () => {
  const d = tmp(); const f = path.join(d, 'server.env');
  envFile.write(f, { SOLAR_API_KEY: 'from-file-value' });
  const env = { SOLAR_API_KEY: 'from-env' }; envFile.load(f, env);
  assert.strictEqual(env.SOLAR_API_KEY, 'from-env');
  assert.throws(() => envFile.parse('GEMINI_API_KEY=secret-gemini-value'), (e) => /OpenAI is the only AI provider/.test(e.message) && !/secret-gemini-value/.test(e.message));
  assert.throws(() => envFile.parse('SOMETHING_ELSE=abc'), /unknown setting/);
  assert.throws(() => envFile.parse('not a setting line with secret-zz'), (e) => !/secret-zz/.test(e.message));
});

test('the server refuses to start with a world-readable configuration file', { skip: process.platform === 'win32' }, () => {
  const d = tmp(); const f = path.join(d, 'server.env');
  envFile.write(f, { PASSCODE_HASH: 'x' }); fs.chmodSync(f, 0o640);
  const r = spawnSync(process.execPath, [path.join(__dirname, '..', 'server.js')], { env: { SOLAR_ENV_FILE: f, PATH: process.env.PATH }, encoding: 'utf8', timeout: 10000 });
  assert.notStrictEqual(r.status, 0);
  assert.match(r.stderr, /Configuration file refused/);
});

test('vault round trip; a wrong key or an altered byte opens nothing', () => {
  const key = vault.newRecoveryKey();
  assert.ok(vault.normalize(vault.format(key).toLowerCase()));
  const sealed = vault.seal(vault.fromServerSettings(FAKE), key, { iterations: 100000 });
  for (const v of Object.values(FAKE).filter((x) => x.length > 6)) assert.ok(!sealed.includes(v), 'no value in clear');
  assert.deepStrictEqual(vault.toServerSettings(vault.open(sealed, key)), FAKE);
  assert.strictEqual(vault.open(sealed, vault.newRecoveryKey()), null);
  const o = JSON.parse(sealed); const data = Buffer.from(o.data, 'base64'); data[3] ^= 1; o.data = data.toString('base64');
  assert.strictEqual(vault.open(JSON.stringify(o), key), null);
});

test('a vault never carries or restores authority, device credentials, commands or commissioning', () => {
  const key = vault.newRecoveryKey();
  assert.throws(() => vault.seal({ v: 1, deviceToken: 'x' }, key), /never carries/);
  assert.throws(() => vault.seal({ v: 1, server: {}, authority: {} }, key), /never carries/);
  // Only allowlisted settings come back out, whatever a vault holds.
  const s = vault.toServerSettings({ v: 1, server: { SOLAR_API_KEY: 'k', AUTHORITY_FILE: '/x', controllerId: 'y' }, inverterKey: 'ignored-when-server-has-one' });
  assert.deepStrictEqual(s, { SOLAR_API_KEY: 'k' });
});

test('a vault made on the phone restores the server credentials (shared format)', () => {
  const key = vault.newRecoveryKey();
  const phone = vault.seal({ v: 1, source: 'phone', inverterKey: 'phone-vendor-key', tuya: { id: 'tid', key: 'tkey-16-chars-xx' }, serverUrl: 'https://h:8443' }, key, { iterations: 100000 });
  assert.deepStrictEqual(vault.toServerSettings(vault.open(phone, key)), { SOLAR_API_KEY: 'phone-vendor-key', TUYA_DEVICE_ID: 'tid', TUYA_LOCAL_KEY: 'tkey-16-chars-xx' });
});

test('server recovery: seal on the old host, open on a new host, start-up reads the restored file', { skip: process.platform === 'win32' }, () => {
  const d = tmp(); const src = path.join(d, 'old.env'); const out = path.join(d, 'vault.smv'); const restored = path.join(d, 'new.env');
  envFile.write(src, FAKE);
  const cli = path.join(__dirname, '..', 'vault.js');
  const printed = execFileSync(process.execPath, [cli, 'seal', src, out], { encoding: 'utf8' });
  for (const v of Object.values(FAKE).filter((x) => x.length > 6)) assert.ok(!printed.includes(v), 'seal never prints a credential');
  const key = /\n {2}([A-Z0-9-]{29,})\n/.exec(printed)[1];
  const r = spawnSync(process.execPath, [cli, 'open', out, restored], { input: key, encoding: 'utf8' });
  assert.strictEqual(r.status, 0, r.stderr);
  for (const v of Object.values(FAKE).filter((x) => x.length > 6)) assert.ok(!r.stdout.includes(v));
  assert.strictEqual(fs.statSync(restored).mode & 0o777, 0o600);
  const env = {}; envFile.load(restored, env);
  assert.deepStrictEqual(env, FAKE);
  const bad = spawnSync(process.execPath, [cli, 'open', out, path.join(d, 'x.env')], { input: vault.newRecoveryKey(), encoding: 'utf8' });
  assert.notStrictEqual(bad.status, 0); assert.ok(!fs.existsSync(path.join(d, 'x.env')));
});

test('fixed vector the phone implementation must open (shared with CredentialVaultTest)', () => {
  const v = fs.readFileSync(path.join(__dirname, 'fixtures', 'vault-vector.json'), 'utf8');
  const c = vault.open(v, 'ABCD-EFGH-JKLM-NPQR-STUV-WXYZ-23');
  assert.deepStrictEqual(c, { v: 1, source: 'vector', inverterKey: 'vector-inverter-key', tuya: { id: 'vector-tuya-id', key: 'vector-tuya-key0' } });
});
