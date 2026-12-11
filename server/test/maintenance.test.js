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

test('existing environment wins, unknown and unsupported providers are refused, errors never contain values', () => {
  const d = tmp(); const f = path.join(d, 'server.env');
  envFile.write(f, { SOLAR_API_KEY: 'from-file-value' });
  const env = { SOLAR_API_KEY: 'from-env' }; envFile.load(f, env);
  assert.strictEqual(env.SOLAR_API_KEY, 'from-env');
  assert.throws(() => envFile.parse('GEMINI_API_KEY=secret-gemini-value'), (e) => /only OpenAI and Claude are supported/.test(e.message) && !/secret-gemini-value/.test(e.message));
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

const INST = 'inst-' + 'a'.repeat(32);

test('vault round trip; a wrong key, an altered byte, or a relabelled installation or sequence opens nothing', () => {
  const k = vault.newKeys(100000);
  assert.ok(vault.normalize(vault.format(k.recovery).toLowerCase()));
  const sealed = vault.seal(vault.fromServerSettings(FAKE), k.dataKey, k.wrap, { installation: INST, seq: 5 });
  for (const v of Object.values(FAKE).filter((x) => x.length > 6)) assert.ok(!sealed.includes(v), 'no value in clear');
  const o = vault.open(sealed, k.recovery);
  assert.deepStrictEqual(vault.toServerSettings(o.contents), FAKE); assert.strictEqual(o.installation, INST); assert.strictEqual(o.seq, 5);
  assert.strictEqual(vault.open(sealed, vault.newRecoveryKey()), null);
  const alter = (f) => { const x = JSON.parse(sealed); f(x); return JSON.stringify(x); };
  assert.strictEqual(vault.open(alter((x) => { const d = Buffer.from(x.data, 'base64'); d[3] ^= 1; x.data = d.toString('base64'); }), k.recovery), null);
  assert.strictEqual(vault.open(alter((x) => { x.installation = 'inst-' + 'b'.repeat(32); }), k.recovery), null, 'bound to its installation');
  assert.strictEqual(vault.open(alter((x) => { x.seq = 99; }), k.recovery), null, 'its sequence cannot be raised');
  assert.throws(() => vault.seal({ v: 2 }, k.dataKey, k.wrap, { installation: 'anything', seq: 1 }), /authenticated installation/);
});

test('a vault never carries or restores authority, device credentials, commands or commissioning', () => {
  const k = vault.newKeys(100000);
  assert.throws(() => vault.seal({ v: 2, deviceToken: 'x' }, k.dataKey, k.wrap, { installation: INST, seq: 1 }), /never carries/);
  assert.throws(() => vault.seal({ v: 2, server: {}, authority: {} }, k.dataKey, k.wrap, { installation: INST, seq: 1 }), /never carries/);
  assert.deepStrictEqual(vault.toServerSettings({ v: 2, server: { SOLAR_API_KEY: 'k', AUTHORITY_FILE: '/x', controllerId: 'y' } }), { SOLAR_API_KEY: 'k' });
});

test('the server re-seals only when its configuration changes; sequence numbers only rise, also on a rebuilt server', { skip: process.platform === 'win32' }, () => {
  const d = tmp(); const st = new vault.VaultState(path.join(d, 'vault-state.json'));
  assert.strictEqual(st.refresh(FAKE, INST), null, 'nothing before the owner initialises the vault');
  const key = st.init();
  assert.throws(() => st.init(), /already exists/);
  assert.strictEqual(fs.statSync(path.join(d, 'vault-state.json')).mode & 0o777, 0o600);
  const a = st.refresh(FAKE, INST, 1_765_400_000_000); const b = st.refresh(FAKE, INST, 1_765_400_100_000);
  assert.strictEqual(a.seq, b.seq, 'unchanged configuration: same vault');
  const c = st.refresh({ ...FAKE, OPENAI_API_KEY: 'rotated-openai-key' }, INST, 1_765_400_200_000);
  assert.ok(c.seq > b.seq); assert.strictEqual(vault.toServerSettings(vault.open(c.vault, key).contents).OPENAI_API_KEY, 'rotated-openai-key');
  // An interrupted write leaves a stray temporary file; the state itself is intact and keeps working.
  fs.writeFileSync(path.join(d, 'vault-state.json.tmp-1-deadbeef'), '{"partial');
  assert.strictEqual(st.refresh({ ...FAKE, OPENAI_API_KEY: 'rotated-openai-key' }, INST, 1_765_400_300_000).seq, c.seq);
  // A server rebuilt later starts a new state; its vaults are newer than every old one.
  const st2 = new vault.VaultState(path.join(tmp(), 'vault-state.json')); st2.init();
  assert.ok(st2.refresh(FAKE, INST, 1_765_500_000_000).seq > c.seq);
});

test('only the healthy controller receives the sealed vault; it is ciphertext only', async (t) => {
  const { Authority } = require('../authority'); const { SharedLog } = require('../shared'); const { Pairing } = require('../pairing');
  const { create } = require('../server'); const { hashPasscode } = require('../auth');
  const d = tmp(); let clock = 1_765_400_000_000;
  const authority = new Authority({ file: path.join(d, 'authority.jsonl'), now: () => clock });
  const shared = new SharedLog({ file: path.join(d, 'shared.jsonl'), now: () => clock, generation: () => authority.generation, intentGen: () => authority.intent.gen,
    isController: (id, gen) => id === authority.controllerId && gen === authority.generation && authority.status().controllerHealthy });
  const pairing = new Pairing({ authority, now: () => clock });
  const st = new vault.VaultState(path.join(d, 'vault-state.json')); st.init();
  const current = st.refresh(FAKE, INST, clock);
  const { server } = create({ now: () => clock, passcodeHash: hashPasscode('abcdef'), authority, shared, pairing, publicUrl: 'https://solar.example.net',
    vault: { current: () => current } });
  await new Promise((ok) => server.listen(0, '127.0.0.1', ok));
  t.after(() => { server.closeAllConnections(); server.close(); authority.close(); shared.close(); });
  const base = `http://127.0.0.1:${server.address().port}`;
  const call = async (m, p, body, h = {}) => { const r = await fetch(base + p, { method: m, headers: { 'Content-Type': 'application/json', ...h }, body: body && JSON.stringify(body) }); return { code: r.status, body: await r.json(), text: '' }; };
  const owner = (await call('POST', '/api/login', { passcode: 'abcdef' })).body.token;
  const pair = async (id) => (await call('POST', '/api/pair/redeem', { code: (await call('POST', '/api/authority/pair', {}, { Authorization: `Bearer ${owner}` })).body.code, deviceId: id, name: id })).body.token;
  const master = await pair('phone-AAAA-0001'); const viewer = await pair('phone-BBBB-0002');
  assert.strictEqual((await call('GET', '/api/device/vault', undefined, { 'X-Device-Token': master })).code, 403, 'no heartbeat yet');
  await call('POST', '/api/device/heartbeat', { generation: authority.generation }, { 'X-Device-Token': master });
  const got = await call('GET', '/api/device/vault', undefined, { 'X-Device-Token': master });
  assert.strictEqual(got.code, 200); assert.strictEqual(got.body.installation, INST); assert.strictEqual(got.body.seq, current.seq);
  assert.ok(!JSON.stringify(got.body).includes(FAKE.OPENAI_API_KEY), 'the phone never sees the OpenAI key');
  assert.strictEqual((await call('GET', '/api/device/vault', undefined, { 'X-Device-Token': viewer })).code, 403, 'a viewer gets nothing');
  assert.strictEqual((await call('GET', '/api/device/vault')).code, 401);
});

test('phone and server both replaced: one vault file and one key restore every credential, including OpenAI; no authority', { skip: process.platform === 'win32' }, async () => {
  const d = tmp(); const stateFile = path.join(d, 'vault-state.json'); const restored = path.join(d, 'new.env');
  const cli = path.join(__dirname, '..', 'vault.js');
  const printed = execFileSync(process.execPath, [cli, 'init'], { encoding: 'utf8', env: { ...process.env, VAULT_STATE_FILE: stateFile } });
  const key = /\n {2}([A-Z0-9-]{29,})\n/.exec(printed)[1];
  const sealed = new vault.VaultState(stateFile).refresh(FAKE, INST).vault;            // what the old controller stored in Drive
  fs.writeFileSync(path.join(d, 'vault.smv'), sealed);
  const r = spawnSync(process.execPath, [cli, 'open', path.join(d, 'vault.smv'), restored, '--tls-dir', path.join(d, 'tls')], { input: key, encoding: 'utf8' });
  assert.strictEqual(r.status, 0, r.stderr);
  for (const v of Object.values(FAKE).filter((x) => x.length > 6)) assert.ok(!r.stdout.includes(v) && !printed.includes(v));
  assert.strictEqual(fs.statSync(restored).mode & 0o777, 0o600);
  const env = {}; envFile.load(restored, env);
  assert.deepStrictEqual(env, FAKE, 'nothing has to be typed again');
  assert.ok(!/AUTHORITY|controller|device_token|deviceToken/i.test(fs.readFileSync(restored, 'utf8')));
  const again = spawnSync(process.execPath, [cli, 'open', path.join(d, 'vault.smv'), restored, '--tls-dir', path.join(d, 'tls')], { input: key, encoding: 'utf8' });
  assert.notStrictEqual(again.status, 0, 'an existing configuration is never overwritten');
  const bad = spawnSync(process.execPath, [cli, 'open', path.join(d, 'vault.smv'), path.join(d, 'x.env'), '--tls-dir', path.join(d, 'tls2')], { input: vault.newRecoveryKey(), encoding: 'utf8' });
  assert.notStrictEqual(bad.status, 0); assert.ok(!fs.existsSync(path.join(d, 'x.env')));
});

test('fixed vector shared with the phone tests (VaultUploadTest reads its outline)', () => {
  const v = fs.readFileSync(path.join(__dirname, 'fixtures', 'vault-vector.json'), 'utf8');
  assert.deepStrictEqual(vault.outline(v), { installation: INST, seq: 1765400000, created: 1765400000000 });
  assert.deepStrictEqual(vault.toServerSettings(vault.open(v, 'ABCD-EFGH-JKLM-NPQR-STUV-WXYZ-23').contents), { SOLAR_API_KEY: 'vector-inverter-key' });
});

test('Claude server-only settings seal and restore with the existing vault, never authorization or runtime financial state', () => {
  const claude={ANTHROPIC_API_KEY:'test-only-claude-key',CLAUDE_MODEL:'claude-sonnet-5-5',CLAUDE_INPUT_USD_PER_MTOK:'2',CLAUDE_OUTPUT_USD_PER_MTOK:'10'};
  const cfg={...FAKE,...claude};
  const parsed=envFile.parse(Object.entries(cfg).map(([k,v])=>k+'='+v).join('\n'));
  assert.deepStrictEqual(parsed,cfg);
  assert.throws(()=>envFile.parse('ANTHROPIC_UNKNOWN=private-value'),e=>!e.message.includes('private-value'));
  assert.throws(()=>envFile.parse('INTENSIVE_AUTO_ACTIVATE=1'),/unknown setting/);
  const k=vault.newKeys(100000);
  const sealed=vault.seal(vault.fromServerSettings({...cfg,INTENSIVE_LEDGER_FILE:'/private/ledger',INTENSIVE_AUTO_ACTIVATE:'1'}),k.dataKey,k.wrap,{installation:INST,seq:7});
  assert.ok(!sealed.includes(claude.ANTHROPIC_API_KEY));
  assert.deepStrictEqual(vault.toServerSettings(vault.open(sealed,k.recovery).contents),cfg);
});
