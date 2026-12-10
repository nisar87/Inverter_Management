'use strict';
// Audit items 2-3: the DOCUMENTED deployment, end to end, with the real server process: the systemd unit's settings, the private
// configuration file, `vault.js init`, the controlling phone receiving the sealed vault; then a complete loss of the host and a
// rebuild from the vault alone — every credential back, the SAME logical installation id, a NEW TLS key and a FRESH authority.
const test = require('node:test');
const assert = require('node:assert');
const fs = require('fs');
const os = require('os');
const path = require('path');
const https = require('https');
const { spawn, spawnSync, execFileSync } = require('child_process');
const envFile = require('../env-file');
const { hashPasscode } = require('../auth');

const SERVER = path.join(__dirname, '..');
const haveOpenssl = spawnSync('openssl', ['version']).status === 0;

/** The unit file's Environment= settings, with its directories moved under [root]. */
function unitEnv(root) {
  const env = {};
  for (const line of fs.readFileSync(path.join(SERVER, 'solar-master.service'), 'utf8').split('\n')) {
    const m = /^Environment=([A-Z_]+)=(.*)$/.exec(line.trim());
    if (m) env[m[1]] = m[2].replace('/var/lib/solar-master', path.join(root, 'var')).replace('/etc/solar-master', path.join(root, 'etc'));
  }
  fs.mkdirSync(path.join(root, 'var'), { recursive: true }); fs.mkdirSync(path.join(root, 'etc'), { recursive: true });
  return env;
}

const children = new Set();
process.on('exit', () => { for (const c of children) try { c.kill('SIGKILL'); } catch (e) { /* gone */ } });
function startServer(env, port) {
  const child = spawn(process.execPath, ['--require', path.join(__dirname, 'fixtures', 'no-network.js'), path.join(SERVER, 'server.js')],
    { env: { PATH: process.env.PATH, ...env, PORT: String(port) }, stdio: ['ignore', 'pipe', 'pipe'] });
  children.add(child); child.on('exit', () => children.delete(child));
  let out = '';
  return new Promise((ok, fail) => {
    const t = setTimeout(() => fail(new Error('server did not start: ' + out)), 20000);
    const seen = (d) => { out += d; if (out.includes('listening')) { clearTimeout(t); ok({ child, out: () => out }); } };
    child.stdout.on('data', seen); child.stderr.on('data', (d) => { out += d; });
    child.on('exit', (c) => { clearTimeout(t); fail(new Error(`server exited ${c}: ${out}`)); });
  });
}
const stop = (s) => new Promise((ok) => { s.child.removeAllListeners('exit'); s.child.on('exit', ok); s.child.kill('SIGTERM'); });

function client(port, ca) {
  return (method, p, body, headers = {}) => new Promise((ok, fail) => {
    const data = body === undefined ? undefined : JSON.stringify(body);
    const r = https.request({ host: '127.0.0.1', port, path: p, method, ca, agent: false, headers: { 'Content-Type': 'application/json', ...headers, ...(data ? { 'Content-Length': Buffer.byteLength(data) } : {}) } }, (res) => {
      let t = ''; res.on('data', (d) => { t += d; }); res.on('end', () => { try { ok({ code: res.statusCode, body: JSON.parse(t || '{}') }); } catch (e) { fail(e); } });
    });
    r.on('error', fail); if (data) r.write(data); r.end();
  });
}

async function enrollController(call) {
  const owner = (await call('POST', '/api/login', { passcode: 'owner-passcode-1' })).body.token;
  const code = (await call('POST', '/api/authority/pair', {}, { Authorization: `Bearer ${owner}` })).body.code;
  const token = (await call('POST', '/api/pair/redeem', { code, deviceId: 'phone-AAAA-0001', name: 'phone' })).body.token;
  const gen = (await call('GET', '/api/device/status', undefined, { 'X-Device-Token': token })).body.generation;
  await call('POST', '/api/device/heartbeat', { generation: gen }, { 'X-Device-Token': token });
  return token;
}

test('documented deployment: unit settings, private configuration, vault init, the controller receives the vault; full host loss restores everything under the same installation', { skip: !haveOpenssl || process.platform === 'win32', timeout: 120000 }, async (t) => {
  t.after(() => { for (const c of children) c.kill('SIGKILL'); });
  const port = 20000 + Math.floor(Math.random() * 20000);
  // --- the original host, set up exactly as MAINTENANCE_SETUP.md §2 says
  const a = fs.mkdtempSync(path.join(os.tmpdir(), 'deploy-a-'));
  const envA = unitEnv(a);
  assert.strictEqual(envA.VAULT_STATE_FILE, path.join(a, 'var', 'vault-state.json'), 'the unit names the documented vault state file');
  const conf = { PASSCODE_HASH: hashPasscode('owner-passcode-1'), TLS_MODE: 'local', HOST_NAMES: '127.0.0.1', SOLAR_API_KEY: 'deploy-vendor-key-001',
    TUYA_DEVICE_ID: 'deploy-tuya-id', TUYA_LOCAL_KEY: '0123456789abcdef', AI_ENABLED: '1', OPENAI_API_KEY: 'deploy-openai-key-001', AI_MODEL: 'model-x',
    AI_INPUT_USD_PER_MTOK: '1', AI_OUTPUT_USD_PER_MTOK: '2' };
  envFile.write(envA.SOLAR_ENV_FILE, conf);
  const printed = execFileSync(process.execPath, [path.join(SERVER, 'vault.js'), 'init'], { encoding: 'utf8', env: { PATH: process.env.PATH, ...envA } });
  const key = /\n {2}([A-Z0-9-]{29,})\n/.exec(printed)[1];
  assert.ok(fs.existsSync(envA.VAULT_STATE_FILE), 'CLI and service use the same vault state location');
  const s1 = await startServer(envA, port);
  const ca1 = fs.readFileSync(path.join(envA.TLS_DIR, 'host-cert.pem'));
  const call1 = client(port, ca1);
  const hello1 = (await call1('GET', '/api/hello')).body;
  const phone = await enrollController(call1);
  const got = await call1('GET', '/api/device/vault', undefined, { 'X-Device-Token': phone });
  assert.strictEqual(got.code, 200, JSON.stringify(got.body));
  assert.strictEqual(got.body.installation, 'inst-' + hello1.installation);
  for (const v of [conf.SOLAR_API_KEY, conf.OPENAI_API_KEY, conf.TUYA_LOCAL_KEY]) assert.ok(!JSON.stringify(got.body).includes(v), 'ciphertext only');
  await stop(s1);

  // --- the host is lost; a new one is built from the vault file (downloaded from Drive) and the vault key
  const b = fs.mkdtempSync(path.join(os.tmpdir(), 'deploy-b-'));
  const envB = unitEnv(b);
  fs.writeFileSync(path.join(b, 'vault.smv'), got.body.vault);
  const r = spawnSync(process.execPath, [path.join(SERVER, 'vault.js'), 'open', path.join(b, 'vault.smv'), envB.SOLAR_ENV_FILE],
    { input: key, encoding: 'utf8', env: { PATH: process.env.PATH, ...envB } });
  assert.strictEqual(r.status, 0, r.stderr);
  for (const v of [conf.SOLAR_API_KEY, conf.OPENAI_API_KEY]) assert.ok(!r.stdout.includes(v));
  const restored = {}; envFile.load(envB.SOLAR_ENV_FILE, restored);
  assert.deepStrictEqual(restored, conf, 'every credential, OpenAI included, without typing any of them');
  assert.strictEqual(fs.readFileSync(path.join(envB.TLS_DIR, 'installation-id'), 'utf8').trim(), hello1.installation);
  execFileSync(process.execPath, [path.join(SERVER, 'vault.js'), 'init'], { encoding: 'utf8', env: { PATH: process.env.PATH, ...envB } });
  const s2 = await startServer(envB, port + 1);
  const ca2 = fs.readFileSync(path.join(envB.TLS_DIR, 'host-cert.pem'));
  const call2 = client(port + 1, ca2);
  const hello2 = (await call2('GET', '/api/hello')).body;
  assert.strictEqual(hello2.installation, hello1.installation, 'the same logical installation: archives and knowledge stay recoverable');
  assert.notStrictEqual(hello2.pin, hello1.pin, 'a new TLS key');
  assert.strictEqual((await call2('GET', '/api/device/status', undefined, { 'X-Device-Token': phone })).code, 401, 'no authority was restored');
  const phone2 = await enrollController(call2);
  const creds = await call2('GET', '/api/device/vendor/credentials', undefined, { 'X-Device-Token': phone2 });
  assert.strictEqual(creds.body.inverterKey, conf.SOLAR_API_KEY, 'the re-enrolled phone receives the restored credentials');
  const v2 = await call2('GET', '/api/device/vault', undefined, { 'X-Device-Token': phone2 });
  assert.strictEqual(v2.body.installation, got.body.installation); assert.ok(v2.body.seq > got.body.seq, 'its vault is newer than the old one');
  await stop(s2);
  // A second restore into a TLS directory of another installation is refused (no silent identity change).
  const other = fs.mkdtempSync(path.join(os.tmpdir(), 'deploy-c-'));
  fs.writeFileSync(path.join(other, 'installation-id'), 'f'.repeat(32));
  const bad = spawnSync(process.execPath, [path.join(SERVER, 'vault.js'), 'open', path.join(b, 'vault.smv'), path.join(other, 'x.env'), '--tls-dir', other], { input: key, encoding: 'utf8' });
  assert.notStrictEqual(bad.status, 0); assert.ok(!fs.existsSync(path.join(other, 'x.env')));
});
