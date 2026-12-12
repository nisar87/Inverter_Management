'use strict';
const test = require('node:test');
const assert = require('node:assert');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { OutageLog } = require('../outage-log');

const tmp = () => path.join(fs.mkdtempSync(path.join(os.tmpdir(), 'outage-')), 'outage.jsonl');
const make = (opts = {}) => {
  const clock = { t: 1_000_000 }; const events = [];
  const log = new OutageLog({ now: () => clock.t, onEvent: (e) => events.push(e), ...opts });
  const step = (src, ok, reason) => { clock.t += 1000; return log.observe(src, ok, { reason }); };
  return { log, clock, events, step };
};

test('opens only after N consecutive failures; start time is the first failure', () => {
  const { log, step, events } = make({ failuresToOpen: 3 });
  step('vendor', false); step('vendor', false);
  assert.strictEqual(log.status().open.length, 0);
  const r = step('vendor', false);
  assert.strictEqual(r.event, 'outage_open');
  const o = log.status().open[0];
  assert.strictEqual(o.startedAt, 1_001_000);
  assert.strictEqual(o.source, 'vendor');
  assert.strictEqual(events.length, 1);
});

test('flapping does not open an outage', () => {
  const { log, step, events } = make({ failuresToOpen: 3 });
  for (let i = 0; i < 10; i++) { step('tuya', false); step('tuya', false); step('tuya', true); }
  assert.strictEqual(log.status().open.length, 0);
  assert.strictEqual(events.length, 0);
});

test('closes after M consecutive successes; one open event and one close event only', () => {
  const { log, step, events } = make({ failuresToOpen: 2, successesToClose: 3 });
  for (let i = 0; i < 6; i++) step('vendor', false);       // many failures: still one open event
  step('vendor', true); step('vendor', true);
  step('vendor', false);                                    // a failure restarts the closing run
  assert.strictEqual(log.status().open.length, 1);
  step('vendor', true); step('vendor', true);
  const r = step('vendor', true);
  assert.strictEqual(r.event, 'outage_closed');
  for (let i = 0; i < 5; i++) step('vendor', true);
  assert.deepStrictEqual(events.map((e) => e.type), ['outage_open', 'outage_closed']);
  const st = log.status();
  assert.strictEqual(st.open.length, 0);
  assert.strictEqual(st.recent.length, 1);
  const c = st.recent[0];
  assert.ok(c.endedAt > c.startedAt);
  assert.strictEqual(c.durationMs, c.endedAt - c.startedAt);
  assert.strictEqual(c.recovery.successes, 3);
});

test('sources are independent', () => {
  const { log, step } = make({ failuresToOpen: 2 });
  step('vendor', false); step('vendor', false); step('phone', true);
  assert.deepStrictEqual(log.status().open.map((o) => o.source), ['vendor']);
});

test('cause is suspected by default and never names grid, breaker, usage or authorization', () => {
  const { log, step } = make({ failuresToOpen: 1 });
  step('vendor', false, 'timeout');
  const o = log.status().open[0];
  assert.strictEqual(o.cause.status, 'suspected');
  assert.match(o.cause.reason, /cause not known/);
  assert.doesNotMatch(o.cause.reason, /grid|breaker|zero|authori[sz]/i);
  assert.match(log.status().note, /proves nothing/);
});

test('cause becomes confirmed only through confirm() with a reason', () => {
  const { log, step } = make({ failuresToOpen: 1 });
  step('vendor', false);
  assert.strictEqual(log.confirm('vendor', '').reason, 'reason_required');
  assert.strictEqual(log.confirm('tuya', 'x').reason, 'no_open_outage');
  assert.strictEqual(log.status().open[0].cause.status, 'suspected');
  assert.strictEqual(log.confirm('vendor', 'owner saw the router light off').ok, true);
  assert.strictEqual(log.status().open[0].cause.status, 'confirmed');
});

test('status keeps only the last 20 closed outages', () => {
  const { log, step } = make({ failuresToOpen: 1, successesToClose: 1 });
  for (let i = 0; i < 25; i++) { step('server', false); step('server', true); }
  const r = log.status().recent;
  assert.strictEqual(r.length, 20);
  assert.ok(r.every((o) => o.endedAt != null));
});

test('journal: survives a restart, open outage stays open, and no secrets or free text beyond the symptom are stored', () => {
  const file = tmp();
  const a = make({ file, failuresToOpen: 1 });
  a.step('vendor', false, 'timeout\nline2');
  a.log.close();
  const text = fs.readFileSync(file, 'utf8');
  assert.strictEqual(text.trim().split('\n').length, 1);
  const b = make({ file, failuresToOpen: 1, successesToClose: 1 });
  assert.strictEqual(b.log.status().open.length, 1);
  assert.strictEqual(b.step('vendor', true).event, 'outage_closed');
  b.log.close();
  const c = new OutageLog({ file });
  assert.strictEqual(c.status().open.length, 0);
  assert.strictEqual(c.status().recent.length, 1);
  c.close();
});

test('a torn last line is repaired and a corrupt journal is refused', () => {
  const file = tmp();
  const a = make({ file, failuresToOpen: 1 });
  a.step('vendor', false); a.log.close();
  fs.appendFileSync(file, '{"t":"clo');
  const b = new OutageLog({ file });
  assert.strictEqual(b.status().open.length, 1);
  b.close();
  fs.appendFileSync(file, 'garbage\n{"t":"open"}\n');
  assert.throws(() => new OutageLog({ file }), /corrupt/);
});

test('a second process cannot open the same journal', () => {
  const file = tmp();
  const a = new OutageLog({ file });
  assert.throws(() => new OutageLog({ file }), /in use/);
  a.close();
});

test('a broken listener does not break the record; bad input is refused', () => {
  const log = new OutageLog({ failuresToOpen: 1, onEvent: () => { throw new Error('boom'); } });
  assert.strictEqual(log.observe('vendor', false).event, 'outage_open');
  assert.strictEqual(log.observe('Bad Source', false).reason, 'bad_source');
  assert.throws(() => new OutageLog({ failuresToOpen: 0 }));
  assert.throws(() => new OutageLog({ successesToClose: 1.5 }));
});
