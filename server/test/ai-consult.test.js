'use strict';
// LAI-03: structured consultation with a fake provider only. Strict schema, bounded cautious proposals, no code or commands,
// one consultation per evidence for every phone, controller only.
const test = require('node:test');
const assert = require('node:assert/strict');
const { AiBudget } = require('../ai-budget');
const { AiAdvisor, sanitizeConsultation, parseConsultation } = require('../ai-advisor');
const { create } = require('../server');
const { hashPasscode } = require('../auth');
const { Authority } = require('../authority');

const prices = { inputUsdPerMTok: 1, outputUsdPerMTok: 4 };
const NOW = Date.UTC(2026, 11, 9, 6);
class Fake { constructor(reply) { this.calls = []; this.reply = reply; } async complete(req) { this.calls.push(req); return typeof this.reply === 'function' ? this.reply(req) : this.reply; } }
const good = (over = {}) => ({ schema: 'consult-1', interpretation: 'Night demand has run above plan on similar cold nights.', missingInformation: ['Actual battery temperature'],
  proposal: { strategy: 'SOLAR_BATTERY_THEN_GRID', demandMarginFactor: 1.2, extraReservePct: 5 }, conditions: ['Winter nights with high heater use'],
  benefits: ['Fewer nights near the floor'], drawbacks: ['Slightly more grid use'], assumptions: ['Heater use continues'],
  principles: [{ statement: 'Plan night demand from the upper end of similar nights in winter.', appliesWhen: 'Winter, same battery bank' }],
  measurements: ['Night demand against plan'], confidence: 'medium', ...over });
const reply = (o) => ({ text: JSON.stringify(o), usage: { inputTokens: 400, outputTokens: 300 } });
const req = (trigger = 'UNFAMILIAR') => ({ trigger, evidence: { nightOverUsable: 0.6, harvestOverNight: 2.1, uncertaintyPct: 9, nightHighKwh: 3.4, usableKwh: 5.7, season: 'winter',
  familiarity: 'UNFAMILIAR', latitude: 33.6, deviceId: 'x', alternatives: [{ strategy: 'GRID_ON', feasible: true, dawnLowPct: 71, gridKwhHigh: 3.4 }, { strategy: 'RM_RF', feasible: true }] } });

test('only allowlisted numbers, enums and known strategies leave the installation', () => {
  const c = sanitizeConsultation(req());
  assert.equal(c.evidence.latitude, undefined); assert.equal(c.evidence.deviceId, undefined);
  assert.equal(c.evidence.alternatives.length, 1);
  assert.equal(sanitizeConsultation({ ...req(), trigger: 'CLOSE_BREAKER' }), null);
  assert.equal(sanitizeConsultation({ trigger: 'UNFAMILIAR', evidence: { season: 'winter' } }), null);
});

test('replies must match the versioned schema and stay in the cautious bounds; code and links are refused', () => {
  assert.ok(parseConsultation(JSON.stringify(good())));
  assert.equal(parseConsultation(JSON.stringify(good({ schema: 'consult-2' }))), null);
  assert.equal(parseConsultation(JSON.stringify(good({ proposal: { strategy: 'GRID_ON', demandMarginFactor: 0.8, extraReservePct: null } }))), null);
  assert.equal(parseConsultation(JSON.stringify(good({ proposal: { strategy: 'GRID_ON', demandMarginFactor: null, extraReservePct: 40 } }))), null);
  assert.equal(parseConsultation(JSON.stringify(good({ proposal: { strategy: 'OPEN_BREAKER', demandMarginFactor: null, extraReservePct: null } }))), null);
  assert.equal(parseConsultation(JSON.stringify(good({ measurements: ['Run adb shell setprop x'] }))), null);
  assert.equal(parseConsultation(JSON.stringify(good({ interpretation: 'see https://example.com' }))), null);
  assert.equal(parseConsultation(JSON.stringify({ ...good(), command: 'off' })), null);
});

test('one paid consultation per evidence; an invalid reply is paid for but never kept', async () => {
  const provider = new Fake(reply(good()));
  const a = new AiAdvisor({ budget: new AiBudget({ file: null, now: () => NOW }), provider, prices, enabled: true });
  assert.equal((await a.consult(req())).status, 'ok');
  assert.equal((await a.consult(req())).status, 'cached');
  assert.equal(provider.calls.length, 1);
  const bad = new AiAdvisor({ budget: new AiBudget({ file: null, now: () => NOW }), provider: new Fake(reply(good({ schema: 'x' }))), prices, enabled: true });
  assert.equal((await bad.consult(req())).status, 'rejected_output');
  const off = new AiAdvisor({ budget: new AiBudget({ file: null, now: () => NOW }), provider, prices, enabled: false });
  assert.equal((await off.consult(req())).status, 'disabled');
});

test('over the device route only the controller consults', async () => {
  const authority = new Authority({ file: null });
  const provider = new Fake(reply(good()));
  const budget = new AiBudget({ file: null, now: () => NOW });
  const advisor = new AiAdvisor({ budget, provider, prices, enabled: true });
  const { server } = create({ apiKey: 'K', passcodeHash: hashPasscode('abcdef'), authority, ai: { budget, advisor }, fetchImpl: async () => ({ ok: true, status: 200, json: async () => ({ data: {} }) }) });
  await new Promise((r) => server.listen(0, r));
  const base = `http://127.0.0.1:${server.address().port}`;
  try {
    const a = authority.enroll('phone-A-0001'), b = authority.enroll('phone-B-0002');
    const call = (tok, body) => fetch(base + '/api/device/ai/consult', { method: 'POST', headers: { 'X-Device-Token': tok }, body: JSON.stringify(body) });
    assert.equal((await call(b.token, req())).status, 403);
    const r = await call(a.token, req()); assert.equal(r.status, 200);
    assert.equal((await r.json()).consultation.response.proposal.demandMarginFactor, 1.2);
    assert.equal(provider.calls.length, 1);
  } finally { server.close(); }
});

// LAI-FINAL-01: consult-2 — principles beyond night demand, still bounded, still never commands.
const { parseConsultation2, PRINCIPLES, TRIGGERS } = require('../ai-advisor');
const good2 = (over = {}) => ({ schema: 'consult-2', interpretation: 'Solar has been below forecast on clear days; the array may be soiled.', missingInformation: ['Panel cleaning date'],
  proposals: [{ principle: 'SOLAR_RELIANCE', values: { harvestFactor: 0.85 }, appliesWhen: 'Until the array output recovers' },
    { principle: 'CHARGE_RECOVERY', values: { recoveryReservePct: 5 }, appliesWhen: 'After long outages' }],
  conditions: ['Clear days'], benefits: ['Fewer evenings below plan'], drawbacks: ['More grid in the evening'], assumptions: ['Forecast is unbiased'],
  principles: [{ statement: 'Count on less solar when measured harvest stays below the forecast.', appliesWhen: 'Repeated shortfall on clear days' }],
  measurements: ['Daily harvest against forecast'], confidence: 'medium', ...over });

test('consult-2: bounded principles of every kind; out-of-range, unknown, duplicated or command-like proposals are refused', () => {
  assert.ok(parseConsultation2(JSON.stringify(good2())));
  for (const [name, b] of Object.entries(PRINCIPLES)) {
    const values = Object.fromEntries(Object.entries(b).map(([k, [lo, hi]]) => [k, (lo + hi) / 2]));
    assert.ok(parseConsultation2(JSON.stringify(good2({ proposals: [{ principle: name, values, appliesWhen: 'x' }] }))), name);
    const above = Object.fromEntries(Object.entries(b).map(([k, [, hi]]) => [k, hi + 0.5]));
    assert.equal(parseConsultation2(JSON.stringify(good2({ proposals: [{ principle: name, values: above, appliesWhen: 'x' }] }))), null, name + ' above');
  }
  assert.equal(parseConsultation2(JSON.stringify(good2({ proposals: [{ principle: 'CHARGE_CURRENT', values: { amps: 40 }, appliesWhen: 'x' }] }))), null);
  assert.equal(parseConsultation2(JSON.stringify(good2({ proposals: [{ principle: 'USABLE_CAPACITY', values: { capacityFactor: 1.2 }, appliesWhen: 'x' }] }))), null);
  assert.equal(parseConsultation2(JSON.stringify(good2({ proposals: [{ principle: 'SOLAR_RELIANCE', values: { harvestFactor: 0.9, extra: 1 }, appliesWhen: 'x' }] }))), null);
  const dup = good2().proposals[0];
  assert.equal(parseConsultation2(JSON.stringify(good2({ proposals: [dup, dup] }))), null);
  assert.equal(parseConsultation2(JSON.stringify(good2({ interpretation: 'run sudo reboot' }))), null);
  assert.equal(parseConsultation2(JSON.stringify(good2({ schema: 'consult-1' }))), null);
});

test('consult-2 over the advisor: daytime evidence and the phone\'s triggers are accepted; one paid call per evidence', async () => {
  for (const t of ['REPEATEDLY_INEFFECTIVE', 'BATTERY_BEHAVIOUR', 'ABNORMAL_DEMAND', 'EQUIPMENT_PERFORMANCE', 'IMPROVEMENT_OPPORTUNITY', 'RECOVERY', 'KNOWLEDGE_DRIFT']) assert.ok(TRIGGERS.has(t), t);
  const provider = new Fake(reply(good2()));
  const a = new AiAdvisor({ budget: new AiBudget({ file: null, now: () => NOW }), provider, prices, enabled: true });
  const day = { schema: 'consult-2', trigger: 'EQUIPMENT_PERFORMANCE', evidence: { forecastLowKwh: 14, actualHarvestKwh: 9.5, harvestOverForecast: 0.68, shortfallDays: 5,
    judgedDays: 7, period: 'midday', hourOfDay: 13, season: 'winter', currentPrinciples: [{ principle: 'NIGHT_DEMAND', values: { demandMarginFactor: 1.1, extraReservePct: 0 } },
      { principle: 'NIGHT_DEMAND', values: { demandMarginFactor: 3, extraReservePct: 0 } }], deviceId: 'x' } };
  const clean = sanitizeConsultation(day);
  assert.equal(clean.schema, 'consult-2'); assert.equal(clean.evidence.deviceId, undefined); assert.equal(clean.evidence.currentPrinciples.length, 1);
  const r = await a.consult(day);
  assert.equal(r.status, 'ok'); assert.equal(r.consultation.response.proposals.length, 2);
  assert.match(provider.calls[0].system, /SOLAR_RELIANCE/);
  assert.equal((await a.consult(day)).status, 'cached'); assert.equal(provider.calls.length, 1);
  const wrong = new AiAdvisor({ budget: new AiBudget({ file: null, now: () => NOW }), provider: new Fake(reply(good())), prices, enabled: true });
  assert.equal((await wrong.consult(day)).status, 'rejected_output', 'a consult-1 reply to a consult-2 request is not kept');
});

test('the last quarter of the monthly allowance is kept for safety-relevant and equipment consultations', async () => {
  const { ESSENTIAL_TRIGGERS } = require('../ai-advisor');
  const budget = new AiBudget({ file: null, now: () => NOW, capMicroUsd: 20_000 });
  const provider = new Fake(reply(good2()));
  const a = new AiAdvisor({ budget, provider, prices, enabled: true });
  const ask = (trigger, n) => a.consult({ schema: 'consult-2', trigger, evidence: { forecastLowKwh: 10 + n, actualHarvestKwh: 7, shortfallDays: 5, judgedDays: 7, period: 'midday' } });
  let routine = 0, n = 0;
  for (; n < 40; n++) { const r = await ask('SEASON_CHANGE', n); if (r.status !== 'ok') { assert.equal(r.status, 'deferred_for_priority'); break; } routine++; }
  assert.ok(routine > 0 && budget.spent() <= budget.cap * 0.75 + 1, 'routine consultations stop at three quarters');
  assert.ok(!ESSENTIAL_TRIGGERS.has('SEASON_CHANGE'));
  assert.equal((await ask('NEW_EQUIPMENT', n + 1)).status, 'ok', 'an equipment change still gets its consultation');
  assert.ok(budget.spent() <= budget.cap, 'the cap itself is never exceeded');
});

test('an answer a little too long is trimmed, not thrown away; bad numbers still fail', () => {
  const long = good2({ measurements: ['a', 'b', 'c', 'd', 'e', 'f'], conditions: ['word '.repeat(60)], interpretation: 'x '.repeat(400) });
  const r = parseConsultation2(JSON.stringify(long));
  assert.ok(r); assert.equal(r.measurements.length, 5); assert.ok(r.conditions[0].length <= 200); assert.ok(r.interpretation.length <= 600);
  assert.equal(parseConsultation2(JSON.stringify(good2({ measurements: ['a', 'b', 'c', 'd', 'e', 'f'], proposals: [{ principle: 'NIGHT_DEMAND', values: { demandMarginFactor: 3, extraReservePct: 5 }, appliesWhen: 'x' }] }))), null);
});
