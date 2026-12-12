'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs'), os = require('os'), path = require('path');
const { ConfigSync, secretKey } = require('../config-sync');

function fixture(t) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'config-sync-'));
  const file = path.join(dir, 'config-sync.jsonl');
  const open = () => new ConfigSync({ file, now: () => 1000 });
  let c = open();
  t.after(() => { try { c.close(); } catch (e) { /* closed */ } fs.rmSync(dir, { recursive: true, force: true }); });
  return { file, get c() { return c; }, reopen() { c.close(); c = open(); return c; } };
}

test('one get() gives defaults from the repo and lists what the owner must set', (t) => {
  const g = fixture(t).c.get();
  assert.equal(g.version, 0);
  assert.equal(g.values.maxChargeA, 40);
  assert.equal(g.values.baseChargeA, 10);
  assert.equal(g.values.reservePct, 45);
  assert.deepEqual(g.ownerMustSet, ['unitsTargets', 'schedules']);
});

test('accepted change bumps the version and survives a restart', (t) => {
  const f = fixture(t);
  const r = f.c.propose(0, { reservePct: 50, unitsTargets: { meter1: 300 } }, 'phone-a');
  assert.equal(r.status, 'ok'); assert.equal(r.version, 1);
  const g = f.reopen().get();
  assert.equal(g.version, 1); assert.equal(g.values.reservePct, 50); assert.deepEqual(g.values.unitsTargets, { meter1: 300 });
  assert.deepEqual(g.ownerMustSet, ['schedules']);
});

test('stale expectedVersion is a conflict and nothing is lost or written', (t) => {
  const f = fixture(t);
  assert.equal(f.c.propose(0, { reservePct: 50 }, 'phone-a').status, 'ok');
  const r = f.c.propose(0, { dwellMin: 12 }, 'phone-b');
  assert.equal(r.status, 'conflict'); assert.equal(r.version, 1); assert.equal(r.values.reservePct, 50);
  assert.equal(f.c.get().values.dwellMin, 10);
  assert.equal(fs.readFileSync(f.file, 'utf8').trim().split('\n').length, 1);
  assert.equal(f.c.propose(1, { dwellMin: 12 }, 'phone-b').status, 'ok');
});

test('unknown keys and out-of-range values are rejected', (t) => {
  const c = fixture(t).c;
  for (const patch of [{ nope: 1 }, { maxChargeA: 41 }, { maxChargeA: -1 }, { reservePct: 91 }, { reservePct: '5' }, { dwellMin: 1.5 },
    { reservePct: NaN }, { maxChargeA: null }, {}, { schedules: [{ name: 'x', start: '25:00', end: '06:00' }] }, { unitsTargets: { m1: -1 } }, { baseChargeA: 30, maxChargeA: 20 }]) {
    assert.equal(c.propose(0, patch, 'phone-a').status, 'invalid', JSON.stringify(patch));
  }
  assert.equal(c.get().version, 0);
});

test('secret-looking keys are rejected, even nested', (t) => {
  const c = fixture(t).c;
  for (const patch of [{ apiKey: 'x' }, { token: 'x' }, { passwordHint: 'x' }, { passcodeHash: 'x' }, { SOLAR_API_KEY: 'x' },
    { unitsTargets: { secretMeter: 1 } }, { schedules: [{ name: 'a', start: '01:00', end: '02:00', authToken: 'x' }] }]) {
    const r = c.propose(0, patch, 'phone-a');
    assert.equal(r.status, 'invalid', JSON.stringify(patch)); assert.match(r.reason, /secret/);
  }
  assert.equal(secretKey({ a: [{ b: { cert: 1 } }] }), 'cert');
  assert.equal(c.get().version, 0);
});

test('bad who is refused; tampered or reordered journal is refused at start', (t) => {
  const f = fixture(t);
  assert.equal(f.c.propose(0, { reservePct: 50 }, 'bad who!').status, 'invalid');
  f.c.propose(0, { reservePct: 50 }, 'phone-a'); f.c.propose(1, { reservePct: 55 }, 'phone-a');
  f.c.close();
  const lines = fs.readFileSync(f.file, 'utf8').trim().split('\n');
  fs.writeFileSync(f.file, lines[0].replace('50', '60') + '\n' + lines[1] + '\n');
  assert.throws(() => new ConfigSync({ file: f.file }), /corrupt/);
  fs.writeFileSync(f.file, lines[1] + '\n');
  assert.throws(() => new ConfigSync({ file: f.file }), /corrupt/);
  fs.writeFileSync(f.file, lines.join('\n') + '\n');
  const ok = new ConfigSync({ file: f.file }); assert.equal(ok.get().version, 2); ok.close();
});
