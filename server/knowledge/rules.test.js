'use strict';
const test = require('node:test');
const assert = require('node:assert');
const path = require('node:path');
const fs = require('node:fs');

const data = JSON.parse(fs.readFileSync(path.join(__dirname, 'rules.seed.json'), 'utf8'));
const FIELDS = ['id', 'condition', 'action', 'reason', 'evidence', 'source', 'needs_owner_or_datasheet'];
const LIMIT_WORDS = /\b(voltage|current|amp|cut-?off|float|bulk|charge rate|temperature|equali[sz]ation|limit)/i;

test('shape', () => {
  assert.ok(Array.isArray(data.rules) && data.rules.length > 0);
  const ids = new Set();
  for (const r of data.rules) {
    for (const f of FIELDS) assert.ok(f in r, `${r.id} missing ${f}`);
    assert.strictEqual(typeof r.needs_owner_or_datasheet, 'boolean');
    assert.ok(!ids.has(r.id), `duplicate ${r.id}`);
    ids.add(r.id);
  }
});

test('limit-related rules are flagged', () => {
  const unflagged = data.rules.filter((r) => !r.needs_owner_or_datasheet && LIMIT_WORDS.test(`${r.condition} ${r.action}`)
    && !/hard_rule/.test(r.evidence));
  // Allowed only if the action says to ask/verify and gives no number
  for (const r of unflagged) assert.ok(!/\d/.test(r.action), `${r.id} has number but is not flagged`);
  const must = ['BAT-001', 'BAT-010', 'INV-001', 'INV-002', 'INV-003'];
  for (const id of must) assert.strictEqual(data.rules.find((r) => r.id === id).needs_owner_or_datasheet, true, id);
});
