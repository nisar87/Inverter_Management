'use strict';
// Request lifecycle, authority invalidation, compaction and extended schemas, on the real SharedLog and real Authority.
const test = require('node:test');
const assert = require('node:assert');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { Authority } = require('../authority');
const { SharedLog } = require('../shared');

const A = 'phone-A-0001', B = 'phone-B-0002';
const T = Date.UTC(2026, 11, 9, 6);
let n = 0; const op = () => `op-${String(++n).padStart(8, '0')}`;

function boot(dir = fs.mkdtempSync(path.join(os.tmpdir(), 'life-')), clock = { t: T }, compactAt) {
  const authority = new Authority({ file: path.join(dir, 'authority.jsonl') });
  const shared = new SharedLog({ file: path.join(dir, 'shared.jsonl'), now: () => clock.t, compactAt, generation: () => authority.generation, intentGen: () => authority.intent.gen,
    isController: (id, gen) => id === authority.controllerId && gen === authority.generation && authority.status().controllerHealthy });
  return { dir, clock, authority, shared };
}
const w = (s, id, type, payload, extra = {}) => s.shared.write({ deviceId: id, generation: s.authority.generation, opId: op(), type, payload, ...extra });
const close = (s) => { s.authority.close(); s.shared.close(); };

test('a secondary phone can only request; the master authorizes, executes, reads back and confirms, in that order', () => {
  const s = boot(); const e = s.authority.enroll(A, 'A'); s.authority.enroll(B, 'B'); s.authority.heartbeat(A, s.authority.generation);
  const req = { requestId: 'r1', kind: 'grid', target: 'grid', value: 'ON' };
  assert.ok(w(s, B, 'request.submit', req).ok);
  assert.strictEqual(w(s, B, 'request.authorize', { requestId: 'r1' }).reason, 'not_controller');
  assert.strictEqual(w(s, A, 'request.execute', { requestId: 'r1' }).reason, 'not_authorized');
  assert.ok(w(s, A, 'request.authorize', { requestId: 'r1' }).ok);
  assert.strictEqual(w(s, A, 'request.confirm', { requestId: 'r1', outcome: 'CONFIRMED' }).reason, 'readback_required');
  const ex = w(s, A, 'request.execute', { requestId: 'r1' });
  assert.ok(ex.ok && ex.grant.id.startsWith('r1-g'), 'the first execute returns the one execution grant');
  assert.ok(w(s, A, 'request.readback', { requestId: 'r1', observed: 'ON', grantId: ex.grant.id }).ok);
  assert.ok(w(s, A, 'request.confirm', { requestId: 'r1', outcome: 'CONFIRMED' }).ok);
  assert.strictEqual(s.shared.read(0).openRequests.length, 0);
  assert.ok(e.token); close(s);
});

test('the master can refuse an open request with a reason, and a replaced master cannot', () => {
  const s = boot(); s.authority.enroll(A, 'A'); s.authority.enroll(B, 'B'); s.authority.heartbeat(A, s.authority.generation);
  w(s, B, 'request.submit', { requestId: 'r1', kind: 'grid', target: 'grid', value: 'ON' });
  assert.strictEqual(w(s, B, 'request.confirm', { requestId: 'r1', outcome: 'REJECTED' }).reason, 'not_controller');
  assert.ok(w(s, A, 'request.confirm', { requestId: 'r1', outcome: 'REJECTED', reason: 'not_commissioned' }).ok);
  assert.strictEqual(s.shared.read(0).openRequests.length, 0);
  assert.ok(w(s, B, 'request.submit', { requestId: 'r2', kind: 'grid', target: 'grid', value: 'ON' }).ok, 'a refused request no longer blocks the next one');
  close(s);
});

test('an unclaimed request lapses, and an authorization that is not executed lapses', () => {
  const s = boot(); s.authority.enroll(A, 'A'); s.authority.enroll(B, 'B'); s.authority.heartbeat(A, s.authority.generation);
  w(s, B, 'request.submit', { requestId: 'r1', kind: 'grid', target: 'grid', value: 'ON' });
  s.clock.t += 6 * 60_000; s.authority.heartbeat(A, s.authority.generation);
  assert.strictEqual(s.shared.read(0).openRequests.length, 0);
  w(s, B, 'request.submit', { requestId: 'r2', kind: 'grid', target: 'grid', value: 'OFF' });
  assert.ok(w(s, A, 'request.authorize', { requestId: 'r2' }).ok);
  s.clock.t += 61_000; s.authority.heartbeat(A, s.authority.generation);
  assert.strictEqual(w(s, A, 'request.execute', { requestId: 'r2' }).reason, 'not_authorized');
  close(s);
});

test('transferring the master voids authorized requests and open command leases; nothing previously authorized can execute', () => {
  const s = boot(); s.authority.enroll(A, 'A'); s.authority.enroll(B, 'B'); s.authority.heartbeat(A, s.authority.generation);
  w(s, B, 'request.submit', { requestId: 'r1', kind: 'grid', target: 'grid', value: 'ON' });
  w(s, A, 'request.authorize', { requestId: 'r1' });
  assert.ok(w(s, A, 'command.begin', { commandId: 'c1', key: 'k', from: '1', to: '2' }).ok);
  const oldGen = s.authority.generation;
  const nonce = s.authority.beginTransfer(A, B).nonce; s.authority.acceptTransfer(B, nonce);
  s.authority.heartbeat(B, s.authority.generation);
  assert.strictEqual(s.shared.write({ deviceId: A, generation: oldGen, opId: op(), type: 'request.execute', payload: { requestId: 'r1' } }).reason, 'not_controller');
  const st = s.shared.read(0);
  assert.strictEqual(st.openRequests.length, 0, 'the authorized request is abandoned');
  assert.deepStrictEqual(st.openCommands.map((c) => [c.commandId, c.state]), [['c1', 'UNCONFIRMED']]);
  assert.strictEqual(w(s, B, 'command.begin', { commandId: 'c2', key: 'k', from: '1', to: '2' }).reason, 'unconfirmed_command_needs_review');
  close(s);
});

test('revoking the master voids its authorized requests and open leases, and the revoked phone can write nothing more', () => {
  const s = boot(); s.authority.enroll(A, 'A'); s.authority.enroll(B, 'B'); s.authority.heartbeat(A, s.authority.generation);
  w(s, B, 'request.submit', { requestId: 'r1', kind: 'grid', target: 'grid', value: 'ON' });
  w(s, A, 'request.authorize', { requestId: 'r1' });
  assert.ok(w(s, A, 'command.begin', { commandId: 'c1', key: 'k', from: '1', to: '2' }).ok);
  const oldGen = s.authority.generation;
  assert.ok(s.authority.revoke(A).ok);
  const st = s.shared.read(0);
  assert.strictEqual(st.openRequests.length, 0);
  assert.deepStrictEqual(st.openCommands.map((c) => [c.commandId, c.state]), [['c1', 'UNCONFIRMED']]);
  for (const t of ['request.execute', 'command.finish']) {
    const payload = t === 'request.execute' ? { requestId: 'r1' } : { commandId: 'c1', outcome: 'CONFIRMED' };
    assert.strictEqual(s.shared.write({ deviceId: A, generation: oldGen, opId: op(), type: t, payload }).reason, 'not_controller');
  }
  assert.strictEqual(s.authority.status().controllerId, null, 'no phone is master until the owner chooses one');
  close(s);
});

test('extended meter, bill and maintenance rows keep source, generation, quality, uncertainty and billing dates', () => {
  const s = boot(); s.authority.enroll(A, 'A'); s.authority.enroll(B, 'B'); s.authority.heartbeat(A, s.authority.generation);
  const row = { meter: 0, kind: 'observation', atMs: T - 1000, value: 123456, generation: 2, periodStart: '2026-11-20', uncertainty: 5, source: 'phone-B-0002', quality: 'fresh' };
  assert.strictEqual(w(s, B, 'meter.row', row).reason, 'not_controller', 'an observation is the master\'s to record');
  assert.ok(w(s, A, 'meter.row', row).ok);
  assert.ok(w(s, B, 'meter.row', { ...row, kind: 'physical', atMs: T - 500, value: 0, generation: 3 }).ok, 'a physical meter change may come from any phone');
  assert.strictEqual(w(s, B, 'meter.row', { ...row, kind: 'correction', unexpected: 1 }).reason, 'invalid');
  // The phone's own journal kinds: selection (meter -1 while a changeover is open), a breaker source fingerprint, a bill and a plan row.
  assert.ok(w(s, B, 'meter.row', { meter: -1, kind: 'selection', atMs: T - 900, value: 0, generation: 0 }).ok);
  assert.ok(w(s, B, 'meter.row', { meter: 1, kind: 'bill', atMs: T - 800, value: 41200, generation: 0, periodStart: '2026-11-28' }).ok);
  assert.ok(w(s, B, 'meter.row', { meter: 1, kind: 'plan', atMs: T - 700, value: 0, generation: 0, periodStart: '2026-12-01', uncertainty: 41200 }).ok);
  assert.strictEqual(w(s, B, 'meter.row', { meter: 0, kind: 'source', atMs: T - 600, value: 0, generation: 0, periodStart: 'ab'.repeat(32) }).reason, 'not_controller');
  assert.ok(w(s, A, 'meter.row', { meter: 0, kind: 'source', atMs: T - 600, value: 0, generation: 0, periodStart: 'ab'.repeat(32) }).ok);
  assert.ok(w(s, A, 'meter.row', { meter: 0, kind: 'observation', atMs: T - 400, value: 777, generation: T - 900 }).ok, 'generation is the selection time, portable across phones');
  const bill = { meter: 0, revision: 1, readingDate: '2026-12-01', savedAt: T, provenance: 'manual', details: { readingDate: '2026-12-01', units: 412, amount: 18250, taxes: 1200 } };
  assert.strictEqual(w(s, B, 'bill.record', bill).reason, 'not_controller', 'AUD-05: only the controller records bills');
  assert.ok(w(s, A, 'bill.record', bill).ok);
  assert.strictEqual(w(s, A, 'bill.record', { ...bill, details: { ...bill.details, units: 413 } }).reason, 'fact_conflict');
  assert.strictEqual(w(s, A, 'bill.record', { ...bill, details: { nested: { a: 1 } } }).reason, 'invalid');
  const m = { task: 'battery_water', atMs: T, kind: 'done', dueDate: '2026-12-30', intervalDays: 30, lastChecked: '2026-12-09', outcome: 'ok', reason: '', note: 'topped up', profile: 'default' };
  assert.ok(w(s, B, 'maint.row', m).ok); assert.ok(w(s, A, 'maint.row', m).duplicate);
  const got = s.shared.read(0).events.find((x) => x.type === 'meter.row' && x.payload.kind === 'observation');
  assert.deepStrictEqual([got.payload.source, got.payload.generation, got.payload.quality, got.payload.uncertainty, got.payload.periodStart], ['phone-B-0002', 2, 'fresh', 5, '2026-11-20']);
  close(s);
});

test('actual switching history is master-only; preferences and day totals are last-writer-wins; unchanged values write nothing', () => {
  const s = boot(); s.authority.enroll(A, 'A'); s.authority.enroll(B, 'B'); s.authority.heartbeat(A, s.authority.generation);
  const sw = { atMs: T, source: 'AUTO', action: 'OFF', solarW: 1850, reason: 'Sufficient solar power', result: 'CONFIRMED' };
  assert.strictEqual(w(s, B, 'grid.switch', sw).reason, 'not_controller');
  assert.ok(w(s, A, 'grid.switch', sw).ok);
  assert.ok(w(s, B, 'pref.set', { key: 'warn_levels', value: 'a' }).ok);
  const only = s.shared.read(0, ['grid.switch']);
  assert.deepStrictEqual(only.events.map((e) => e.type), ['grid.switch'], 'a type filter returns just that kind');
  assert.strictEqual(only.upTo, only.events[0].rev);
  const rev = s.shared.rev;
  assert.ok(w(s, A, 'pref.set', { key: 'warn_levels', value: 'a' }).duplicate);
  assert.strictEqual(s.shared.rev, rev);
  assert.ok(w(s, A, 'pref.set', { key: 'warn_levels', value: 'b' }).ok);
  close(s);
});

test('compaction bounds the journal, keeps active-period meter history and open work, survives restart, and refuses stale observations', () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'compact-'));
  const s = boot(dir, { t: T }, 400); s.authority.enroll(A, 'A'); s.authority.heartbeat(A, s.authority.generation);
  const DAY = 86_400_000;
  // An anchor 10 days ago keeps the 40 days before it; hourly observations for 200 days.
  assert.ok(w(s, A, 'meter.row', { meter: 0, kind: 'anchor', atMs: T - 10 * DAY, value: 1000, generation: 1 }).ok);
  let i = 0;
  for (let d = 200; d >= 0; d -= 1) for (const h of [0, 8, 16]) { i++; assert.ok(w(s, A, 'meter.row', { meter: 0, kind: 'observation', atMs: T - d * DAY + h * 3_600_000 - 1000, value: 1000 + i, generation: 1 }).ok); }
  assert.ok(s.shared.compactions > 0, 'compaction ran');
  assert.ok(s.shared.events.length < 450, `journal stays bounded (${s.shared.events.length})`);
  const kept = s.shared.events.filter((e) => e.type === 'meter.row' && e.payload.kind === 'observation');
  assert.ok(kept.some((e) => e.payload.atMs > T - 45 * DAY && e.payload.atMs < T - 10 * DAY), 'history just before the billing anchor is kept');
  assert.ok(kept.some((e) => e.payload.atMs > T - 3 * DAY), 'recent history kept');
  assert.strictEqual(w(s, A, 'meter.row', { meter: 0, kind: 'observation', atMs: T - 190 * DAY, value: 5, generation: 1 }).reason, 'too_old');
  const rev = s.shared.rev; close(s);
  const s2 = boot(dir, { t: T }); assert.strictEqual(s2.shared.corrupt, null); assert.strictEqual(s2.shared.rev, rev);
  assert.ok(s2.shared.floors[0] > 0); close(s2);
});

// ---- audit ARCH-03 / ARCH-04: execution grants, strict schemas, read-back must equal the request ----
const grant = (s, id, rid, value = 'ON') => {
  w(s, B, 'request.submit', { requestId: rid, kind: 'grid', target: 'grid', value });
  assert.ok(w(s, id, 'request.authorize', { requestId: rid }).ok);
  return w(s, id, 'request.execute', { requestId: rid });
};

test('ARCH-03: an execution grant is issued once; a repeated execute is acknowledged without a grant', () => {
  const s = boot(); s.authority.enroll(A, 'A'); s.authority.enroll(B, 'B'); s.authority.heartbeat(A, s.authority.generation);
  w(s, B, 'request.submit', { requestId: 'r1', kind: 'grid', target: 'grid', value: 'ON' });
  w(s, A, 'request.authorize', { requestId: 'r1' });
  const o = op(), gen = s.authority.generation;
  const first = s.shared.write({ deviceId: A, generation: gen, opId: o, type: 'request.execute', payload: { requestId: 'r1' } });
  assert.ok(first.grant && first.grant.controllerGeneration === gen && first.grant.validMs <= 10_000);
  const again = s.shared.write({ deviceId: A, generation: gen, opId: o, type: 'request.execute', payload: { requestId: 'r1' } });
  assert.ok(again.ok && again.duplicate); assert.strictEqual(again.grant, undefined, 'a repeat never carries a grant');
  assert.strictEqual(w(s, A, 'request.execute', { requestId: 'r1' }).reason, 'not_authorized', 'a second execution of the same request is refused');
  close(s);
});

test('ARCH-03: a delayed duplicate acknowledgement after transfer or revocation is refused, not echoed as success', () => {
  const s = boot(); s.authority.enroll(A, 'A'); s.authority.enroll(B, 'B'); s.authority.heartbeat(A, s.authority.generation);
  w(s, B, 'request.submit', { requestId: 'r1', kind: 'grid', target: 'grid', value: 'ON' });
  w(s, A, 'request.authorize', { requestId: 'r1' });
  const o = op(), gen = s.authority.generation;
  assert.ok(s.shared.write({ deviceId: A, generation: gen, opId: o, type: 'request.execute', payload: { requestId: 'r1' } }).ok);
  const nonce = s.authority.beginTransfer(A, B).nonce; s.authority.acceptTransfer(B, nonce);
  const late = s.shared.write({ deviceId: A, generation: gen, opId: o, type: 'request.execute', payload: { requestId: 'r1' } });
  assert.strictEqual(late.ok, false); assert.strictEqual(late.reason, 'not_controller');
  close(s);
});

test('ARCH-03: changing the instruction between authorization and execution voids the request', () => {
  const s = boot(); s.authority.enroll(A, 'A'); s.authority.enroll(B, 'B'); s.authority.heartbeat(A, s.authority.generation);
  w(s, B, 'request.submit', { requestId: 'r1', kind: 'grid', target: 'grid', value: 'ON' });
  assert.ok(w(s, A, 'request.authorize', { requestId: 'r1' }).ok);
  assert.ok(s.authority.submitIntent({ deviceId: B, mode: 'KEEP_OFF', expectedGen: s.authority.intent.gen, opId: op() }).ok);
  const r = w(s, A, 'request.execute', { requestId: 'r1' });
  assert.strictEqual(r.ok, false); assert.ok(['not_authorized', 'instruction_changed'].includes(r.reason));
  assert.strictEqual(s.shared.read(0).openRequests.length, 0);
  close(s);
});

test('ARCH-04: only the grid breaker with ON or OFF can be requested; other kinds, targets and values are refused', () => {
  const s = boot(); s.authority.enroll(A, 'A'); s.authority.enroll(B, 'B'); s.authority.heartbeat(A, s.authority.generation);
  for (const bad of [{ kind: 'setting', target: 'ac_input_range', value: 'x' }, { kind: 'grid', target: 'pump', value: 'ON' }, { kind: 'grid', target: 'grid', value: 'on' },
    { kind: 'grid', target: 'grid', value: 'MAYBE' }, { kind: 'grid', target: 'grid', value: 'ON', from: 'OFF' }])
    assert.strictEqual(w(s, B, 'request.submit', { requestId: 'rx', ...bad }).reason, 'invalid', JSON.stringify(bad));
  close(s);
});

test('ARCH-04: confirmation needs the breaker to report exactly the requested state, tied to this execution', () => {
  const s = boot(); s.authority.enroll(A, 'A'); s.authority.enroll(B, 'B'); s.authority.heartbeat(A, s.authority.generation);
  const ex = grant(s, A, 'r1', 'ON');
  assert.strictEqual(w(s, A, 'request.readback', { requestId: 'r1', observed: 'ON', grantId: 'r1-g999' }).reason, 'wrong_grant');
  assert.strictEqual(w(s, A, 'request.readback', { requestId: 'r1', observed: 'closed', grantId: ex.grant.id }).reason, 'invalid');
  assert.ok(w(s, A, 'request.readback', { requestId: 'r1', observed: 'OFF', grantId: ex.grant.id }).ok);
  assert.strictEqual(w(s, A, 'request.confirm', { requestId: 'r1', outcome: 'CONFIRMED' }).reason, 'readback_mismatch', 'asked ON, the breaker says OFF: not done');
  assert.ok(w(s, A, 'request.confirm', { requestId: 'r1', outcome: 'UNCONFIRMED' }).ok);
  assert.strictEqual(w(s, B, 'request.submit', { requestId: 'r2', kind: 'grid', target: 'grid', value: 'OFF' }).reason, 'unconfirmed_request_needs_review', 'the unconfirmed r1 blocks the next request until it is reviewed');
  close(s);
});

test('ARCH-04: a switching record needs a matching request, and manual switching cannot be invented', () => {
  const s = boot(); s.authority.enroll(A, 'A'); s.authority.enroll(B, 'B'); s.authority.heartbeat(A, s.authority.generation);
  const sw = (x) => ({ atMs: T - 100, source: 'MANUAL', action: 'ON', solarW: 100, reason: 'Requested from a phone', result: 'CONFIRMED', ...x });
  assert.strictEqual(w(s, A, 'grid.switch', sw({})).reason, 'switch_without_request');
  assert.strictEqual(w(s, A, 'grid.switch', sw({ requestId: 'nope' })).reason, 'switch_without_request');
  const ex = grant(s, A, 'r1', 'ON');
  assert.strictEqual(w(s, A, 'grid.switch', sw({ requestId: 'r1' })).reason, 'switch_not_confirmed', 'not confirmed yet');
  w(s, A, 'request.readback', { requestId: 'r1', observed: 'ON', grantId: ex.grant.id }); w(s, A, 'request.confirm', { requestId: 'r1', outcome: 'CONFIRMED' });
  assert.strictEqual(w(s, A, 'grid.switch', sw({ requestId: 'r1', action: 'OFF' })).reason, 'switch_without_request', 'the action must be the one asked for');
  assert.ok(w(s, A, 'grid.switch', sw({ requestId: 'r1', grantId: ex.grant.id })).ok);
  assert.strictEqual(w(s, A, 'grid.switch', sw({ requestId: 'r1', atMs: T - 50 })).reason, 'fact_conflict', 'one confirmed switch per request, even with another timestamp');
  close(s);
});

test('ARCH-05: the new master waits before polling the vendor, and the vendor cooldown follows the installation', () => {
  const s = boot(); s.authority.enroll(A, 'A'); s.authority.enroll(B, 'B'); s.authority.heartbeat(A, s.authority.generation);
  assert.ok(s.shared.vendorWaitMs() > 0, 'right after a start or a change of master nobody polls');
  s.clock.t += 25_000; assert.strictEqual(s.shared.vendorWaitMs(), 0);
  assert.ok(s.shared.putTelemetry(A, s.authority.generation, { atMs: s.clock.t, pausedForMs: 3_600_000 }).ok);
  assert.ok(s.shared.vendorWaitMs() > 3_000_000, 'a 403 pause reported by one phone binds the next master too');
  s.clock.t += 3_700_000; s.authority.heartbeat(A, s.authority.generation);
  const nonce = s.authority.beginTransfer(A, B).nonce; s.authority.acceptTransfer(B, nonce);
  assert.ok(s.shared.vendorWaitMs() > 0, 'a transfer starts a new quiet period');
  close(s);
});

test('ARCH-11: telemetry is served with the server-measured age and never from a previous authority', () => {
  const s = boot(); s.authority.enroll(A, 'A'); s.authority.enroll(B, 'B'); s.authority.heartbeat(A, s.authority.generation);
  assert.ok(s.shared.putTelemetry(A, s.authority.generation, { atMs: s.clock.t + 10 * 86_400_000, pvW: 1000 }).ok, 'a clock far in the future is accepted as data but is never used to judge age');
  s.clock.t += 42_000;
  const t = s.shared.read(0).telemetry; assert.strictEqual(t.ageMs, 42_000);
  const nonce = s.authority.beginTransfer(A, B).nonce; s.authority.acceptTransfer(B, nonce);
  assert.strictEqual(s.shared.read(0).telemetry, null, 'the old master\'s reading is not served after authority changes');
  close(s);
});

// ---- audit ARCH-09: exact schemas, authority-only measurements, replay across compaction ----
test('ARCH-09: preferences are an exact typed allowlist; secrets and invented names are refused', () => {
  const s = boot(); s.authority.enroll(A, 'A'); s.authority.enroll(B, 'B'); s.authority.heartbeat(A, s.authority.generation);
  assert.ok(w(s, B, 'pref.set', { key: 'rate', value: '31.5' }).ok);
  for (const bad of [{ key: 'api_key', value: 'abc' }, { key: 'device_token', value: 'x' }, { key: 'rate', value: 'abc' }, { key: 'rate', value: '99999999999' }, { key: 'lat', value: '123' },
    { key: 'ai_auto', value: 'yes' }, { key: 'warn_levels', value: '<script>' }, { key: '__proto__', value: '1' }, { key: 'constructor', value: '1' }])
    assert.strictEqual(w(s, B, 'pref.set', bad).reason, 'invalid', JSON.stringify(bad));
  close(s);
});

test('ARCH-09: daily totals are measurements and only the master may record them', () => {
  const s = boot(); s.authority.enroll(A, 'A'); s.authority.enroll(B, 'B'); s.authority.heartbeat(A, s.authority.generation);
  const d = { date: '2026-12-08', pv: 1, pvBatt: 0, gridBatt: 0, battLoad: 0, gridLoad: 0, outLoad: 0, peakPv: 1, peakLoad: 1 };
  assert.strictEqual(w(s, B, 'day.row', d).reason, 'not_controller'); assert.ok(w(s, A, 'day.row', d).ok);
  close(s);
});

test('ARCH-09: a bill needs a real date, a unit count and an amount; unknown fields and missing values are refused, not zeroed', () => {
  const s = boot(); s.authority.enroll(A, 'A'); s.authority.enroll(B, 'B'); s.authority.heartbeat(A, s.authority.generation);
  const bill = (details, readingDate = '2026-12-01') => ({ meter: 0, revision: 1, readingDate, savedAt: T, provenance: 'manual', details });
  assert.ok(w(s, A, 'bill.record', bill({ readingDate: '2026-12-01', units: 412, amount: 18250, taxes: null })).ok);
  for (const [d, date] of [[{ readingDate: '2026-12-02', units: 1, amount: 1 }, '2026-12-02'.replace('02', '03')], [{ readingDate: '2026-12-03', amount: 5 }, '2026-12-03'], [{ readingDate: '2026-12-04', units: -1, amount: 5 }, '2026-12-04'],
    [{ readingDate: '2026-12-05', units: 1, amount: 5, secret: 'x' }, '2026-12-05'], [{ readingDate: '2026-13-45', units: 1, amount: 5 }, '2026-13-45'], [{ readingDate: '2026-12-06', units: 1.5, amount: 5 }, '2026-12-06']])
    assert.strictEqual(w(s, B, 'bill.record', bill(d, date)).reason, 'invalid', JSON.stringify(d));
  close(s);
});

test('ARCH-09: a delayed retry of a superseded write cannot overwrite newer data after compaction and restart', () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'life-')); const clock = { t: T };
  let s = boot(dir, clock, 6); s.authority.enroll(A, 'A'); s.authority.enroll(B, 'B'); s.authority.heartbeat(A, s.authority.generation);
  const old = 'op-old-0000001', gen = s.authority.generation;
  assert.ok(s.shared.write({ deviceId: B, generation: gen, opId: old, type: 'pref.set', payload: { key: 'rate', value: '10' } }).ok);
  assert.ok(w(s, B, 'pref.set', { key: 'rate', value: '20' }).ok);
  for (let i = 0; i < 8; i++) w(s, B, 'pref.set', { key: 'rate', value: String(21 + i) });
  assert.ok(s.shared.compactions > 0, 'compaction ran and dropped the superseded write');
  const pref = (x) => x.shared.read(0).events.filter((e) => e.type === 'pref.set').pop().payload.value;
  const retry = () => s.shared.write({ deviceId: B, generation: s.authority.generation, opId: old, type: 'pref.set', payload: { key: 'rate', value: '10' } });
  const r1 = retry(); assert.ok(r1.ok && r1.duplicate, 'the old operation is recognised even though its event was compacted away'); assert.strictEqual(pref(s), '28');
  close(s); s = boot(dir, clock, 6);
  const r2 = retry(); assert.ok(r2.ok && r2.duplicate); assert.strictEqual(pref(s), '28', 'still recognised after a restart');
  close(s);
});

test('AUD-05: bill records come from the controller only, in exact revision order, and a retry is idempotent', () => {
  const s = boot(); s.authority.enroll(A, 'A'); s.authority.enroll(B, 'B'); s.authority.heartbeat(A, s.authority.generation);
  const bill = (revision, units) => ({ meter: 1, revision, readingDate: '2026-11-28', savedAt: T, provenance: 'confirmed_pdf_ocr',
    details: { readingDate: '2026-11-28', units, amount: 1274 } });
  const opRev = (r) => 'bill-rev-' + r;
  const wr = (id, b) => s.shared.write({ deviceId: id, generation: s.authority.generation, opId: opRev(b.revision) + id, type: 'bill.record', payload: b });
  assert.strictEqual(wr(B, bill(1, 17)).reason, 'not_controller', 'a viewer, or an old client, cannot bypass the controller');
  assert.strictEqual(wr(A, bill(2, 18)).reason, 'bill_predecessor_mismatch', 'no correction without its original');
  assert.ok(wr(A, bill(1, 17)).ok);
  assert.ok(wr(A, bill(1, 17)).duplicate, 'lost acknowledgement: the same record again changes nothing');
  assert.strictEqual(wr(A, bill(3, 19)).reason, 'bill_predecessor_mismatch');
  assert.ok(wr(A, bill(2, 18)).ok, 'a correction is the next revision');
  assert.deepStrictEqual(s.shared.latestBillEvidence(1, '2026-11-28'), { revision: 2, units: 18 });
  close(s);
});
