'use strict';
const test = require('node:test'), assert = require('node:assert');
const fs = require('fs'), os = require('os'), path = require('path');
const { createBillReader, clean } = require('../bill-reader');
const jpeg = Buffer.concat([Buffer.from([0xff, 0xd8]), Buffer.alloc(2000, 1)]).toString('base64');
const answer = (o, usage = { input_tokens: 1500, output_tokens: 120 }) => async () => ({ ok: true, text: async () => JSON.stringify({ type: 'message', usage, content: [{ type: 'text', text: JSON.stringify(o) }] }) });
const good = { readingDate: '2026-12-10', billedUnits: '412', billAmount: '18250.50', previousReading: '1000', currentReading: '1412', consumerId: '1234567890', referenceNumber: '12345678901234', meterNumber: 'AB 123456', classification: 'Protected' };
const mk = (fetchImpl, extra = {}) => createBillReader({ apiKey: 'k', model: 'claude-test-1', inUsdPerMTok: 3, outUsdPerMTok: 15, fetchImpl, ...extra });

test('is off without a key, model or prices', () => {
  assert.equal(createBillReader({ apiKey: '', model: 'claude-x', inUsdPerMTok: 1, outUsdPerMTok: 1 }), null);
  assert.equal(createBillReader({ apiKey: 'k', model: 'claude-x', inUsdPerMTok: 0, outUsdPerMTok: 1 }), null);
});
test('keeps good values, blanks values of the wrong shape', () => {
  const c = clean({ ...good, billedUnits: '4,12', consumerId: '123', readingDate: '2026-13-45', classification: 'Other', meterNumber: 'x' });
  assert.equal(c.billAmount, '18250.50'); assert.equal(c.billedUnits, null); assert.equal(c.consumerId, null);
  assert.equal(c.readingDate, null); assert.equal(c.classification, null); assert.equal(c.meterNumber, null);
});
test('reads a bill, charges real usage, never stores the photo', async () => {
  const f = path.join(fs.mkdtempSync(path.join(os.tmpdir(), 'br-')), 'l.jsonl');
  const r = mk(answer(good), { file: f });
  const out = await r.read(jpeg);
  assert.equal(out.ok, true); assert.equal(out.fields.billedUnits, '412'); assert.equal(out.found, 9);
  const st = r.status(); assert.ok(st.spentUsd > 0 && st.spentUsd < 0.01); assert.equal(st.callsToday, 1);
  assert.ok(!fs.readFileSync(f, 'utf8').includes(jpeg.slice(0, 20)));
});
test('refuses bad input before any paid call', async () => {
  let calls = 0; const r = mk(async () => { calls++; });
  assert.equal((await r.read('')).status, 400);
  assert.equal((await r.read(Buffer.from('not a jpeg at all'.repeat(100)).toString('base64'))).reason, 'not_a_small_jpeg');
  assert.equal(calls, 0);
});
test('hard monthly cap and daily limit stop the calls', async () => {
  let calls = 0; const f = async (...a) => { calls++; return answer(good)(...a); };
  const tiny = mk(f, { capUsd: 0.001 });
  assert.equal((await tiny.read(jpeg)).reason, 'monthly_cap'); assert.equal(calls, 0);
  const r = mk(f, { capUsd: 100 });
  let last; for (let i = 0; i < 21; i++) last = await r.read(jpeg);
  assert.equal(last.reason, 'daily_limit'); assert.equal(calls, 20);
});
test('a failed call that may have been charged keeps its reserved cost', async () => {
  const r = mk(async () => { throw new Error('net'); });
  const out = await r.read(jpeg); assert.equal(out.reason, 'provider_unreachable');
  assert.ok(r.status().spentUsd > 0);
  const again = await r.read(jpeg); assert.equal(again.ok, false);
});
