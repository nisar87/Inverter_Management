'use strict';
// CP1-01 / CP1-02 / CP1-04: recovery of an uncertain inverter write by the CURRENT controller after the original controller is
// lost, bound to the equipment the write was aimed at; and the installation-wide equipment identity.
const test = require('node:test');
const assert = require('node:assert');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { Authority } = require('../authority');
const { SharedLog } = require('../shared');

const A = 'phone-A-0001', B = 'phone-B-0002', C = 'phone-C-0003';
const T = Date.UTC(2026, 11, 10, 6);
const EQ1 = 'a'.repeat(32), EQ2 = 'b'.repeat(32);
let n = 0; const op = () => `rc-${String(++n).padStart(8, '0')}`;

function boot(dir = fs.mkdtempSync(path.join(os.tmpdir(), 'recovery-')), clock = { t: T }) {
  const authority = new Authority({ file: path.join(dir, 'authority.jsonl') });
  const shared = new SharedLog({ file: path.join(dir, 'shared.jsonl'), now: () => clock.t, generation: () => authority.generation, intentGen: () => authority.intent.gen,
    isController: (id, gen) => id === authority.controllerId && gen === authority.generation && authority.status().controllerHealthy });
  return { dir, clock, authority, shared };
}
const w = (s, id, type, payload, opId = op(), gen = s.authority.generation) => s.shared.write({ deviceId: id, generation: gen, opId, type, payload });
const close = (s) => { s.authority.close(); s.shared.close(); };
const transfer = (s, from, to) => { const nonce = s.authority.beginTransfer(from, to).nonce; s.authority.acceptTransfer(to, nonce); s.authority.heartbeat(to, s.authority.generation); };

function lostController() {
  const s = boot(); s.authority.enroll(A, 'A'); s.authority.enroll(B, 'B'); s.authority.heartbeat(A, s.authority.generation);
  assert.ok(w(s, A, 'equipment.epoch', { kind: 'inverter', epochId: EQ1, reason: 'initial', atMs: T }).ok);
  assert.ok(w(s, A, 'command.begin', { commandId: 'c1', key: 'ac_charging_current', from: '10', to: '20', equipment: EQ1 }).ok);
  // A disappears for good mid-write; the owner moves authority to B.
  transfer(s, A, B);
  assert.deepStrictEqual(s.shared.read(0).openCommands.map((c) => [c.commandId, c.state, c.by]), [['c1', 'UNCONFIRMED', A]]);
  return s;
}

test('CP1-01: after permanent loss of the original controller, the current controller reviews the uncertain write', () => {
  const s = lostController();
  assert.strictEqual(w(s, B, 'command.begin', { commandId: 'c2', key: 'ac_charging_current', from: '10', to: '30', equipment: EQ1 }).reason,
    'unconfirmed_command_needs_review', 'no new write of that setting until the uncertain one is reviewed');
  const r = w(s, B, 'command.review', { commandId: 'c1', observed: '20', equipment: EQ1 }, 'review-c1');
  assert.ok(r.ok, JSON.stringify(r));
  const ev = s.shared.read(0).events.filter((e) => e.payload.commandId === 'c1');
  assert.strictEqual(ev[0].by, A, 'the original requester is preserved');
  assert.deepStrictEqual(ev.map((e) => e.type), ['command.begin', 'command.review']);
  assert.strictEqual(ev[1].by, B, 'the reviewer is recorded separately');
  assert.strictEqual(s.shared.read(0).openCommands.length, 0);
  assert.ok(w(s, B, 'command.begin', { commandId: 'c2', key: 'ac_charging_current', from: '20', to: '30', equipment: EQ1 }).ok);
  close(s);
});

test('CP1-01: a lost review acknowledgement is answered by the same operation id; a second review is refused, not repeated', () => {
  const s = lostController();
  assert.ok(w(s, B, 'command.review', { commandId: 'c1', observed: '20', equipment: EQ1 }, 'review-c1').ok);
  assert.ok(w(s, B, 'command.review', { commandId: 'c1', observed: '20', equipment: EQ1 }, 'review-c1').duplicate, 'retry of the same review');
  assert.strictEqual(w(s, B, 'command.review', { commandId: 'c1', observed: '10', equipment: EQ1 }, 'review-c1-again').reason, 'not_reviewable');
  assert.strictEqual(w(s, B, 'command.review', { commandId: 'c1', observed: '10', equipment: EQ1 }, 'review-c1').reason, 'op_conflict');
  close(s);
});

test('CP1-01: a viewer, the lost controller and a stale generation cannot review', () => {
  const s = lostController(); s.authority.enroll(C, 'C');
  const oldGen = s.authority.generation - 1;
  assert.strictEqual(w(s, C, 'command.review', { commandId: 'c1', observed: '20', equipment: EQ1 }).reason, 'not_controller', 'viewer');
  assert.strictEqual(w(s, A, 'command.review', { commandId: 'c1', observed: '20', equipment: EQ1 }, op(), oldGen).reason, 'not_controller', 'old controller, old generation');
  assert.strictEqual(w(s, B, 'command.review', { commandId: 'c1', observed: '20', equipment: EQ1 }, op(), oldGen).reason, 'not_controller', 'stale credential generation');
  assert.ok(s.authority.revoke(B).ok);
  assert.strictEqual(w(s, B, 'command.review', { commandId: 'c1', observed: '20', equipment: EQ1 }).reason, 'not_controller', 'revoked controller');
  close(s);
});

test('CP1-01/02: only the phone that began a command may report its result, even after a transfer back', () => {
  const s = lostController();
  assert.strictEqual(w(s, B, 'command.finish', { commandId: 'c1', outcome: 'CONFIRMED' }).reason, 'not_command_owner');
  transfer(s, B, A);
  assert.strictEqual(w(s, A, 'command.review', { commandId: 'c1', observed: '20', equipment: EQ1 }).ok, true, 'the original phone, as controller again, may also review');
  close(s);
});

test('CP1-02/04: a write aimed at earlier equipment is never reviewed against replacement equipment', () => {
  const s = lostController();
  assert.ok(w(s, B, 'equipment.epoch', { kind: 'inverter', epochId: EQ2, reason: 'replacement', atMs: T + 1 }).ok);
  assert.strictEqual(w(s, B, 'command.review', { commandId: 'c1', observed: '20', equipment: EQ2 }).reason, 'equipment_changed');
  assert.strictEqual(w(s, B, 'command.review', { commandId: 'c1', observed: '20' }).reason, 'equipment_changed', 'a review that names no equipment does not match');
  close(s);
});

test('CP1-04: equipment identity is controller-written, starts once, and changes only by a recorded replacement', () => {
  const s = boot(); s.authority.enroll(A, 'A'); s.authority.enroll(B, 'B'); s.authority.heartbeat(A, s.authority.generation);
  assert.strictEqual(w(s, B, 'equipment.epoch', { kind: 'inverter', epochId: EQ1, reason: 'initial', atMs: T }).reason, 'not_controller');
  assert.strictEqual(w(s, A, 'equipment.epoch', { kind: 'inverter', epochId: EQ1, reason: 'replacement', atMs: T }).reason, 'equipment_unknown');
  assert.ok(w(s, A, 'equipment.epoch', { kind: 'inverter', epochId: EQ1, reason: 'initial', atMs: T }).ok);
  const second = w(s, A, 'equipment.epoch', { kind: 'inverter', epochId: EQ2, reason: 'initial', atMs: T });
  assert.strictEqual(second.reason, 'equipment_exists'); assert.strictEqual(second.epochId, EQ1, 'a racing second phone learns the existing identity');
  assert.strictEqual(w(s, A, 'equipment.epoch', { kind: 'breaker', epochId: 'zz', reason: 'initial', atMs: T }).reason, 'invalid');
  transfer(s, A, B);
  assert.deepStrictEqual(s.shared.read(0).equipment.inverter.epochId, EQ1, 'a controller transfer is not an identity event');
  assert.ok(w(s, B, 'equipment.epoch', { kind: 'inverter', epochId: EQ2, reason: 'replacement', atMs: T + 5 }).ok);
  assert.strictEqual(s.shared.read(0).equipment.inverter.epochId, EQ2);
  close(s);
});

test('CP1-04: identity and reviewed commands survive restart and compaction', () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'recovery-restart-'));
  let s = boot(dir); s.authority.enroll(A, 'A'); s.authority.enroll(B, 'B'); s.authority.heartbeat(A, s.authority.generation);
  assert.ok(w(s, A, 'equipment.epoch', { kind: 'inverter', epochId: EQ1, reason: 'initial', atMs: T }).ok);
  assert.ok(w(s, A, 'command.begin', { commandId: 'c1', key: 'k', from: '1', to: '2', equipment: EQ1 }).ok);
  transfer(s, A, B);
  assert.ok(w(s, B, 'command.review', { commandId: 'c1', observed: '2', equipment: EQ1 }).ok);
  for (let i = 0; i < 3; i++) w(s, B, 'pref.set', { key: 'rate', value: String(30 + i) });
  s.shared.compact();
  assert.ok(s.shared.read(0).events.some((e) => e.type === 'command.review' && e.payload.commandId === 'c1'), 'review evidence kept through compaction');
  close(s);
  s = boot(dir);
  assert.strictEqual(s.shared.read(0).equipment.inverter.epochId, EQ1);
  assert.ok(s.shared.read(0).events.some((e) => e.type === 'command.review'));
  close(s);
});

test('CP1-04: a history confirmation is one shared fact, only for the current equipment, from any member', () => {
  const s = boot(); s.authority.enroll(A, 'A'); s.authority.enroll(B, 'B'); s.authority.heartbeat(A, s.authority.generation);
  const c = { kind: 'inverter', equipment: EQ1, from: '2026-11-01', to: '2026-11-30' };
  assert.strictEqual(w(s, B, 'history.confirm', c).reason, 'equipment_changed', 'no identity yet');
  assert.ok(w(s, A, 'equipment.epoch', { kind: 'inverter', epochId: EQ1, reason: 'initial', atMs: T }).ok);
  assert.ok(w(s, B, 'history.confirm', c).ok, 'a viewer phone of the owner may confirm');
  assert.ok(w(s, A, 'history.confirm', { ...c }).duplicate, 'the same confirmation from another phone is the same fact');
  assert.strictEqual(w(s, A, 'history.confirm', { ...c, to: '2026-10-01' }).reason, 'invalid', 'an inverted range');
  assert.ok(w(s, A, 'equipment.epoch', { kind: 'inverter', epochId: EQ2, reason: 'replacement', atMs: T + 1 }).ok);
  assert.strictEqual(w(s, A, 'history.confirm', { ...c, from: '2026-12-01', to: '2026-12-02' }).reason, 'equipment_changed', 'aimed at replaced equipment');
  assert.ok(s.shared.read(0).events.some((e) => e.type === 'history.confirm' && e.payload.equipment === EQ1));
  close(s);
});
