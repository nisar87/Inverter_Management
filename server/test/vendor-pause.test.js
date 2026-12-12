'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { Poller } = require('../poller');

test('a vendor 403 pause is saved and a restarted poller sends nothing until it ends', async () => {
  const file = path.join(fs.mkdtempSync(path.join(os.tmpdir(), 'vp-')), 'pause.json');
  let t = 1_000_000, calls = 0;
  const f403 = async () => { calls++; return { status: 403, ok: false, headers: { get: () => null } }; };
  const lines = [];
  const a = new Poller({ apiKey: 'k', fetchImpl: f403, now: () => t, pauseFile: file, log: (m) => lines.push(m) });
  assert.equal(await a.tick(), '403'); assert.equal(calls, 1);
  assert.match(lines[0], /forbidden/);
  // restart: a new poller, same file
  const b = new Poller({ apiKey: 'k', fetchImpl: f403, now: () => t, pauseFile: file });
  assert.equal(await b.tick(), 'paused'); assert.equal(calls, 1);
  t += 66 * 60_000;
  const c = new Poller({ apiKey: 'k', fetchImpl: f403, now: () => t, pauseFile: file });
  assert.equal(await c.tick(), '403'); assert.equal(calls, 2);
});
