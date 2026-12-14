'use strict';
// Read-mostly glue for the meter tracker and the local playbook. Both are OFF unless configured in server.env.
// Nothing here changes settings or touches the breaker.
const fs = require('fs');
const { createMeterTracker, fromJSON, alerts } = require('./meter-tracker');
const { createStore, aiNeed } = require('./playbook');
const { writeAtomic } = require('./vault');

const todayOf = (ms) => new Date(ms + 5 * 3600000).toISOString().slice(0, 10); // Pakistan date (UTC+5), same as the owner's meter reading day

function buildMeter(e, { now = Date.now } = {}) {
  if (!e.METER_ID || !e.METER_FILE) return null;
  const num = (k) => (e[k] === undefined || e[k] === '' ? undefined : Number(e[k]));
  const opts = { now: e.METER_START_DATE || todayOf(now()), meter: { id: e.METER_ID, startReading: num('METER_START_READING'), startUsed: num('METER_START_USED'),
    limit: num('METER_LIMIT'), readingDay: num('METER_READING_DAY'), startDate: e.METER_START_DATE } };
  let tracker;
  try { tracker = fromJSON(fs.readFileSync(e.METER_FILE, 'utf8'), opts); } catch (err) {
    if (err && err.code === 'ENOENT') tracker = createMeterTracker(opts); else throw err;
  }
  let lastLevel = 'ok';
  const save = () => writeAtomic(e.METER_FILE, JSON.stringify(tracker.toJSON()), 0o600);
  return {
    status() { const s = tracker.status(todayOf(now())); return { meter: tracker.meter.id, ...s, alert: alerts(lastLevel, s) }; },
    addReading(date, reading) { const r = tracker.addReading(date, reading); save(); lastLevel = tracker.status(todayOf(now())).level; return r; },
  };
}

function buildPlaybook(e, { now = Date.now } = {}) {
  if (!e.PLAYBOOK_FILE) return null;
  const store = createStore({ file: e.PLAYBOOK_FILE, now });
  return { status() { const pb = store.load(); return { items: pb.items.length, accepted: pb.items.filter((x) => x.status === 'accepted').length,
    proposed: pb.items.filter((x) => x.status === 'proposed').length, aiNeed: aiNeed(pb, now()) }; } };
}

module.exports = { buildMeter, buildPlaybook };
