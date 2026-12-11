'use strict';
// FINAL-07: read-only questions and controller-only report evidence. Fake provider only.
const test = require('node:test');
const assert = require('node:assert/strict');
const { AiBudget } = require('../ai-budget');
const { AiAdvisor, sanitizeQuestion, evidenceFromIntelligence, parseAnswer } = require('../ai-advisor');
const { create } = require('../server');
const { hashPasscode } = require('../auth');
const { Authority } = require('../authority');

const prices = { inputUsdPerMTok: 1, outputUsdPerMTok: 4 };
class Fake { constructor(reply) { this.calls = []; this.reply = reply; } async complete(req) { this.calls.push(req); return typeof this.reply === 'function' ? this.reply(req) : this.reply; } }
const answer = (o) => ({ text: JSON.stringify(o), usage: { inputTokens: 300, outputTokens: 80 } });
const NOW = Date.UTC(2026, 11, 9, 6);
const snap = (at = NOW - 1000) => ({ schema: 1, issuedAt: at, equipment: null,
  forecast: { days: [{ date: '2026-12-10', lowKwh: 6.1, kwh: 8.4, referenceKwh: 11 }], quality: { days: 21, errorPct: 14 } },
  night: { fromMinute: 29_000_000, toMinute: 29_000_660, lowKwh: 2, typicalKwh: 2.6, highKwh: 3.2, nights: 14 },
  reserve: { requiredPct: 54, reasons: [], lowPct: 71, uncertaintyPct: 9, calibration: null }, recovery: null, plan: null, decision: null,
  maintenance: [{ id: 'panels', title: 'Clean panels', status: 'DUE', dueMs: NOW }], pump: { evidence: 'CLEAR', abnormal: [] }, reports: [] });

test('questions are bounded printable text and evidence comes only from the shared snapshot fields', () => {
  assert.equal(sanitizeQuestion('  Will the\\u0000 battery last tonight?  '.replace('\\u0000', '\u0000')), 'Will the battery last tonight?');
  assert.equal(sanitizeQuestion('x'.repeat(301)), null); assert.equal(sanitizeQuestion('ok'), null); assert.equal(sanitizeQuestion(5), null);
  const e = evidenceFromIntelligence(snap());
  assert.deepEqual(Object.keys(e).sort(), ['batteryReservePctLow', 'forecastCalibrated', 'forecastKwhRangeHigh', 'forecastKwhRangeLow', 'forecastKwhTomorrow', 'maintenanceOverdue', 'nightDemandKwhHigh', 'requiredReservePct']);
  assert.equal(e.maintenanceOverdue, true);
  assert.equal(evidenceFromIntelligence(null), null);
});

test('an answer must cite only fields it was given and has no other keys', () => {
  const data = { requiredReservePct: 54 };
  assert.ok(parseAnswer(JSON.stringify({ answer: 'Yes.', basis: ['requiredReservePct'], confidence: 'medium' }), data));
  assert.equal(parseAnswer(JSON.stringify({ answer: 'Yes.', basis: ['latitude'], confidence: 'medium' }), data), null);
  assert.equal(parseAnswer(JSON.stringify({ answer: 'Yes.', basis: [], confidence: 'medium', command: 'off' }), data), null);
  assert.equal(parseAnswer('not json', data), null);
});

test('disabled or over the cap never calls the provider; a repeated question is answered once', async () => {
  const provider = new Fake(answer({ answer: 'About 54 % should be kept.', basis: ['requiredReservePct'], confidence: 'medium' }));
  const off = new AiAdvisor({ budget: new AiBudget({ file: null, now: () => NOW }), provider, prices, enabled: false });
  assert.equal((await off.ask({ question: 'How much reserve tonight?', evidence: evidenceFromIntelligence(snap()) })).status, 'disabled');
  const zero = new AiAdvisor({ budget: new AiBudget({ file: null, now: () => NOW, capMicroUsd: 0 }), provider, prices, enabled: true });
  assert.equal((await zero.ask({ question: 'How much reserve tonight?', evidence: evidenceFromIntelligence(snap()) })).status, 'over_cap');
  assert.equal(provider.calls.length, 0);
  const a = new AiAdvisor({ budget: new AiBudget({ file: null, now: () => NOW }), provider, prices, enabled: true });
  const first = await a.ask({ question: 'How much reserve tonight?', evidence: evidenceFromIntelligence(snap()) });
  assert.equal(first.status, 'ok'); assert.equal(first.answer.basis[0], 'requiredReservePct');
  assert.equal((await a.ask({ question: 'How much reserve tonight?', evidence: evidenceFromIntelligence(snap()) })).status, 'cached');
  assert.equal(provider.calls.length, 1);
});

test('over the device routes: only the controller submits report evidence; questions use the controller snapshot, once for all phones', async () => {
  const authority = new Authority({ file: null });
  const provider = new Fake((req) => req.system.startsWith('You answer')
    ? answer({ answer: 'Keep about 54 %.', basis: ['requiredReservePct'], confidence: 'medium' })
    : answer({ summary: 'A sunny day.', findings: [] }));
  const budget = new AiBudget({ file: null, now: () => NOW });
  const advisor = new AiAdvisor({ budget, provider, prices, enabled: true });
  const { server } = create({ apiKey: 'K', passcodeHash: hashPasscode('abcdef'), authority, ai: { budget, advisor }, fetchImpl: async () => ({ ok: true, status: 200, json: async () => ({ data: {} }) }) });
  await new Promise((r) => server.listen(0, r));
  const base = `http://127.0.0.1:${server.address().port}`;
  try {
    const a = authority.enroll('phone-A-0001'), b = authority.enroll('phone-B-0002');
    const call = (tok, method, u, body) => fetch(base + u, { method, headers: { 'X-Device-Token': tok }, body: body ? JSON.stringify(body) : undefined });
    const ev = { pvKwh: 18.4, inverterLoadKwh: 11.2 };
    // A secondary phone cannot submit its own evidence.
    assert.equal((await call(b.token, 'POST', '/api/device/ai/report', { kind: 'daily', period: '2026-12-08', evidence: ev })).status, 403);
    assert.equal(provider.calls.length, 0);
    assert.equal((await call(a.token, 'POST', '/api/device/ai/report', { kind: 'daily', period: '2026-12-08', evidence: ev })).status, 200);
    assert.equal((await (await call(b.token, 'POST', '/api/device/ai/report', { kind: 'daily', period: '2026-12-08' })).json()).status, 'cached');
    // No shared snapshot yet: no question can be answered and nothing is spent.
    assert.equal((await call(b.token, 'POST', '/api/device/ai/question', { question: 'How much reserve tonight?' })).status, 409);
    authority.heartbeat('phone-A-0001', authority.generation);
    assert.equal((await call(a.token, 'POST', '/api/device/product/intelligence', { generation: authority.generation, snapshot: snap(Date.now() - 1000) })).status, 200);
    const q1 = await (await call(b.token, 'POST', '/api/device/ai/question', { question: 'How much reserve tonight?' })).json();
    assert.equal(q1.status, 'ok');
    const q2 = await (await call(a.token, 'POST', '/api/device/ai/question', { question: 'How much reserve tonight?' })).json();
    assert.equal(q2.status, 'cached');
    assert.equal(provider.calls.length, 2);           // one report, one question
  } finally { server.close(); }
});
