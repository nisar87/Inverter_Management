'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const os = require('os');
const path = require('path');
const P = require('./playbook');

const D = 86_400_000;
const NOW = Date.parse('2026-03-20T00:00:00Z');
const ai = (o = {}) => ({ kind: 'forecast_bias', key: 'solar_forecast_bias_pct', value: -10, evidence: { n: 12, firstSeen: NOW - 12 * D, lastSeen: NOW - D, source: 'ai' }, confidence: 0.9, ...o });
const dayStr = (i) => new Date(NOW - (20 - i) * D).toISOString().slice(0, 10);
// actual is 10% below the baseline forecast, so a -10 bias helps.
const goodObs = (n = 8) => Array.from({ length: n }, (_, i) => ({ date: dayStr(i), baseline: 20, actual: 18 }));
const badObs = (n = 8) => Array.from({ length: n }, (_, i) => ({ date: dayStr(i), baseline: 20, actual: 20 }));
const accepted = (key = 'solar_forecast_bias_pct', value = -10) => {
  let { playbook, result } = P.propose(P.emptyPlaybook(), ai({ key, value }), NOW);
  return P.verify(playbook, result.id, goodObs(), NOW).playbook;
};

test('valid AI proposal is stored as proposed with capped confidence', () => {
  const { playbook, result } = P.propose(P.emptyPlaybook(), ai(), NOW);
  assert.equal(result.ok, true); assert.equal(result.status, 'proposed');
  assert.equal(playbook.items[0].confidence, 0.5);
  assert.equal(playbook.items[0].unit, '%');
  assert.deepEqual(P.verifyChain(playbook), { ok: true });
});

test('proposal validation rejects bad input without storing', () => {
  const pb = P.emptyPlaybook();
  for (const bad of [null, ai({ key: 'unknown_key' }), ai({ value: 99 }), ai({ value: 'x' }), ai({ kind: 'rule' }), ai({ unit: 'kW' }),
    ai({ evidence: undefined }), ai({ evidence: { n: 1.5 } }), ai({ evidence: { n: 2 } }), ai({ evidence: { n: 5, source: 'magic' } }), ai({ key: 'Bad Key!' })]) {
    const r = P.propose(pb, bad, NOW);
    assert.equal(r.result.ok, false, JSON.stringify(bad));
    assert.equal(r.playbook, pb);
  }
});

test('electrical / breaker items are auto-rejected as needs_owner and cannot be promoted', () => {
  let pb = P.emptyPlaybook();
  for (const key of ['breaker_cut_hour', 'max_charge_amps', 'grid_cutoff_voltage', 'battery_reserve_pct']) {
    const r = P.propose(pb, ai({ key, kind: 'parameter', value: 10 }), NOW);
    assert.equal(r.result.status, 'rejected'); assert.equal(r.result.reason, 'needs_owner');
    pb = r.playbook;
  }
  assert.ok(pb.items.every((x) => x.status === 'rejected' && x.reason === 'needs_owner' && x.value === null));
  const v = P.verify(pb, pb.items[0].id, goodObs(), NOW);
  assert.equal(v.decision, 'unchanged');
  assert.equal(P.verifyChain(pb).ok, true);
});

test('promotion needs real observations: enough days and real improvement', () => {
  const { playbook, result } = P.propose(P.emptyPlaybook(), ai(), NOW);
  assert.equal(P.verify(playbook, result.id, goodObs(3), NOW).decision, 'unchanged');
  assert.equal(P.verify(playbook, result.id, badObs(), NOW).decision, 'unchanged');
  assert.equal(P.verify(playbook, result.id, [], NOW).playbook.items[0].status, 'proposed');
  const same = Array.from({ length: 10 }, () => ({ date: dayStr(1), baseline: 20, actual: 18 })); // one day repeated
  assert.equal(P.verify(playbook, result.id, same, NOW).decision, 'unchanged');
  const ok = P.verify(playbook, result.id, goodObs(), NOW);
  assert.equal(ok.decision, 'accepted');
  assert.equal(ok.playbook.items[0].status, 'accepted'); assert.ok(ok.playbook.items[0].confidence >= 0.6);
  assert.equal(ok.playbook.items[0].evidence.source, 'observed');
  assert.equal(P.verify(playbook, 'nope', [], NOW).decision, 'unknown');
});

test('rule promotion by hold rate', () => {
  const r = P.propose(P.emptyPlaybook(), { kind: 'rule', key: 'rule.cloudy_day_expect_low_solar', value: true, evidence: { n: 5, source: 'ai' } }, NOW);
  assert.equal(r.result.ok, true);
  const held = Array.from({ length: 8 }, (_, i) => ({ date: dayStr(i), held: i !== 3 }));
  assert.equal(P.verify(r.playbook, r.result.id, held, NOW).decision, 'accepted');
});

test('accepted item is retired when it stops holding', () => {
  const pb = accepted();
  const id = pb.items[0].id;
  const later = NOW + 10 * D;
  const stale = badObs().map((o, i) => ({ ...o, date: new Date(later - (8 - i) * D).toISOString().slice(0, 10), actual: 24 }));
  const r = P.verify(pb, id, stale, later);
  assert.equal(r.decision, 'retired');
  assert.equal(r.playbook.items[0].status, 'retired');
  assert.equal(P.verify(r.playbook, id, goodObs(), later).decision, 'unchanged'); // stays retired
  assert.equal(P.verifyChain(r.playbook).ok, true);
});

test('aiNeed falls as items get accepted', () => {
  let pb = P.emptyPlaybook();
  const decisions = ['solar_forecast_bias_pct', 'evening_load_kw', 'daily_load_kwh'];
  const n0 = P.aiNeed(pb, NOW, { decisions });
  assert.equal(n0.score, 0.85);
  const specs = [['solar_forecast_bias_pct', -10, 'forecast_bias'], ['evening_load_kw', 3, 'parameter'], ['daily_load_kwh', 18, 'parameter']];
  let prev = n0.score;
  for (const [key, value, kind] of specs) {
    const r = P.propose(pb, ai({ key, value, kind }), NOW); pb = r.playbook;
    const obs = goodObs().map((o) => (kind === 'forecast_bias' ? o : { date: o.date, baseline: value * 1.5, actual: value }));
    pb = P.verify(pb, r.result.id, obs, NOW).playbook;
    const n = P.aiNeed(pb, NOW, { decisions });
    assert.ok(n.score < prev, `${key}: ${n.score} < ${prev}`); prev = n.score;
  }
  assert.ok(prev < 0.2);
  assert.match(P.aiNeed(pb, NOW, { decisions }).reasons[0], /100%/);
  // stale accepted items stop counting
  assert.ok(P.aiNeed(pb, NOW + 60 * D, { decisions }).score > prev);
});

test('aiNeed uses the forecast error trend', () => {
  const mk = (errs) => ({ ...P.emptyPlaybook(), metrics: { errors: errs.map((mae, i) => ({ date: 'd' + i, mae })) } });
  const falling = P.aiNeed(mk([0.3, 0.25, 0.1, 0.05]), NOW).score, rising = P.aiNeed(mk([0.05, 0.1, 0.25, 0.3]), NOW).score;
  assert.ok(falling < rising);
  assert.ok(P.aiNeed(mk([0.1]), NOW).reasons.some((r) => /unknown/.test(r)));
});

test('shouldCallAi: skip when covered, budget limits, uncovered calls', () => {
  const pb = accepted();
  const q = { keys: ['solar_forecast_bias_pct'] };
  assert.equal(P.shouldCallAi({ playbook: pb, now: NOW, question: q, callsToday: 0, dailyBudget: 5 }), false);
  assert.equal(P.shouldCallAi({ playbook: pb, now: NOW, question: { keys: ['solar_forecast_bias_pct', 'daily_load_kwh'] }, callsToday: 0, dailyBudget: 5 }), true);
  assert.equal(P.shouldCallAi({ playbook: pb, now: NOW, question: { keys: ['daily_load_kwh'] }, callsToday: 5, dailyBudget: 5 }), false);
  assert.equal(P.callDecision({ playbook: pb, now: NOW, question: { keys: ['daily_load_kwh'] }, callsToday: 5, dailyBudget: 5 }).reason.includes('budget'), true);
  assert.equal(P.shouldCallAi({ playbook: pb, now: NOW, question: q, callsToday: 0, dailyBudget: -1 }), false);
  assert.equal(P.shouldCallAi({ playbook: pb, now: NOW, question: {}, callsToday: 0, dailyBudget: 5 }), true);
  assert.equal(P.shouldCallAi({ playbook: pb, now: NOW + 60 * D, question: q, callsToday: 0, dailyBudget: 5 }), true); // went stale
  assert.equal(P.shouldCallAi({ playbook: P.emptyPlaybook(), now: NOW, question: q, callsToday: 0, dailyBudget: 5 }), true);
});

test('selfCheck scores predictions and updates confidence and error metrics', () => {
  const pb = accepted(); const id = pb.items[0].id; const c0 = pb.items[0].confidence;
  const good = P.selfCheck(pb, [{ itemId: id, date: '2026-03-19', predicted: 18 }], { '2026-03-19': 18 }, NOW);
  assert.equal(good.report.hitRate, 1); assert.equal(good.report.mae, 0);
  assert.ok(good.playbook.items[0].confidence > c0);
  const bad = P.selfCheck(pb, [{ itemId: id, date: '2026-03-19', predicted: 30 }, { itemId: 'x', date: '2026-03-19', predicted: 1 }, { itemId: id, date: '2026-03-18', predicted: 1 }], { '2026-03-19': 18 }, NOW);
  assert.equal(bad.report.scored, 1); assert.equal(bad.report.skipped, 2); assert.equal(bad.report.hitRate, 0);
  assert.ok(bad.playbook.items[0].confidence < c0);
  assert.equal(bad.playbook.metrics.errors.length, 1);
  assert.equal(P.verifyChain(bad.playbook).ok, true);
  assert.equal(P.selfCheck(pb, [{ itemId: id, date: '2026-03-19', predicted: 18 }], [{ date: '2026-03-19', value: 18 }], NOW).report.scored, 1);
});

test('store: atomic write, mode 0600, round trip, no leftover tmp', () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'pb-'));
  const file = path.join(dir, 'playbook.json');
  const store = P.createStore({ file });
  assert.deepEqual(store.load(), P.emptyPlaybook());
  const pb = accepted();
  store.save(pb);
  assert.equal(fs.statSync(file).mode & 0o777, 0o600);
  assert.deepEqual(fs.readdirSync(dir), ['playbook.json']);
  assert.deepEqual(store.load(), pb);
  store.save(P.selfCheck(pb, [], {}, NOW).playbook);
  assert.equal(fs.statSync(file).mode & 0o777, 0o600);
});

test('store: failed write leaves the old file intact (rename is last)', () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'pb-'));
  const file = path.join(dir, 'playbook.json');
  P.createStore({ file }).save(accepted());
  const before = fs.readFileSync(file, 'utf8');
  const failing = { ...fs, renameSync() { throw new Error('boom'); } };
  assert.throws(() => P.createStore({ file, fs: failing }).save(P.selfCheck(accepted(), [], {}, NOW).playbook), /boom/);
  assert.equal(fs.readFileSync(file, 'utf8'), before);
});

test('hash chain detects tampering', () => {
  const pb = accepted();
  assert.equal(P.verifyChain(pb).ok, true);
  const edit = (f) => { const c = JSON.parse(JSON.stringify(pb)); f(c); return P.verifyChain(c); };
  assert.equal(edit((c) => { c.items[0].value = 40; }).ok, false);               // item edited
  assert.equal(edit((c) => { c.items[0].status = 'accepted'; c.items[0].confidence = 1; }).ok, false);
  assert.equal(edit((c) => { c.history[0].detail = 'x'; }).ok, false);           // history edited
  assert.equal(edit((c) => { c.history.shift(); }).ok, false);                   // history cut
  assert.equal(edit((c) => { c.history.pop(); }).ok, false);                     // truncated tail
  assert.equal(edit((c) => { c.history.reverse(); }).ok, false);
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'pb-'));
  const file = path.join(dir, 'playbook.json');
  const store = P.createStore({ file }); store.save(pb);
  const raw = JSON.parse(fs.readFileSync(file, 'utf8')); raw.items[0].value = 49; fs.writeFileSync(file, JSON.stringify(raw));
  assert.throws(() => store.load(), /integrity/);
  fs.writeFileSync(file, '{nope'); assert.throws(() => store.load(), /not valid JSON/);
  assert.throws(() => store.save({ ...pb, items: [] }), /refusing/);
});
