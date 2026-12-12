'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs'), os = require('os'), path = require('path');
const vault = require('../vault');
const { create, verify, restore, runBackup } = require('../backup-bundle');
const { ConfigSync } = require('../config-sync');

const INST = 'inst-' + 'a'.repeat(32);
// Fake key material made fresh for each run; nothing real.
const keys = vault.newKeys(100000);
const KEY = { recovery: keys.recovery };

function fixture(t) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'bundle-test-'));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  const cs = new ConfigSync({ file: path.join(dir, 'cfg.jsonl') });
  cs.propose(0, { reservePct: 50 }, 'phone-a'); cs.close();
  fs.writeFileSync(path.join(dir, 'min.jsonl'), '{"m":1}\n{"m":2}\n{"torn":');
  fs.writeFileSync(path.join(dir, 'en.jsonl'), '{"e":1}\n');
  const files = { config: path.join(dir, 'cfg.jsonl'), minuteHistory: path.join(dir, 'min.jsonl'), energyLedger: path.join(dir, 'en.jsonl') };
  const opts = { files, dataKey: keys.dataKey, wrap: keys.wrap, installation: INST, seqFile: path.join(dir, 'seq') };
  return { dir, files, opts };
}

test('round trip: create, verify with the recovery key, restore with mode 0600', (t) => {
  const f = fixture(t);
  const made = create(f.opts);
  const v = verify(made.bundle, KEY, { installation: INST });
  assert.equal(v.seq, made.seq); assert.equal(v.sha256, made.sha256); assert.equal(v.manifest.length, 3);
  const dest = path.join(f.dir, 'restored');
  const r = restore(made.bundle, KEY, dest, { installation: INST });
  assert.equal(r.restored.length, 3);
  for (const p of r.restored) assert.equal(fs.statSync(p).mode & 0o777, 0o600);
  assert.equal(fs.readFileSync(path.join(dest, 'config-sync.jsonl'), 'utf8'), fs.readFileSync(f.files.config, 'utf8'));
  assert.equal(fs.readFileSync(path.join(dest, 'minute-history.jsonl'), 'utf8'), '{"m":1}\n{"m":2}\n');   // torn tail not copied
  const cs = new ConfigSync({ file: path.join(dest, 'config-sync.jsonl') });
  assert.equal(cs.get().values.reservePct, 50); cs.close();
});

test('sequence number only rises', (t) => {
  const f = fixture(t);
  const a = create({ ...f.opts, now: 5000 }), b = create({ ...f.opts, now: 1000 });
  assert.equal(a.seq, 5000); assert.equal(b.seq, 5001);
});

test('wrong key, wrong installation and bad recovery key are refused', (t) => {
  const f = fixture(t);
  const { bundle } = create(f.opts);
  assert.equal(verify(bundle, { recovery: vault.newKeys(100000).recovery }), null);
  assert.equal(verify(bundle, { dataKey: Buffer.alloc(32, 1) }), null);
  assert.equal(verify(bundle, { recovery: 'nonsense' }), null);
  assert.equal(verify(bundle, KEY, { installation: 'inst-' + 'b'.repeat(32) }), null);
  assert.throws(() => restore(bundle, { dataKey: Buffer.alloc(32, 1) }, path.join(f.dir, 'x')), /not verified/);
  assert.equal(fs.existsSync(path.join(f.dir, 'x')), false);
});

test('truncated, corrupt, relabelled bundles are refused', (t) => {
  const f = fixture(t);
  const { bundle } = create(f.opts);
  assert.equal(verify(bundle.slice(0, bundle.length - 20), KEY), null);
  assert.equal(verify('', KEY), null);
  const v = JSON.parse(bundle);
  const flip = (s) => s.slice(0, 10) + (s[10] === 'A' ? 'B' : 'A') + s.slice(11);
  assert.equal(verify(JSON.stringify({ ...v, data: flip(v.data) }), KEY), null);
  assert.equal(verify(JSON.stringify({ ...v, seq: v.seq + 1 }), KEY), null);
  assert.equal(verify(JSON.stringify({ ...v, installation: 'inst-' + 'b'.repeat(32) }), KEY), null);
  assert.equal(verify(JSON.stringify({ ...v, manifestSha256: 'c'.repeat(64) }), KEY), null);
  assert.throws(() => restore(bundle.slice(0, 200), KEY, path.join(f.dir, 'y')), /not verified/);
});

test('restore refuses to overwrite and writes nothing in that case', (t) => {
  const f = fixture(t);
  const { bundle } = create(f.opts);
  const dest = path.join(f.dir, 'dest'); fs.mkdirSync(dest);
  fs.writeFileSync(path.join(dest, 'energy-ledger.jsonl'), 'precious');
  assert.throws(() => restore(bundle, KEY, dest), /already exists/);
  assert.equal(fs.readFileSync(path.join(dest, 'energy-ledger.jsonl'), 'utf8'), 'precious');
  assert.deepEqual(fs.readdirSync(dest), ['energy-ledger.jsonl']);
});

test('refuses unknown file names and a missing config journal', (t) => {
  const f = fixture(t);
  assert.throws(() => create({ ...f.opts, files: { ...f.files, vault: f.files.config } }), /not a backup file/);
  assert.throws(() => create({ ...f.opts, files: { energyLedger: f.files.energyLedger } }), /config journal is required/);
});

test('a backup is completed only if verified AND the uploader confirms the same hash', async (t) => {
  const f = fixture(t);
  const sealed = await runBackup(f.opts);
  assert.equal(sealed.status, 'sealed');
  const good = await runBackup(f.opts, async (text, info) => ({ ok: true, sha256: info.sha256 }));
  assert.equal(good.status, 'completed');
  assert.equal((await runBackup(f.opts, async () => ({ ok: true, sha256: 'd'.repeat(64) }))).status, 'not_uploaded');
  assert.equal((await runBackup(f.opts, async () => { throw new Error('offline'); })).status, 'not_uploaded');
  assert.equal((await runBackup({ ...f.opts, wrap: { ...keys.wrap, iter: 1 }, dataKey: Buffer.alloc(5) }, async () => ({ ok: true }))).status, 'failed');
});
