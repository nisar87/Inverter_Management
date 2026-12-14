'use strict';
const test = require('node:test');
const assert = require('node:assert');
const fs = require('fs'), os = require('os'), path = require('path');
const { Authority } = require('../authority');
const { SharedLog } = require('../shared');
const { createBreakerAlerter } = require('../breaker-alerts');
const HOST = 'host-collector-1', T0 = Date.UTC(2026, 11, 14, 6);

function boot() {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'bal-'));
  const authority = new Authority({ file: path.join(dir, 'a.jsonl') });
  authority.enroll('phone-B-0002', 'B'); authority.heartbeat('phone-B-0002', authority.generation);
  let t = T0;
  const shared = new SharedLog({ file: path.join(dir, 's.jsonl'), now: () => t, generation: () => authority.generation, intentGen: () => authority.intent.gen,
    isController: (id, g) => id === HOST && g === authority.generation });
  const al = createBreakerAlerter({ shared, authority, hostId: HOST, now: () => t });
  return { al, shared, tick: (ms) => { t += ms; }, authority };
}
const read = (shared) => { return shared.read(0, ['alert.event']); };

test('a critical sender alert becomes a phone alert; warnings do not', () => {
  const { al, shared } = boot();
  al.fromSender({ level: 'warn', code: 'send_refused', message: 'x' });
  al.fromSender({ level: 'critical', code: 'restore_failed', message: 'Automatic restore FAILED; owner must check the breaker now.' });
  const s = JSON.stringify(read(shared));
  assert.match(s, /brk_restore_failed/);
  assert.doesNotMatch(s, /send_refused/);
});

test('the same alert is not repeated inside 30 minutes, and a fault raise then clear works', () => {
  const { al, shared, tick } = boot();
  assert.equal(al.raise('breaker_fault', 'a', 'b'), true);
  tick(60_000);
  assert.equal(al.raise('breaker_fault', 'a', 'b'), false);
  al.watch({ fault: null });
  const s = JSON.stringify(read(shared));
  assert.match(s, /cleared/);
});
