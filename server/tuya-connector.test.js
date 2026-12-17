'use strict';
const test = require('node:test');
const assert = require('node:assert');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { createConnector, decodePhaseA, safeError, saveAtomic, loadJson, verifyLedger } = require('./tuya-connector');

// All values below are fake.
const TOKEN = { t: 1000000, uid: 'fake-uid', expire_time: 7200, access_token: 'FAKE_ACCESS_TOKEN_0000', refresh_token: 'FAKE_REFRESH_TOKEN_0000' };
const tmp = () => fs.mkdtempSync(path.join(os.tmpdir(), 'tuya-test-'));
function fakeClock(start) { let n = start || 1000000; return { now: () => n, set: (v) => { n = v; }, add: (v) => { n += v; } }; }
function fakeTransport(extra) {
  const calls = { refresh: 0, status: 0, command: 0 };
  const tr = {
    calls,
    async refreshToken() { calls.refresh++; await new Promise((r) => setImmediate(r)); return { ...TOKEN, access_token: 'FAKE_ACCESS_NEW_' + calls.refresh, t: 99000000, expire_time: 7200 }; },
    async fetchStatus() { calls.status++; return { online: true, status: { phase_a: 'CXYACKwAAdU=', switch: true } }; },
    async sendCommand() { calls.command++; return { success: true }; },
    ...(extra || {}),
  };
  return tr;
}
function make(over) {
  const clock = (over && over.clock) || fakeClock();
  const transport = (over && over.transport) || fakeTransport();
  const dir = (over && over.dir) || tmp();
  const c = createConnector({ stateDir: dir, transport, clock, initialTokenInfo: TOKEN, random: () => 0.5, ...(over && over.opts) });
  return { c, clock, transport, dir };
}

test('decode sample phase_a = 242.2 V / 2.220 A / 469 W', () => {
  const d = decodePhaseA('CXYACKwAAdU=');
  assert.strictEqual(d.voltageV, 242.2);
  assert.strictEqual(d.currentA, 2.22);
  // bytes 00 01 D5 = 469 (the task text said 468; the bytes decode to 469)
  assert.strictEqual(d.powerW, 469);
  assert.strictEqual(decodePhaseA('AA=='), null);
  assert.strictEqual(decodePhaseA(null), null);
});

test('single-flight: concurrent callers share one renewal', async () => {
  const { c, transport, clock } = make();
  clock.set(TOKEN.t + TOKEN.expire_time * 1000 - 1000); // token about to end
  const all = await Promise.all([c.ensureToken(), c.ensureToken(), c.ensureToken(), c.ensureToken()]);
  assert.strictEqual(transport.calls.refresh, 1);
  assert.ok(all.every((t) => t === all[0]));
  clock.set(99000000);
  await c.ensureToken(); // new token is valid: no more renewals
  assert.strictEqual(transport.calls.refresh, 1);
});

test('single-flight: failed renewal is shared, then a new one may start', async () => {
  let n = 0;
  const transport = fakeTransport({ async refreshToken() { n++; await new Promise((r) => setImmediate(r)); throw new Error('boom'); } });
  const { c, clock } = make({ transport });
  clock.set(TOKEN.t + TOKEN.expire_time * 1000);
  const r = await Promise.allSettled([c.ensureToken(), c.ensureToken()]);
  assert.ok(r.every((x) => x.status === 'rejected'));
  assert.strictEqual(n, 1);
  await Promise.allSettled([c.ensureToken()]);
  assert.strictEqual(n, 2);
});

test('renewed token is saved with mode 0600 and reloaded by a new instance', async () => {
  const { c, dir, clock } = make();
  clock.set(TOKEN.t + TOKEN.expire_time * 1000);
  await c.ensureToken();
  const file = path.join(dir, 'tuya-state.json');
  assert.strictEqual(fs.statSync(file).mode & 0o777, 0o600);
  const c2 = createConnector({ stateDir: dir, transport: fakeTransport(), clock });
  const tok = await c2.ensureToken(); // saved token is still valid, no renewal needed
  assert.strictEqual(tok.access_token, 'FAKE_ACCESS_NEW_1');
});

test('atomic save: crash before rename leaves the old file valid', () => {
  const dir = tmp();
  const file = path.join(dir, 'state.json');
  saveAtomic(file, JSON.stringify({ v: 1 }));
  const crashing = { ...fs, renameSync() { throw new Error('power cut'); } };
  assert.throws(() => saveAtomic(file, JSON.stringify({ v: 2 }), crashing));
  assert.deepStrictEqual(loadJson(file), { v: 1 });
  assert.ok(fs.existsSync(file + '.tmp')); // leftover temp file is ignored
  saveAtomic(file, JSON.stringify({ v: 3 })); // next save works
  assert.deepStrictEqual(loadJson(file), { v: 3 });
});

test('atomic save: half-written temp file and damaged state do not break loading', () => {
  const dir = tmp();
  const file = path.join(dir, 'state.json');
  saveAtomic(file, JSON.stringify({ v: 1 }));
  fs.writeFileSync(file + '.tmp', '{"v":2,"tok');
  assert.deepStrictEqual(loadJson(file), { v: 1 });
  fs.writeFileSync(file, '{bad');
  assert.strictEqual(loadJson(file), null);
});

test('staleness: MQTT push is fresh, then becomes stale by age', () => {
  const { c, clock } = make({ opts: { maxAgeMs: 10000 } });
  c.handlePush({ status: { phase_a: 'CXYACKwAAdU=' }, ts: clock.now() - 2000 });
  let l = c.getLatest();
  assert.strictEqual(l.values.phase_a.ageMs, 2000);
  assert.strictEqual(l.values.phase_a.fresh, true);
  assert.strictEqual(l.values.phase_a.source, 'mqtt');
  assert.strictEqual(l.fresh, true);
  assert.strictEqual(l.values.phase_a.decoded.powerW, 469);
  clock.add(9000);
  l = c.getLatest();
  assert.strictEqual(l.values.phase_a.fresh, false);
  assert.strictEqual(l.fresh, false);
});

test('staleness: REST phase_a with an old source time is not fresh; unchanged REST value does not look new', async () => {
  const clock = fakeClock();
  let ts = clock.now() - 600000;
  const transport = fakeTransport({ async fetchStatus() { return { online: true, status: { phase_a: 'CXYACKwAAdU=' }, ts: { phase_a: ts } }; } });
  const { c } = make({ clock, transport, opts: { maxAgeMs: 30000, pollMs: 1000 } });
  await c.poll();
  assert.strictEqual(c.getLatest().values.phase_a.fresh, false);
  assert.strictEqual(c.getLatest().fresh, false);
  // no source time given: the first time the value was seen is used, and an unchanged value keeps that time
  const t2 = fakeTransport();
  const m = make({ transport: t2, opts: { maxAgeMs: 30000, pollMs: 1000 } });
  await m.c.poll();
  m.clock.add(60000);
  await m.c.poll();
  const v = m.c.getLatest().values.phase_a;
  assert.strictEqual(v.ageMs, 60000);
  assert.strictEqual(v.fresh, false);
});

test('a late REST value cannot replace a newer MQTT value', async () => {
  const clock = fakeClock();
  const transport = fakeTransport({ async fetchStatus() { return { online: true, status: { switch: false }, ts: { switch: clock.now() - 50000 } }; } });
  const { c } = make({ clock, transport });
  c.handlePush({ status: { switch: true }, ts: clock.now() });
  await c.poll();
  assert.strictEqual(c.getLatest().values.switch.value, true);
});

test('failures: backoff with jitter, circuit breaker opens, health reports no secrets', async () => {
  const transport = fakeTransport({ async fetchStatus() { throw new Error('bad FAKE_ACCESS_TOKEN_0000 here'); } });
  const { c, clock } = make({ transport, opts: { circuitThreshold: 3, backoffBaseMs: 1000, circuitOpenMs: 60000 } });
  let r = await c.poll();
  assert.strictEqual(r.ok, false);
  assert.strictEqual(r.retryInMs, 2000); // base * 2^1, jitter factor 1.0 with random=0.5
  assert.strictEqual(c.health().state, 'degraded');
  assert.ok(!c.health().lastError.includes('FAKE_ACCESS_TOKEN_0000'));
  assert.deepStrictEqual(await c.poll(), { skipped: 'backoff' });
  clock.add(10000); await c.poll();
  clock.add(100000); await c.poll();
  assert.strictEqual(c.health().state, 'down');
  assert.strictEqual(c.health().circuitOpen, true);
  assert.deepStrictEqual(await c.poll(), { skipped: 'circuit-open' });
  assert.strictEqual(c.getLatest().fresh, false);
  assert.ok(!JSON.stringify(c.health()).includes('FAKE_'));
});

test('jitter stays within +-10%', async () => {
  for (const [rnd, lo, hi] of [[0, 1800, 1800], [1, 2200, 2200]]) {
    const transport = fakeTransport({ async fetchStatus() { throw new Error('x'); } });
    const { c } = make({ transport, opts: { random: () => rnd, backoffBaseMs: 1000 } });
    const r = await c.poll();
    assert.ok(r.retryInMs >= lo && r.retryInMs <= hi);
  }
});

test('recovery: a good poll after failures returns health to ok', async () => {
  let fail = true;
  const transport = fakeTransport({ async fetchStatus() { if (fail) throw new Error('x'); return { online: true, status: { switch: true } }; } });
  const { c, clock } = make({ transport });
  await c.poll();
  fail = false; clock.add(60000);
  await c.poll();
  assert.strictEqual(c.health().state, 'ok');
  assert.strictEqual(c.health().lastError, null);
});

test('safeError hides secrets and long token-like text', () => {
  const t = safeError(new Error('x FAKE_SECRET_VALUE y abcdefghijklmnopqrstuvwxyz0123456789'), ['FAKE_SECRET_VALUE']);
  assert.ok(!t.includes('FAKE_SECRET_VALUE'));
  assert.ok(!t.includes('abcdefghijklmnopqrstuvwxyz'));
});

test('commands are refused by default: nothing is sent, request and refusal are in the ledger', async () => {
  const { c, transport } = make();
  const fence = c.acquireFence();
  const r1 = await c.sendCommand({ idempotencyKey: 'k1', fence, code: 'switch', value: false });
  assert.strictEqual(r1.outcome, 'refused');
  const r2 = await c.sendCommand({ idempotencyKey: 'k2', fence, code: 'other', value: 1 });
  assert.strictEqual(r2.outcome, 'refused');
  assert.strictEqual(transport.calls.command, 0);
  const v = c.verifyLedger();
  assert.strictEqual(v.ok, true);
  assert.deepStrictEqual(v.entries.map((e) => e.type), ['request', 'result', 'request', 'result']);
  assert.strictEqual(v.entries[1].data.outcome, 'refused');
});

test('breaker switch needs the second gate even when commandsEnabled is true', async () => {
  const { c, transport } = make({ opts: { commandsEnabled: true } });
  const fence = c.acquireFence();
  const r = await c.sendCommand({ idempotencyKey: 'k1', fence, code: 'switch', value: false });
  assert.strictEqual(r.outcome, 'refused');
  assert.strictEqual(r.reason, 'breaker-switching-not-approved');
  assert.strictEqual(transport.calls.command, 0);
  // only the second gate on: still refused
  const m = make({ opts: { breakerSwitchingApproved: true } });
  const f2 = m.c.acquireFence();
  assert.strictEqual((await m.c.sendCommand({ idempotencyKey: 'k', fence: f2, code: 'switch', value: true })).outcome, 'refused');
  assert.strictEqual(m.transport.calls.command, 0);
});

test('both gates on: command is sent once, same idempotency key is not sent twice', async () => {
  const { c, transport } = make({ opts: { commandsEnabled: true, breakerSwitchingApproved: true } });
  const fence = c.acquireFence();
  const a = await c.sendCommand({ idempotencyKey: 'same', fence, code: 'switch', value: false });
  const b = await c.sendCommand({ idempotencyKey: 'same', fence, code: 'switch', value: false });
  assert.strictEqual(a.outcome, 'sent');
  assert.strictEqual(b.duplicate, true);
  assert.strictEqual(transport.calls.command, 1);
  const none = await c.sendCommand({ fence, code: 'switch', value: false });
  assert.strictEqual(none.outcome, 'refused');
});

test('only the value "true" opens a gate', async () => {
  const { c, transport } = make({ opts: { commandsEnabled: 'yes', breakerSwitchingApproved: 1 } });
  const fence = c.acquireFence();
  assert.strictEqual((await c.sendCommand({ idempotencyKey: 'k', fence, code: 'switch', value: true })).outcome, 'refused');
  assert.strictEqual(transport.calls.command, 0);
});

test('fencing: a stale controller is rejected, also after restart', async () => {
  const { c, transport, dir, clock } = make({ opts: { commandsEnabled: true } });
  const old = c.acquireFence();
  const newer = c.acquireFence();
  assert.ok(newer > old);
  const bad = await c.sendCommand({ idempotencyKey: 'a', fence: old, code: 'other', value: 1 });
  assert.strictEqual(bad.outcome, 'fenced');
  const missing = await c.sendCommand({ idempotencyKey: 'b', code: 'other', value: 1 });
  assert.strictEqual(missing.outcome, 'fenced');
  assert.strictEqual(transport.calls.command, 0);
  const ok = await c.sendCommand({ idempotencyKey: 'c', fence: newer, code: 'other', value: 1 });
  assert.strictEqual(ok.outcome, 'sent');
  const c2 = createConnector({ stateDir: dir, transport: fakeTransport(), clock, commandsEnabled: true });
  assert.strictEqual(c2.fence, newer); // fence counter survives a restart and never goes down
  assert.strictEqual(c2.acquireFence(), newer + 1);
});

test('ledger: tampering is detected (edit, delete, reorder)', async () => {
  const { c, dir } = make();
  const fence = c.acquireFence();
  for (const k of ['a', 'b', 'c']) await c.sendCommand({ idempotencyKey: k, fence, code: 'switch', value: true });
  const file = path.join(dir, 'command-ledger.jsonl');
  const original = fs.readFileSync(file, 'utf8');
  assert.strictEqual(verifyLedger(file).ok, true);
  assert.strictEqual(fs.statSync(file).mode & 0o777, 0o600);
  const lines = original.trim().split('\n');
  // edit a value
  fs.writeFileSync(file, original.replace('"refused"', '"sent"'));
  assert.strictEqual(verifyLedger(file).ok, false);
  // delete a middle line
  fs.writeFileSync(file, [lines[0], ...lines.slice(2)].join('\n') + '\n');
  assert.strictEqual(verifyLedger(file).ok, false);
  // swap two lines
  fs.writeFileSync(file, [lines[1], lines[0], ...lines.slice(2)].join('\n') + '\n');
  assert.strictEqual(verifyLedger(file).ok, false);
  // edit and recompute only that line's hash: next line no longer matches
  const row = JSON.parse(lines[0]); row.data.code = 'x';
  fs.writeFileSync(file, [JSON.stringify(row), ...lines.slice(1)].join('\n') + '\n');
  assert.strictEqual(verifyLedger(file).ok, false);
});

test('ledger: a broken ledger refuses all commands and nothing is sent', async () => {
  const { c, dir, clock } = make({ opts: { commandsEnabled: true, breakerSwitchingApproved: true } });
  const fence = c.acquireFence();
  await c.sendCommand({ idempotencyKey: 'a', fence, code: 'switch', value: true });
  const file = path.join(dir, 'command-ledger.jsonl');
  fs.writeFileSync(file, fs.readFileSync(file, 'utf8').replace('"a"', '"z"'));
  const transport = fakeTransport();
  const c2 = createConnector({ stateDir: dir, transport, clock, commandsEnabled: true, breakerSwitchingApproved: true });
  const r = await c2.sendCommand({ idempotencyKey: 'n', fence: c2.fence, code: 'switch', value: true });
  assert.strictEqual(r.outcome, 'refused');
  assert.strictEqual(transport.calls.command, 0);
});

test('a failing transport command is recorded as error without secrets', async () => {
  const transport = fakeTransport({ async sendCommand() { throw new Error('denied FAKE_REFRESH_TOKEN_0000'); } });
  const { c, dir } = make({ transport, opts: { commandsEnabled: true } });
  const fence = c.acquireFence();
  const r = await c.sendCommand({ idempotencyKey: 'e', fence, code: 'other', value: 1 });
  assert.strictEqual(r.outcome, 'error');
  assert.ok(!fs.readFileSync(path.join(dir, 'command-ledger.jsonl'), 'utf8').includes('FAKE_REFRESH_TOKEN_0000'));
});

test('default poll interval keeps a changing reading fresh (no stale gaps between polls)', async () => {
  const clock = fakeClock();
  let n = 0;
  const transport = fakeTransport({ async fetchStatus() { n++; return { online: true, status: { phase_a: n % 2 ? 'CXYACKwAAdU=' : 'CXYACKwAAdY=' } }; } });
  const { c } = make({ clock, transport, opts: { maxAgeMs: 45000 } });
  let staleChecks = 0;
  for (let i = 0; i < 30; i++) {            // the server calls poll() every 20 s
    await c.poll();
    if (!c.getLatest().values.phase_a.fresh) staleChecks++;
    for (const step of [5000, 5000, 5000, 5000]) { clock.add(step); if (!c.getLatest().values.phase_a.fresh) staleChecks++; }
  }
  assert.strictEqual(staleChecks, 0);
});

test('attachPush: push readings reach the connector; no push support or a throwing start never breaks it', () => {
  const clock = fakeClock();
  const c = createConnector({ transport: fakeTransport(), stateDir: tmp(), clock, initialTokenInfo: TOKEN });
  const { attachPush } = require('./tuya-connector');
  const logs = []; let handler = null;
  const h = attachPush({ startPush: (x) => { handler = x; x.onState('connected'); return { stop() {} }; } }, c, (m) => logs.push(m));
  assert.ok(h && typeof h.stop === 'function');
  handler.onPush({ status: { phase_a: 'CXYACKwAAdU=' }, ts: clock.now() - 2000 });
  const lt = c.getLatest();
  assert.equal(lt.values.phase_a.fresh, true);
  assert.equal(lt.values.phase_a.source, 'mqtt');
  assert.deepEqual(logs, ['tuya push: connected']);
  assert.equal(attachPush({}, c), null);
  assert.equal(attachPush({ startPush: () => { throw new Error('boom'); } }, c, (m) => logs.push(m)), null);
  assert.ok(logs[1].startsWith('tuya push not started'));
});
