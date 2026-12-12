'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const { Poller } = require('../poller');

test('fast polling updates the live reading each time but saves one history point a minute', async () => {
  let t = 1_000_000, n = 0;
  const fetchImpl = async () => ({ ok: true, status: 200, json: async () => ({ data: { PV_Watt: '100 W', Output_Load_W: String(200 + n++) + ' W' } }) });
  const samples = [];
  const p = new Poller({ apiKey: 'k', fetchImpl, now: () => t, intervalMs: 5000, onSample: (a, l) => samples.push(l) });
  for (let i = 0; i < 13; i++) { assert.equal(await p.tick(), 'ok'); t += 5000; }
  assert.equal(p.latest.data.Output_Load_W, '212 W');
  assert.equal(p.history.length, 2);
  assert.equal(samples.length, 2);
});
