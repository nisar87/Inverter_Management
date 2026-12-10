'use strict';
// CP1-06: a provider cooldown belongs to the installation. It is recorded by the controller (or the host's own collector), enforced on
// the monotonic clock, survives a server restart, and is honoured by every later collector; the 90 s quiet period does not replace it.
const test = require('node:test');
const assert = require('node:assert');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { Authority } = require('../authority');
const { SharedLog } = require('../shared');
const { Poller, retryAfterMs } = require('../poller');

const A = 'phone-A-0001', B = 'phone-B-0002';
const T = Date.UTC(2026, 11, 10, 6);
const MIN = 60_000;
let n = 0; const op = () => `pc-${String(++n).padStart(8, '0')}`;

function boot(dir = fs.mkdtempSync(path.join(os.tmpdir(), 'cooldown-')), clock = { wall: T, mono: 1_000_000 }) {
  const authority = new Authority({ file: path.join(dir, 'authority.jsonl') });
  const shared = new SharedLog({ file: path.join(dir, 'shared.jsonl'), now: () => clock.wall, mono: () => clock.mono,
    generation: () => authority.generation, intentGen: () => authority.intent.gen,
    isController: (id, gen) => id === authority.controllerId && gen === authority.generation && authority.status().controllerHealthy });
  return { dir, clock, authority, shared };
}
const w = (s, id, payload, opId = op(), gen = s.authority.generation) => s.shared.write({ deviceId: id, generation: gen, opId, type: 'provider.cooldown', payload });
const close = (s) => { s.authority.close(); s.shared.close(); };
const tick = (s, ms) => { s.clock.wall += ms; s.clock.mono += ms; };

function installation() {
  const s = boot(); s.authority.enroll(A, 'A'); s.authority.enroll(B, 'B'); s.authority.heartbeat(A, s.authority.generation);
  return s;
}

test('only the controller records a cooldown; a viewer and a stale generation are refused; a retry is a duplicate', () => {
  const s = installation();
  assert.strictEqual(w(s, B, { durationMs: 30 * MIN, reason: 'rate_limited' }).reason, 'not_controller');
  assert.strictEqual(w(s, A, { durationMs: 30 * MIN, reason: 'rate_limited' }, op(), s.authority.generation + 1).reason, 'not_controller');
  assert.strictEqual(w(s, A, { durationMs: 0, reason: 'rate_limited' }).reason, 'invalid');
  assert.strictEqual(w(s, A, { durationMs: 4_000_000, reason: 'rate_limited' }).reason, 'invalid');
  assert.strictEqual(w(s, A, { durationMs: MIN, reason: 'other' }).reason, 'invalid');
  const id = op();
  assert.ok(w(s, A, { durationMs: 30 * MIN, reason: 'rate_limited' }, id).ok);
  assert.ok(w(s, A, { durationMs: 30 * MIN, reason: 'rate_limited' }, id).duplicate);
  assert.strictEqual(w(s, A, { durationMs: 31 * MIN, reason: 'rate_limited' }, id).reason, 'op_conflict');
  close(s);
});

test('the next master honours a cooldown that the lost master met; the quiet period does not replace it', () => {
  const s = installation();
  assert.ok(w(s, A, { durationMs: 40 * MIN, reason: 'forbidden' }).ok);
  const nonce = s.authority.beginTransfer(A, B).nonce; s.authority.acceptTransfer(B, nonce); s.authority.heartbeat(B, s.authority.generation);
  tick(s, 5 * MIN);
  assert.ok(s.shared.vendorWaitMs() >= 35 * MIN - 1, 'well past the 90 s quiet period, the cooldown still holds');
  tick(s, 35 * MIN + 1);
  assert.strictEqual(s.shared.vendorWaitMs(), 0);
  close(s);
});

test('a host wall-clock jump can neither end the cooldown nor the hold after a change of authority', () => {
  const s = installation();
  assert.ok(w(s, A, { durationMs: 20 * MIN, reason: 'rate_limited' }).ok);
  s.clock.wall += 24 * 3600_000;                 // wall forward a day, no real time passed
  assert.ok(s.shared.vendorWaitMs() >= 20 * MIN - 1);
  s.clock.wall -= 48 * 3600_000;                 // wall back two days
  assert.ok(s.shared.vendorWaitMs() <= 20 * MIN, 'a backwards clock cannot lengthen it beyond what was recorded');
  close(s);
});

test('a server restart keeps the cooldown, credits only the time the clock shows, and never more than recorded', () => {
  const s = installation();
  assert.ok(w(s, A, { durationMs: 30 * MIN, reason: 'rate_limited' }).ok);
  tick(s, 10 * MIN); close(s);
  const again = boot(s.dir, { wall: s.clock.wall, mono: 5 });          // monotonic clock restarted with the process
  const left = again.shared.cooldownMs();
  assert.ok(left > 19 * MIN && left <= 20 * MIN, `remaining after restart ${left}`);
  close(again);
  const rolledBack = boot(s.dir, { wall: T - 3600_000, mono: 5 });       // the host's clock went back before the record
  assert.strictEqual(rolledBack.shared.cooldownMs(), 30 * MIN, 'no time is credited when the clock went backwards');
  close(rolledBack);
});

test('the host collector honours the installation cooldown and records its own 429 with a bounded Retry-After', async () => {
  const s = boot();
  const clock = s.clock; let calls = 0;
  const reply = { status: 429, ok: false, headers: { get: (h) => (h === 'retry-after' ? '120' : null) } };
  const poller = new Poller({ apiKey: 'k', now: () => clock.wall, mono: () => clock.mono, fetchImpl: async () => { calls++; return reply; },
    cooldownMs: () => s.shared.cooldownMs(), onCooldown: (ms, r) => s.shared.hostCooldown(ms, r) });
  assert.strictEqual(await poller.tick(), '429'); assert.strictEqual(calls, 1);
  assert.strictEqual(s.shared.cooldownMs(), 2 * MIN, 'recorded for the installation');
  tick(s, MIN + 1);
  assert.strictEqual(await poller.tick(), 'paused'); assert.strictEqual(calls, 1);
  clock.wall += 3 * 3600_000;                                          // a wall jump does not release it
  assert.strictEqual(await poller.tick(), 'paused');
  tick(s, MIN);
  reply.status = 200; reply.ok = true; reply.json = async () => ({ data: {} });
  assert.strictEqual(await poller.tick(), 'ok'); assert.strictEqual(calls, 2);
  assert.strictEqual(retryAfterMs('1', T), MIN); assert.strictEqual(retryAfterMs('86400', T), 65 * MIN); assert.strictEqual(retryAfterMs('soon', T), 65 * MIN);
  close(s);
});

test('GAP-04: an alert the master raised is one shared fact every phone can read; only the controller records it', () => {
  const s = installation();
  const a = { alertId: 'batt_pct-1765346400000', rule: 'batt_pct', state: 'raised', atMs: T, title: 'Reported battery level: 18%', text: 'Inverter-reported percentage.' };
  assert.strictEqual(s.shared.write({ deviceId: B, generation: s.authority.generation, opId: op(), type: 'alert.event', payload: a }).reason, 'not_controller');
  assert.ok(s.shared.write({ deviceId: A, generation: s.authority.generation, opId: op(), type: 'alert.event', payload: a }).ok);
  assert.ok(s.shared.write({ deviceId: A, generation: s.authority.generation, opId: op(), type: 'alert.event', payload: { ...a } }).duplicate);
  assert.strictEqual(s.shared.write({ deviceId: A, generation: s.authority.generation, opId: op(), type: 'alert.event', payload: { ...a, rule: 'Bad Rule' } }).reason, 'invalid');
  assert.ok(s.shared.read(0).events.some((e) => e.type === 'alert.event' && e.payload.alertId === a.alertId));
  close(s);
});

test('GAP-07: a budget exception is an audited owner fact: one meter, at most 200 kWh and 48 hours; closing is a fact too', () => {
  const s = installation();
  const e = { exceptionId: 'bx-00000001', meter: 1, upToHundredths: 19_000, reason: 'Pump repair test', openedAtMs: T, expiresAtMs: T + 3_600_000 };
  const w2 = (id, type, payload) => s.shared.write({ deviceId: id, generation: s.authority.generation, opId: op(), type, payload });
  assert.strictEqual(w2(B, 'budget.exception', { ...e, upToHundredths: 20_001 }).reason, 'invalid', 'never above the 200 kWh ceiling');
  assert.strictEqual(w2(B, 'budget.exception', { ...e, upToHundredths: 17_000 }).reason, 'invalid', 'must exceed the operational target');
  assert.strictEqual(w2(B, 'budget.exception', { ...e, expiresAtMs: T + 49 * 3_600_000 }).reason, 'invalid', 'at most 48 hours');
  assert.strictEqual(w2(B, 'budget.exception', { ...e, meter: 2 }).reason, 'invalid');
  assert.strictEqual(w2(B, 'budget.exception', { ...e, reason: '' }).reason, 'invalid', 'a reason is required');
  assert.ok(w2(B, 'budget.exception', e).ok, 'any of the owner\'s phones may open it');
  assert.ok(w2(A, 'budget.exception', { ...e }).duplicate);
  assert.strictEqual(w2(A, 'budget.exception', { ...e, upToHundredths: 19_500 }).reason, 'fact_conflict', 'an exception is never silently widened');
  assert.ok(w2(A, 'budget.exception.close', { exceptionId: e.exceptionId }).ok);
  const ev = s.shared.read(0).events.filter((x) => x.type.startsWith('budget.'));
  assert.deepStrictEqual(ev.map((x) => [x.type, x.by]), [['budget.exception', B], ['budget.exception.close', A]], 'the audit trail names who did what');
  close(s);
});

test('GAP-18: the equipment book is written by the controller, replicated, and an asset revision never goes back', () => {
  const s = installation();
  const id = '11111111-2222-4333-8444-555555555555';
  const asset = (revision, label = 'Inverex Yukon') => ({ assetId: id, kind: 'INVERTER', revision, label, purchasedOn: '2025-01-10', installedOn: null,
    warrantyUntil: null, purchaseCost: null, createdAt: T, retiredOn: null, replacedById: null });
  const w2 = (who, type, payload) => s.shared.write({ deviceId: who, generation: s.authority.generation, opId: op(), type, payload });
  assert.strictEqual(w2(B, 'equipment.asset', asset(1)).reason, 'not_controller');
  assert.ok(w2(A, 'equipment.asset', asset(1)).ok);
  assert.ok(w2(A, 'equipment.asset', asset(2, 'Inverex Yukon 3.2')).ok);
  assert.strictEqual(w2(A, 'equipment.asset', asset(1)).reason, 'stale_revision');
  const rec = { id: '99999999-2222-4333-8444-555555555555', assetId: id, type: 'SERVICE', date: '2026-12-01', note: '', cost: null, relatedIssueId: null, recordedAt: T };
  assert.ok(w2(A, 'equipment.record', rec).ok); assert.ok(w2(A, 'equipment.record', { ...rec }).duplicate);
  assert.strictEqual(w2(A, 'equipment.record', { ...rec, note: 'changed' }).reason, 'fact_conflict');
  close(s);
});

test('FINAL-05: a bill names the account bound to its meter; old clients and other accounts are refused; retired history stays apart', () => {
  const s = installation();
  let bound = null;
  s.shared.accountOf = () => bound;
  const bill = (revision, accountEpoch, units = 400) => ({ meter: 0, revision, readingDate: '2026-11-28', savedAt: T, provenance: 'confirmed_entry',
    details: { readingDate: '2026-11-28', units, amount: 100000 }, ...(accountEpoch ? { accountEpoch } : {}) });
  const w2 = (p) => s.shared.write({ deviceId: A, generation: s.authority.generation, opId: op(), type: 'bill.record', payload: p });
  assert.ok(w2(bill(1)).ok, 'before any account is bound');
  const acc1 = 'a'.repeat(32), acc2 = 'b'.repeat(32);
  bound = acc1;
  assert.strictEqual(w2(bill(2)).reason, 'account_changed', 'an old client that names no account is refused once one is bound');
  assert.strictEqual(w2(bill(1, acc2)).reason, 'account_changed', 'a bill for another account is refused');
  assert.ok(w2(bill(1, acc1)).ok, 'the bound account starts its own predecessor chain');
  assert.strictEqual(w2(bill(3, acc1)).reason, 'bill_predecessor_mismatch');
  assert.ok(w2(bill(2, acc1, 410)).ok);
  bound = acc2;                                                         // explicit replacement
  assert.ok(w2(bill(1, acc2, 50)).ok, 'the new account does not continue the retired account\'s chain');
  assert.deepStrictEqual(s.shared.latestBillEvidence(0, '2026-11-28', acc1), { revision: 2, units: 410 }, 'the retired account keeps its history');
  assert.deepStrictEqual(s.shared.latestBillEvidence(0, '2026-11-28', acc2), { revision: 1, units: 50 });
  close(s);
});

test('FINAL-06: a budget exception names the account bound to its meter', () => {
  const s = installation();
  const acc = 'c'.repeat(32); s.shared.accountOf = () => acc;
  const e = { exceptionId: 'bx-00000009', meter: 0, upToHundredths: 19_000, reason: 'r', openedAtMs: T, expiresAtMs: T + 3_600_000, periodStart: '2026-11-28' };
  const w2 = (p) => s.shared.write({ deviceId: B, generation: s.authority.generation, opId: op(), type: 'budget.exception', payload: p });
  assert.strictEqual(w2(e).reason, 'account_changed');
  assert.strictEqual(w2({ ...e, accountEpoch: 'd'.repeat(32) }).reason, 'account_changed');
  assert.ok(w2({ ...e, accountEpoch: acc }).ok);
  close(s);
});
