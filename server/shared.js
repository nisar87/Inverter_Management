'use strict';
// Shared installation state for several phones: one ordered, versioned, idempotent event log on the host.
// The master (controller) phone is the only collector of telemetry and the only executor of commands. Any enrolled phone may
// record meter, bill, maintenance and preference facts and may REQUEST a manual operation. A request is a record, not an
// action: it passes through separate steps (submitted, authorized, executed, read back, confirmed) and every step after
// submission is refused unless the master still holds the controller generation the request was authorized under.
// Nothing here operates equipment.
const fs = require('fs');
const path = require('path');
const { acquireLock, loadAndRepair, appendDurable } = require('./journal');
const {ledgerStamp}=require('./finance-projection');
const {prospectiveRecord}=require('./intensive-outcomes');

const ID = /^[A-Za-z0-9_-]{1,64}$/;
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
const DATE = /^\d{4}-\d{2}-\d{2}$/;
const KEY = /^[A-Za-z][A-Za-z0-9_.]{0,39}$/;
const MAX_EVENTS = 200_000;                     // retained events; compaction keeps the log far below this
const COMPACT_AT = 100_000;
const DAY = 86_400_000;
const OPEN_MS = 5 * 60_000;                     // an unclaimed request lapses
const AUTH_MS = 60_000;                         // an authorization that is not executed lapses
const EXEC_MS = 5 * 60_000;                     // an execution with no result becomes uncertain, never "done"
const PAGE = 200;
const OP_TAIL_MAX = 60_000;                     // operation ids remembered past compaction
const monoNow = () => Number(process.hrtime.bigint() / 1_000_000n);
const GRANT_MS = 10_000;                        // an execution grant is good for seconds, then the phone must not touch the breaker
const SAME_OBSERVATION_MS = 30 * 60_000;        // an unchanged counter is stored again after this long, so freshness stays provable
const ms = (v) => Number.isSafeInteger(v) && v >= 1_000_000_000_000 && v <= 4_000_000_000_000;
const units = (v) => Number.isSafeInteger(v) && v >= 0 && v <= 10_000_000;            // hundredths of a kWh (legacy types)
const nat = (v, max = 4_000_000_000) => Number.isSafeInteger(v) && v >= 0 && v <= max;
const str = (v, n) => typeof v === 'string' && v.length >= 1 && v.length <= n && !/[\u0000-\u001f]/.test(v);
const text = (v, n) => typeof v === 'string' && v.length <= n && !/[\u0000-\u001f]/.test(v);
const only = (p, keys) => p && typeof p === 'object' && !Array.isArray(p) && Object.keys(p).every((k) => keys.includes(k));
const scalar = (v) => v === null || typeof v === 'boolean' || (typeof v === 'number' && Number.isFinite(v)) || (typeof v === 'string' && v.length <= 120 && !/[\u0000-\u001f]/.test(v));
const isDate = (v) => typeof v === 'string' && /^\d{4}-\d{2}-\d{2}$/.test(v) && !Number.isNaN(Date.parse(v + 'T00:00:00Z'));
/** Shared installation settings: an exact list, each with its own type and range. Anything else (a key, a token, a made-up name) is refused. */
const num = (lo, hi) => (v) => /^-?\d{1,9}(\.\d{1,6})?$/.test(v) && Number(v) >= lo && Number(v) <= hi;
const CSV = (v) => /^[0-9A-Za-z:;,._ -]{0,160}$/.test(v);
const PREFS = {
  rate: num(0, 10_000), capacity_w: num(100, 100_000), panel_w: num(100, 100_000), lat: num(-90, 90), lon: num(-180, 180),
  reading_day: num(1, 31), switch_a: num(0, 100_000), switch_b: num(0, 100_000), pump_month: num(0, 100_000),
  warn_levels: CSV, reminder_times: CSV, ai_auto: (v) => v === 'true' || v === 'false',
};
const BILL_FIELDS = { readingDate: isDate, units: (v) => nat(v, 10_000_000), amount: (v) => nat(v, 100_000_000_000), previous: (v) => v === null || nat(v, 10_000_000), current: (v) => v === null || nat(v, 10_000_000),
  classification: (v) => str(v, 40), fpa: (v) => v === null || nat(v, 100_000_000_000), taxes: (v) => v === null || nat(v, 100_000_000_000), fees: (v) => v === null || nat(v, 100_000_000_000), subsidy: (v) => v === null || nat(v, 100_000_000_000) };
const billDetails = (d) => d && typeof d === 'object' && !Array.isArray(d) && Object.keys(d).every((k) => k in BILL_FIELDS && BILL_FIELDS[k](d[k])) && 'readingDate' in d && 'units' in d && 'amount' in d;
/** A bounded flat map of scalars (and short scalar lists): bill details, status snapshots. Never nested objects. */
const flat = (m, maxKeys, maxBytes) => m && typeof m === 'object' && !Array.isArray(m) && Object.keys(m).length <= maxKeys && JSON.stringify(m).length <= maxBytes &&
  Object.entries(m).every(([k, v]) => KEY.test(k) && (scalar(v) || (Array.isArray(v) && v.length <= 16 && v.every(scalar))));

// Exact typed telemetry allowlist. Optional evidence stays absent/null;
// unknown keys, numeric strings and malformed booleans are refused.
const ranges = {
  acVolt:[0,5000],acFreq:[0,200],acWatt:[0,150000],acAmp:[0,500],
  outVolt:[0,5000],outFreq:[0,200],pvVolt:[0,5000],pvWatt:[0,150000],pvAmp:[0,500],pvEff:[0,100],
  temp1:[-40,125],temp2:[-40,125],fan:[0,100],loadW:[0,150000],loadVA:[0,150000],loadPct:[0,100],loadA:[0,500],
  battVolt:[0,500],battPct:[0,100],chgA:[0,500],chgW:[0,150000],disA:[0,500],disW:[0,150000],
  oChgA:[0,500],oDisA:[0,500],oBattV:[0.000001,500],oSoc:[0,100],oPvW:[0,150000],oLoadW:[0,150000],oAcW:[0,150000]
};
const observedKeys=new Set(['oChgA','oDisA','oBattV','oSoc','oPvW','oLoadW','oAcW']);
const inRange=(v,lo,hi)=>typeof v==='number' && Number.isFinite(v) && v>=lo && v<=hi;
const fieldList=(v,max)=>Array.isArray(v) && v.length<=max && new Set(v).size===v.length && v.every(x=>str(x,100));
const statusFields=[...Object.keys(ranges),'mode','error','chargeMode','lastUpdate','updateAgeMin','fetchedAt','acKnown','missing','alertMissing','oTemps'];
const validStatus=(s)=>only(s,statusFields) && JSON.stringify(s).length<=6000 && Object.entries(s).every(([k,v])=>{
  if(Object.prototype.hasOwnProperty.call(ranges,k))return (observedKeys.has(k) && v===null) || inRange(v,...ranges[k]);
  if(['mode','error','chargeMode','lastUpdate'].includes(k))return text(v,100);
  if(k==='updateAgeMin')return Number.isSafeInteger(v) && v>=-1 && v<=100000000;
  if(k==='fetchedAt')return ms(v);
  if(k==='acKnown')return typeof v==='boolean';
  if(k==='missing')return fieldList(v,16);
  if(k==='alertMissing')return v===null || fieldList(v,32);
  if(k==='oTemps')return Array.isArray(v) && v.length<=8 && v.every(x=>inRange(x,-40,125));
  return false;
});
const validBreaker=(b)=>only(b,['fresh','readAtMs','closed','watts']) && typeof b.fresh==='boolean' &&
  Number.isSafeInteger(b.readAtMs) && b.readAtMs>=0 && b.readAtMs<=4_000_000_000_000 &&
  (b.closed===undefined || b.closed===null || typeof b.closed==='boolean') &&
  (b.watts===undefined || b.watts===null || inRange(b.watts,0,150000));
const TERMINAL = new Set(['CONFIRMED', 'REJECTED', 'CANCELLED', 'EXPIRED', 'ABANDONED', 'REVIEWED']);
const NEEDS_REVIEW = 'UNCONFIRMED';

// type -> { col, who(p), natural(p)|null  insert-once fact, conflict if it differs,
//           upsert(p)|null  latest value for a key wins, lww  no expected revision needed, check(p) }
const TYPES = {
  // ---- legacy narrow types (kept so existing records and clients stay valid)
  'meter.select': { col: 'meterSel', check: (p) => only(p, ['meterId']) && ID.test(p.meterId) },
  'meter.observation': { col: 'meter', natural: (p) => `${p.meterId}@${p.atMs}`, check: (p) => only(p, ['meterId', 'atMs', 'hundredths']) && ID.test(p.meterId) && ms(p.atMs) && units(p.hundredths) },
  'meter.anchor': { col: 'meter', natural: (p) => `${p.meterId}:${p.kind}@${p.atMs}`, check: (p) => only(p, ['meterId', 'kind', 'atMs', 'hundredths']) && ID.test(p.meterId) && ['calendar', 'billing'].includes(p.kind) && ms(p.atMs) && units(p.hundredths) },
  'meter.correction': { col: 'meter', check: (p) => only(p, ['meterId', 'atMs', 'hundredths', 'note']) && ID.test(p.meterId) && ms(p.atMs) && units(p.hundredths) && (p.note === undefined || str(p.note, 200)) },
  'meter.bill': { col: 'meter', natural: (p) => `${p.meterId}#${p.periodEnd}`, check: (p) => only(p, ['meterId', 'periodStart', 'periodEnd', 'units', 'protectedUnits']) && ID.test(p.meterId) && ms(p.periodStart) && ms(p.periodEnd) && p.periodEnd > p.periodStart && units(p.units) && (p.protectedUnits === undefined || units(p.protectedUnits)) },
  'maintenance.task': { col: 'maintenance', lww: true, check: (p) => only(p, ['taskId', 'title', 'dueMs']) && ID.test(p.taskId) && str(p.title, 120) && ms(p.dueMs) },
  'maintenance.complete': { col: 'maintenance', natural: (p) => `${p.taskId}@${p.doneAtMs}`, check: (p) => only(p, ['taskId', 'doneAtMs', 'note']) && ID.test(p.taskId) && ms(p.doneAtMs) && (p.note === undefined || str(p.note, 300)) },
  // `equipment` is the opaque installation-wide identity of the equipment epoch the write was aimed at (CP1-02). Optional for old clients.
  'command.begin': { col: 'command', who: () => 'controller', check: (p) => only(p, ['commandId', 'key', 'from', 'to', 'equipment']) && ID.test(p.commandId) && str(p.key, 64) && str(p.from, 64) && str(p.to, 64) && (p.equipment === undefined || ID.test(p.equipment)) },
  'command.finish': { col: 'command', who: () => 'controller', check: (p) => only(p, ['commandId', 'outcome']) && ID.test(p.commandId) && ['CONFIRMED', 'UNCONFIRMED', 'REJECTED'].includes(p.outcome) },
  // Evidence-based recovery of an uncertain write by the CURRENT controller, which need not be the phone that began it (CP1-01):
  // the original requester, operation identity and uncertainty are kept; the review records only what a fresh reading showed.
  'command.review': { col: 'command', who: () => 'controller', check: (p) => only(p, ['commandId', 'observed', 'equipment']) && ID.test(p.commandId) && str(p.observed, 64) && (p.equipment === undefined || ID.test(p.equipment)) },

  // Installation-wide equipment identity (CP1-04): a new epoch begins only with the first identity or a recorded physical
  // replacement, never with a credential rotation or a controller transfer. Recorded by the controller only.
  'equipment.epoch': { col: 'equipment', who: () => 'controller', natural: (p) => `${p.kind}|${p.epochId}`,
    check: (p) => only(p, ['kind', 'epochId', 'reason', 'atMs']) && ['inverter', 'breaker', 'array'].includes(p.kind) && /^[a-f0-9]{32}$/.test(p.epochId) &&
      ['initial', 'replacement'].includes(p.reason) && ms(p.atMs) },

  // The equipment book (GAP-18): written by the controller only, replicated to every phone. An asset is upserted by id and its
  // revision never goes back; a service record is one fact.
  // LAI-11: the controller's permanent knowledge, replicated so every phone holds it and a new controller continues from it.
  // One row of experience, knowledge, consultation or equipment profile per key; a newer copy (by updatedAt) replaces an older one.
  // Opaque to the server apart from size and shape; written by the current controller only.
  'knowledge.row': { col: 'knowledge', who: () => 'controller', upsert: (p) => `${p.table}|${p.key}`,
    check: (p) => only(p, ['table', 'key', 'updatedAt', 'row']) && ['experience_episode', 'knowledge_item', 'ai_consultation', 'equipment_profile'].includes(p.table) &&
      str(p.key, 200) && p.key.length > 0 && Number.isSafeInteger(p.updatedAt) && p.updatedAt >= 0 && p.row !== null && typeof p.row === 'object' && !Array.isArray(p.row) &&
      JSON.stringify(p.row).length <= 24_000 },
  'equipment.asset': { col: 'equipBook', who: () => 'controller', upsert: (p) => p.assetId,
    check: (p) => only(p, ['assetId', 'kind', 'revision', 'label', 'purchasedOn', 'installedOn', 'warrantyUntil', 'purchaseCost', 'createdAt', 'retiredOn', 'replacedById']) &&
      UUID.test(p.assetId) && /^[A-Z_]{2,24}$/.test(p.kind) && Number.isSafeInteger(p.revision) && p.revision >= 1 && str(p.label, 80) &&
      ['purchasedOn', 'installedOn', 'warrantyUntil', 'retiredOn'].every((k) => p[k] === null || DATE.test(p[k])) &&
      (p.purchaseCost === null || nat(p.purchaseCost, 10_000_000_000)) && ms(p.createdAt) && (p.replacedById === null || UUID.test(p.replacedById)) },
  'equipment.record': { col: 'equipBook', who: () => 'controller', natural: (p) => p.id,
    check: (p) => only(p, ['id', 'assetId', 'type', 'date', 'note', 'cost', 'relatedIssueId', 'recordedAt']) && UUID.test(p.id) && UUID.test(p.assetId) &&
      /^[A-Z_]{2,32}$/.test(p.type) && DATE.test(p.date) && typeof p.note === 'string' && p.note.length <= 300 &&
      (p.cost === null || nat(p.cost, 10_000_000_000)) && (p.relatedIssueId === null || (typeof p.relatedIssueId === 'string' && p.relatedIssueId.length <= 64)) && ms(p.recordedAt) },

  // FINAL-02: the owner acknowledged an alert on one phone; every phone stops showing it. One fact per alert.
  'alert.ack': { col: 'alert', natural: (p) => p.alertId, check: (p) => only(p, ['alertId']) && ID.test(p.alertId) },

  // The owner's explicit, audited budget exception (GAP-07, AUD-10): one meter, a short time, a ceiling no higher than 200 kWh.
  // Any of the owner's phones may open or close it; it changes only the budget check of the owner's own manual ON.
  'budget.exception': { col: 'budget', natural: (p) => p.exceptionId,
    check: (p) => only(p, ['exceptionId', 'meter', 'upToHundredths', 'reason', 'openedAtMs', 'expiresAtMs', 'accountEpoch', 'periodStart']) && /^[A-Za-z0-9_-]{8,64}$/.test(p.exceptionId) &&
      (p.accountEpoch === undefined || /^[a-f0-9]{32}$/.test(p.accountEpoch)) && (p.periodStart === undefined || DATE.test(p.periodStart)) &&
      (p.meter === 0 || p.meter === 1) && Number.isSafeInteger(p.upToHundredths) && p.upToHundredths > 17_000 && p.upToHundredths <= 20_000 &&
      str(p.reason, 200) && ms(p.openedAtMs) && ms(p.expiresAtMs) && p.expiresAtMs > p.openedAtMs && p.expiresAtMs - p.openedAtMs <= 48 * 3_600_000 },
  'budget.exception.close': { col: 'budget', natural: (p) => p.exceptionId,
    check: (p) => only(p, ['exceptionId']) && /^[A-Za-z0-9_-]{8,64}$/.test(p.exceptionId) },

  // An alert the master raised or cleared (GAP-04, AUD-08): every phone of the installation shows the same alert, not only the master.
  // First-hand: recorded by the controller only; one fact per alert id.
  'alert.event': { col: 'alert', who: () => 'controller', natural: (p) => p.alertId,
    check: (p) => only(p, ['alertId', 'rule', 'state', 'atMs', 'title', 'text']) && ID.test(p.alertId) && /^[a-z0-9_]{1,32}$/.test(p.rule) &&
      ['raised', 'cleared'].includes(p.state) && ms(p.atMs) && str(p.title, 120) && str(p.text, 400) },

  // The owner's confirmation that readings and daily totals in a date range came from the installation's current equipment (CP1-04).
  // One fact, the same on every phone; each phone applies it to its own records. Confirming never changes the equipment identity.
  'history.confirm': { col: 'history', natural: (p) => `${p.kind}|${p.equipment}|${p.from}|${p.to}`,
    check: (p) => only(p, ['kind', 'equipment', 'from', 'to']) && ['inverter', 'breaker'].includes(p.kind) && /^[a-f0-9]{32}$/.test(p.equipment) &&
      /^\d{4}-\d{2}-\d{2}$/.test(p.from) && /^\d{4}-\d{2}-\d{2}$/.test(p.to) && p.from <= p.to },

  // A provider cooldown (HTTP 429/403 or an exhausted budget) belongs to the installation, not to the phone that met it (CP1-06).
  // Recorded at once by the controller, journaled so a server restart keeps it, and enforced on the monotonic clock.
  // Order-free: cooldowns combine by maximum, so no expected revision is needed.
  'provider.cooldown': { col: 'provider', who: () => 'controller', append: true,
    check: (p) => only(p, ['durationMs', 'reason']) && Number.isSafeInteger(p.durationMs) && p.durationMs >= 1 && p.durationMs <= 3_900_000 &&
      ['rate_limited', 'forbidden', 'budget'].includes(p.reason) },

  // ---- full-fidelity rows mirroring the phone's own tables (source, generation, quality, billing dates, original values)
  'meter.row': {
    col: (p) => (p.kind === 'selection' ? 'meterSel' : 'meter'),
    who: (p) => (p.kind === 'observation' || p.kind === 'source' ? 'controller' : 'any'),
    natural: (p) => p.kind==='selection' && p.selectionId ? `selection|${p.selectionId}` :
        p.kind==='observation' && p.selectionId ? `observation|${p.atMs}|${p.selectionId}` : `${p.kind}|${p.meter}|${p.atMs}|${p.generation}`,
    check: (p) => only(p, ['meter', 'kind', 'atMs', 'value', 'generation', 'periodStart', 'uncertainty', 'source', 'quality', 'selectionId']) &&
      nat(p.meter + 1, 2) && ['observation', 'selection', 'source', 'bill', 'plan', 'anchor', 'correction', 'reconcile', 'physical'].includes(p.kind) && ms(p.atMs) && nat(p.value, 1_000_000_000) &&
      nat(p.generation, 4_000_000_000_000) && (p.periodStart === undefined || text(p.periodStart, 80)) && (p.uncertainty === undefined || nat(p.uncertainty, 1_000_000_000)) &&
      (p.source === undefined || ID.test(p.source)) && (p.quality === undefined || str(p.quality, 24)) &&
      (p.selectionId===undefined || (typeof p.selectionId==='string' && /^sel-[0-9a-f]{32}$/.test(p.selectionId) &&
        ((p.kind==='selection' && p.generation===0 && p.value===0 && p.periodStart===p.selectionId) ||
          (p.kind==='observation' && p.generation>0 && p.generation<=p.atMs)))),
  },
  // A confirmed bill is recorded by the controller only (AUD-05): one writer per installation, so an old or secondary client cannot
  // bypass the controller's review. Revisions must follow their exact predecessor (checked in write()).
  'bill.record': {
    // FINAL-05: a bill belongs to the account bound to its meter when it was confirmed (`accountEpoch`); bills of a retired account
    // keep their own history and predecessor chain. `accountEpoch` is absent only while the meter has no bound account.
    col: 'bill', who: () => 'controller', natural: (p) => `${p.meter}|${p.accountEpoch || '-'}|${p.readingDate}|${p.revision}`,
    check: (p) => only(p, ['meter', 'revision', 'readingDate', 'savedAt', 'provenance', 'details', 'accountEpoch']) && nat(p.meter, 1) && nat(p.revision, 100_000) && p.revision >= 1 &&
      (p.accountEpoch === undefined || /^[a-f0-9]{32}$/.test(p.accountEpoch)) &&
      isDate(p.readingDate) && ms(p.savedAt) && str(p.provenance, 40) && billDetails(p.details) && p.details.readingDate === p.readingDate,
  },
  'maint.row': {
    col: 'maintenance', natural: (p) => `${p.task}|${p.atMs}|${p.kind}`,
    check: (p) => only(p, ['task', 'atMs', 'kind', 'dueDate', 'intervalDays', 'lastChecked', 'outcome', 'reason', 'note', 'profile']) && str(p.task, 40) && ms(p.atMs) && str(p.kind, 24) &&
      text(p.dueDate, 10) && nat(p.intervalDays, 3650) && text(p.lastChecked, 10) && text(p.outcome, 40) && text(p.reason, 300) && text(p.note, 500) && text(p.profile, 80),
  },
  'day.row': {
    col: 'day', upsert: (p) => p.date, who: () => 'controller',   // first-hand measurements: only the master may record them
    // `equipment`: the inverter identity that measured the day (CP1-04); optional for old clients and unknown days.
    check: (p) => only(p, ['date', 'pv', 'pvBatt', 'gridBatt', 'battLoad', 'gridLoad', 'outLoad', 'peakPv', 'peakLoad', 'equipment']) && /^\d{4}-\d{2}-\d{2}$/.test(p.date) &&
      (p.equipment === undefined || /^[a-f0-9]{32}$/.test(p.equipment)) &&
      ['pv', 'pvBatt', 'gridBatt', 'battLoad', 'gridLoad', 'outLoad', 'peakPv', 'peakLoad'].every((k) => typeof p[k] === 'number' && Number.isFinite(p[k]) && p[k] >= 0 && p[k] < 1_000_000),
  },
  'pref.set': { col: 'pref', lww: true, upsert: (p) => p.key, check: (p) => only(p, ['key', 'value']) && Object.prototype.hasOwnProperty.call(PREFS, p.key) && typeof p.value === 'string' && PREFS[p.key](p.value) },
  // Actual switching only, written by the master after the breaker's own read-back. Simulated decisions have no type here.
  'grid.switch': {
    col: 'timeline', who: () => 'controller', natural: (p) => (p.requestId ? `req|${p.requestId}` : `${p.atMs}|${p.action}`),
    check: (p) => only(p, ['atMs', 'source', 'action', 'solarW', 'reason', 'result', 'requestId', 'intent', 'grantId', 'changed']) && (p.changed === undefined || typeof p.changed === 'boolean') && ms(p.atMs) && ['AUTO', 'MANUAL'].includes(p.source) &&
      ['ON', 'OFF'].includes(p.action) && (p.solarW === null || (typeof p.solarW === 'number' && Number.isFinite(p.solarW) && p.solarW >= 0 && p.solarW < 100_000)) &&
      str(p.reason, 120) && ['CONFIRMED', 'UNCONFIRMED'].includes(p.result) && (p.requestId === undefined || ID.test(p.requestId)) && (p.grantId === undefined || ID.test(p.grantId)) && (p.intent === undefined || ['AUTO', 'KEEP_ON', 'KEEP_OFF'].includes(p.intent)),
  },

  // ---- command requests: separate submit / authorize / execute / read back / confirm
  // Only the grid breaker can be requested, and only ON or OFF. Inverter settings are never requested through this log (a phone that
  // is the master writes them itself under the command lease), so any other kind, target or value is malformed.
  'request.submit': { col: 'request', check: (p) => only(p, ['requestId', 'kind', 'target', 'value']) && ID.test(p.requestId) && p.kind === 'grid' && p.target === 'grid' && ['ON', 'OFF'].includes(p.value) },
  'request.authorize': { col: 'request', who: () => 'controller', check: (p) => only(p, ['requestId']) && ID.test(p.requestId) },
  'request.execute': { col: 'request', who: () => 'controller', check: (p) => only(p, ['requestId']) && ID.test(p.requestId) },
  'request.readback': { col: 'request', who: () => 'controller', check: (p) => only(p, ['requestId', 'observed', 'grantId']) && ID.test(p.requestId) && ['ON', 'OFF', 'UNKNOWN'].includes(p.observed) && ID.test(p.grantId || '') },
  'request.confirm': { col: 'request', who: () => 'controller', check: (p) => only(p, ['requestId', 'outcome', 'reason']) && ID.test(p.requestId) && ['CONFIRMED', 'UNCONFIRMED', 'REJECTED'].includes(p.outcome) && (p.reason === undefined || str(p.reason, 80)) },
  'request.review': { col: 'request', who: () => 'controller', check: (p) => only(p, ['requestId', 'observed']) && ID.test(p.requestId) && ['ON', 'OFF', 'UNKNOWN'].includes(p.observed) },
  'request.cancel': { col: 'request', check: (p) => only(p, ['requestId']) && ID.test(p.requestId) },
  // Written only by the server itself when a request or command lapses, or when its authority ends.
  'sys.lapse': { col: 'request', system: true, check: (p) => only(p, ['requestId', 'state', 'why']) && ID.test(p.requestId) && ['EXPIRED', 'ABANDONED', NEEDS_REVIEW].includes(p.state) && str(p.why, 40) },
};

const canon = (v) => JSON.stringify(v, (k, x) => (x && typeof x === 'object' && !Array.isArray(x) ? Object.keys(x).sort().reduce((o, key) => { o[key] = x[key]; return o; }, {}) : x));
// A revision's conclusion and provenance are historical facts, not last-writer-wins fields.
const KNOWLEDGE_IMMUTABLE=['scope','equipmentEpoch','topic','statement','parameters','applicability','origin','createdAt'];
function sameProvenance(a,b){
  if(a===b)return true;
  try{
    const x=JSON.parse(a),y=JSON.parse(b);
    if(!x||!y||typeof x!=='object'||typeof y!=='object'||Array.isArray(x)||Array.isArray(y))return false;
    delete x.statusNote;delete y.statusNote;return canon(x)===canon(y);
  }catch(_){return false;}
}
function sameKnowledgeIdentity(table,a,b){
  if((a.installation??null)!==(b.installation??null))return false;
  if(table!=='knowledge_item')return true;
  return KNOWLEDGE_IMMUTABLE.every(k=>canon(a[k]??null)===canon(b[k]??null))&&sameProvenance(a.provenance,b.provenance);
}
const colOf = (spec, p) => (typeof spec.col === 'function' ? spec.col(p) : spec.col);
const col0 = colOf;

class SharedLog {
  /**
   * @param {{file?: string, now?: () => number, isController: (id: string, generation: number) => boolean,
   *          generation?: () => number, compactAt?: number}} o
   * `generation` returns the authority's current controller generation; authorizations bound to an older one are void.
   */
  constructor({ file = null, now = Date.now, mono, isController, generation = () => 0, intentGen = () => 0, compactAt = COMPACT_AT, accountOf = () => null }) {
    Object.assign(this, { file, now, isController, generation, intentGen, compactAt, accountOf });
    this.mono = mono || (now === Date.now ? monoNow : now);
    // Never reconstructed from the journal: a reboot cannot authorize an old write.
    // Grid requests are exclusive; at most one live dispatch permission is needed.
    this.dispatchGrant = null;
    this.genSeen = null; this.genChangedAt = 0; this.pausedMono = 0; this.opTail = [];
    this.rev = 0; this.colRev = {}; this.events = []; this.ops = new Map(); this.naturals = new Map(); this.upserts = new Map(); this.equipment = new Map();
    this.commands = new Map(); this.requests = new Map(); this.floors = {}; this.lastObs = new Map(); this.latestBills=new Map();
    this.financeLedgerCache=null;
    // Derived only from accepted events, rebuilt on journal replay and compaction.
    this.prospectivePlans=new Map();
    this.telemetry = null; this.telemetryMono = null; this.corrupt = null; this.fault = null; this.lock = null; this.compactions = 0; this.sysSeq = 0;
    if (file) {
      this.lock = acquireLock(file);
      const loaded = loadAndRepair(file);
      if (loaded.corrupt) this.corrupt = loaded.corrupt;
      else {
        let last = 0;
        const evs = loaded.events;
        let lastCp = -1; evs.forEach((e, i) => { if (e.t === 'checkpoint') lastCp = i; });
        this.compactionLoad = false;
        for (let i = 0; i < evs.length; i++) {
          const e = evs[i];
          if (e.t === 'checkpoint') {
            if (!Number.isSafeInteger(e.rev) || e.rev < last || !e.colRev || typeof e.colRev !== 'object' || !e.floors || typeof e.floors !== 'object') { this.corrupt = 'invalid checkpoint'; break; }
            this.rev = e.rev; this.colRev = { ...e.colRev }; this.floors = { ...e.floors }; last = e.rev;
            if (Array.isArray(e.opTail)) { this.opTail = e.opTail.filter((x) => Array.isArray(x) && ID.test(x[0] || '') && Number.isSafeInteger(x[1])); for (const [o, r] of this.opTail) if (!this.ops.has(o)) this.ops.set(o, { fp: null, result: { ok: true, rev: r } }); }
            continue;
          }
          // Before the last checkpoint, retained events only ascend (settled ones were dropped); after it they are consecutive.
          this.compactionLoad = i < lastCp;
          const why = this._validate(e, last);
          if (why) { this.corrupt = `event ${last + 1}: ${why}`; break; }
          this._apply(e);
          if (this.compactionLoad) { this.rev = Math.max(this.rev, last = e.rev); } else last = e.rev;
        }
        if (!this.corrupt && lastCp >= 0) {
          const cp = evs[lastCp]; this.rev = Math.max(this.rev, cp.rev);
          for (const [k, v] of Object.entries(cp.colRev)) this.colRev[k] = Math.max(this.colRev[k] || 0, v);
        }
      }
    }
  }
  close() { if (this.lock) { this.lock.release(); this.lock = null; } }

  _validate(e, last = this.rev) {
    const spec = TYPES[e.type];
    if (!spec || e.t !== 'ev') return 'unknown record';
    // Events after a checkpoint are consecutive; retained events before it only ascend (the dropped ones leave gaps).
    if (e.rev !== last + 1 && !(this.compactionLoad && e.rev > last)) return 'out-of-order revision';
    if (!ID.test(e.opId || '') || !ID.test(e.by || '') || !ms(e.at) || !spec.check(e.payload)) return 'invalid event';
    if (spec.system && e.by !== 'server') return 'system record from a device';
    return null;
  }

  _apply(e) {
    const spec = TYPES[e.type], p = e.payload;
    this.rev = e.rev; this.colRev[colOf(spec, p)] = e.rev;
    this.events.push(e);
    this.ops.set(e.opId, { fp: e.fp, result: { ok: true, rev: e.rev } });
    const n = spec.natural && spec.natural(p); if (n) this.naturals.set(`${e.type}|${n}`, canon(p));
    const u = spec.upsert && spec.upsert(p); if (u !== undefined && u !== null) this.upserts.set(`${e.type}|${u}`, { rev: e.rev, c: canon(p) });
    if(e.type==='knowledge.row'&&p.table==='experience_episode'){
      const original=prospectiveRecord(e);
      if(original&&!this.prospectivePlans.has(original.key))this.prospectivePlans.set(original.key,original);
    }
    if (e.type === 'meter.row' && p.kind === 'observation') this.lastObs.set(p.meter, { value: p.value, atMs: p.atMs, generation: p.generation, selectionId:p.selectionId });
    if(e.type==='bill.record'){
      const key=p.meter+'|'+(p.accountEpoch||'-')+'|'+p.readingDate,old=this.latestBills.get(key);
      if(!old||p.revision>old.revision)this.latestBills.set(key,{revision:p.revision,units:p.details.units});
    }
    // stateAt keeps compaction from dropping a command's evidence (including its review) before the retention period.
    if (e.type === 'command.begin') this.commands.set(p.commandId, { ...p, by: e.by, at: e.at, stateAt: e.at, gen: e.gen, state: 'OPEN', events: [e.rev] });
    else if (e.type.startsWith('command.')) { const c = this.commands.get(p.commandId); if (c) { c.events.push(e.rev); c.stateAt = e.at; if (e.type === 'command.finish') c.state = p.outcome; if (e.type === 'command.review') { c.state = 'REVIEWED'; c.reviewedBy = e.by; c.observed = p.observed; } } }
    if (e.type === 'provider.cooldown') {
      // Remaining time from the journal: never more than recorded; a clock that moved backwards counts as no time passed.
      const t = this.now(), d = p.durationMs;
      const remaining = t < e.at ? d : Math.min(d, Math.max(0, e.at + d - t));
      this.pausedMono = Math.max(this.pausedMono, this.mono() + remaining);
    }
    if (e.type === 'equipment.epoch') { const old = this.equipment.get(p.kind); if (!old || e.rev > old.rev) this.equipment.set(p.kind, { ...p, rev: e.rev, by: e.by }); }
    if (e.type === 'request.submit') this.requests.set(p.requestId, { ...p, by: e.by, at: e.at, state: 'OPEN', stateAt: e.at, gen: null, events: [e.rev] });
    else if (e.type.startsWith('request.') || e.type === 'sys.lapse') {
      const r = this.requests.get(p.requestId) || this.commands.get(p.requestId);
      if (r) {
        r.events.push(e.rev); r.stateAt = e.at; if (e.type === 'request.confirm' && p.reason) r.reason = p.reason;
        const s = { 'request.authorize': 'AUTHORIZED', 'request.execute': 'EXECUTING', 'request.readback': 'READBACK', 'request.confirm': p.outcome, 'request.review': 'REVIEWED', 'request.cancel': 'CANCELLED', 'sys.lapse': p.state }[e.type];
        if (s) r.state = s;
        if (e.type === 'request.authorize') { r.gen = e.gen; r.ig = e.ig; }
        if (e.type === 'request.execute') { r.gen = e.gen; r.grantId = `${p.requestId}-g${e.rev}`; }
        if (e.type === 'request.readback') { r.observed = p.observed; r.readGrant = p.grantId; }
      }
    }
  }

  _guard() { return this.corrupt ? { ok: false, reason: 'journal_corrupt' } : this.fault ? { ok: false, reason: 'journal_fault' } : null; }

  _system(requestId, state, why) {
    const r = this._write('sys.lapse', 'server', `sys-${this.rev + 1}-${++this.sysSeq}`.slice(0, 64), { requestId, state, why }, 'sys|' + requestId + '|' + state);
    return r.ok;
  }

  /** Lapse what is old and void what lost its authority. Runs before every read and write, so a stale approval cannot be used. */
  _reconcile() {
    const t = this.now(), gen = this.generation();
    for (const [id, r] of this.requests) {
      if (TERMINAL.has(r.state) || r.state === NEEDS_REVIEW) continue;
      let to = null, why = null;
      if (r.state === 'OPEN' && t - r.at > OPEN_MS) { to = 'EXPIRED'; why = 'unclaimed'; }
      else if (r.state === 'AUTHORIZED' && (r.gen !== gen || r.ig !== this.intentGen() || t - r.stateAt > AUTH_MS)) { to = r.gen !== gen || r.ig !== this.intentGen() ? 'ABANDONED' : 'EXPIRED'; why = r.gen !== gen ? 'authority_changed' : r.ig !== this.intentGen() ? 'instruction_changed' : 'not_executed'; }
      else if ((r.state === 'EXECUTING' || r.state === 'READBACK') && (r.gen !== gen || t - r.stateAt > EXEC_MS)) { to = NEEDS_REVIEW; why = r.gen !== gen ? 'authority_changed' : 'no_result'; }
      if (to && !this._system(id, to, why)) return;
    }
    for (const [id, c] of this.commands) {
      if (c.state === 'OPEN' && (c.gen !== gen || t - c.at > EXEC_MS)) { if (!this._system(id, NEEDS_REVIEW, c.gen !== gen ? 'authority_changed' : 'no_result')) return; }
    }
  }

  _write(type, by, opId, payload, fp, gen, ig) {
    const e = { t: 'ev', rev: this.rev + 1, type, opId, by, at: this.now(), payload, fp, ...(gen !== undefined ? { gen } : {}), ...(ig !== undefined ? { ig } : {}) };
    const why = this._validate(e); if (why) return { ok: false, reason: 'invalid' };
    if (this.events.length >= MAX_EVENTS) return { ok: false, reason: 'ledger_full' };
    if (this.file) {
      try { appendDurable(this.file, e); }
      catch (err) { if (err.uncertain) this.fault = 'uncertain write'; return { ok: false, reason: 'journal_fault' }; }
    }
    this._apply(e);
    return { ok: true, rev: e.rev };
  }

  /**
   * One idempotent write. Natural-key facts (an observation, a bill, a maintenance record) are deduplicated by their key:
   * the same fact from two phones is stored once, a DIFFERENT value for the same key is a conflict, never a second count.
   * Upserts (a day's totals, a preference) keep the latest value; writing the same value again changes nothing.
   */
  write({ deviceId, generation, opId, type, expectedRev = null, payload }) {
    const g = this._guard(); if (g) return g;
    const spec = TYPES[type];
    if (!spec || spec.system || !ID.test(opId || '') || !spec.check(payload)) return { ok: false, reason: 'invalid' };
    if (expectedRev !== null && !Number.isSafeInteger(expectedRev)) return { ok: false, reason: 'invalid' };
    const fp = `${deviceId}|${type}|${expectedRev}|${canon(payload)}`;
    const seen = this.ops.get(opId);
    const who = spec.who ? spec.who(payload) : 'any';
    // A repeated request is answered with the original outcome ONLY while the caller still holds the authority it needs: an old
    // acknowledgement must never reach a phone that is no longer the master. A repeat never carries an execution grant.
    if (seen && seen.fp !== null && seen.fp !== fp) return { ok: false, reason: 'op_conflict' };
    if (who === 'controller' && !this.isController(deviceId, generation)) return { ok: false, reason: 'not_controller' };
    this._reconcile();
    if (seen) {
      const r = col0(spec, payload) === 'request' ? this.requests.get(payload.requestId) : null;
      if (r && ['ABANDONED', 'EXPIRED', 'CANCELLED', NEEDS_REVIEW].includes(r.state) && ['request.authorize', 'request.execute', 'request.readback'].includes(type))
        return { ok: false, reason: r.state === 'ABANDONED' ? 'authority_changed' : 'not_live', duplicate: true };
      return { ...seen.result, duplicate: true };
    }
    const g2 = this._guard(); if (g2) return g2;
    const col = colOf(spec, payload);
    if (type === 'meter.row' && payload.kind === 'observation') {
      if(payload.selectionId){
        const found=this.naturals.get('meter.row|selection|'+payload.selectionId);
        if(!found)return {ok:false,reason:'selection_missing'};
        const selected=JSON.parse(found);
        if(selected.atMs!==payload.generation || selected.meter!==payload.meter)
          return {ok:false,reason:'selection_mismatch'};
      }
      const floor = this.floors[payload.meter];
      if (floor && payload.atMs < floor) return { ok: false, reason: 'too_old' };
      const last = this.lastObs.get(payload.meter);
      if (last && last.value === payload.value && last.generation === payload.generation && last.selectionId===payload.selectionId && payload.atMs >= last.atMs && payload.atMs - last.atMs < SAME_OBSERVATION_MS)
        return { ok: true, duplicate: true, unchanged: true, rev: this.rev };
    }
    const n = spec.natural && `${type}|${spec.natural(payload)}`;
    if (n && this.naturals.has(n)) return this.naturals.get(n) === canon(payload) ? { ok: true, duplicate: true, rev: this.rev } : { ok: false, reason: 'fact_conflict' };
    const u = spec.upsert && `${type}|${spec.upsert(payload)}`;
    if (u && this.upserts.has(u) && this.upserts.get(u).c === canon(payload)) return { ok: true, duplicate: true, rev: this.rev };
    if (type === 'knowledge.row' && u && this.upserts.has(u)) {
      const prior=JSON.parse(this.upserts.get(u).c);
      if(!sameKnowledgeIdentity(payload.table,prior.row,payload.row))return {ok:false,reason:'knowledge_identity_conflict'};
      if(prior.updatedAt>payload.updatedAt)return {ok:false,reason:'stale_revision'};
      if(prior.updatedAt===payload.updatedAt)return {ok:false,reason:'knowledge_revision_conflict'};
      const terminals={
        ai_consultation:['ACCEPTED_AS_HYPOTHESIS','REJECTED','UNAVAILABLE','RECOVERED_REVIEW','RECEIPT_RECORDED','DUPLICATE_RECEIPT','DEFERRED'],
        experience_episode:['OBSERVED','VERIFIED','NOT_COMPARABLE','EXPIRED'],
        knowledge_item:['CONTRADICTED','REJECTED','RETIRED']};
      const field={ai_consultation:'validation',experience_episode:'outcomeStatus',knowledge_item:'status'}[payload.table];
      if(field && terminals[payload.table].includes(prior.row[field]) && !terminals[payload.table].includes(payload.row[field]))
        return {ok:false,reason:'knowledge_revision_regression'};
      if(payload.table==='equipment_profile' && prior.row.retiredAt!=null && payload.row.retiredAt==null)
        return {ok:false,reason:'knowledge_revision_regression'};
    }
    if (type === 'equipment.asset' && u && this.upserts.has(u)) {
      // An older revision of an asset never replaces a newer one (a delayed retry after an edit).
      const prev = JSON.parse(this.upserts.get(u).c);
      if (prev.revision > payload.revision) return { ok: false, reason: 'stale_revision' };
    }
    if (type === 'history.confirm') {
      const cur = this.equipment.get(payload.kind);
      if (!cur || cur.epochId !== payload.equipment) return { ok: false, reason: 'equipment_changed' };
    }
    if (type === 'equipment.epoch') {
      // 'initial' only when the kind has no identity yet; a replacement must follow the identity the phone last saw.
      const cur = this.equipment.get(payload.kind);
      if (payload.reason === 'initial' && cur) return { ok: false, reason: 'equipment_exists', epochId: cur.epochId };
      if (payload.reason === 'replacement' && !cur) return { ok: false, reason: 'equipment_unknown' };
    }
    if (type === 'budget.exception') {
      // FINAL-06: an exception is for the account bound to that meter now; never for a retired or unrelated account.
      const bound = this.accountOf(payload.meter);
      if ((payload.accountEpoch || null) !== (bound || null)) return { ok: false, reason: bound ? 'account_changed' : 'account_unbound' };
    }
    if (type === 'bill.record') {
      // FINAL-05: once the meter has a bound account, the bill must name exactly that account; an older client that sends none, or a
      // bill confirmed for another (retired or unrelated) account, is refused.
      const bound = this.accountOf(payload.meter);
      if ((payload.accountEpoch || null) !== (bound || null)) return { ok: false, reason: bound ? 'account_changed' : 'account_unbound' };
      // Exact predecessor within that account: revision 1 only when no bill exists for this meter, account and reading date.
      const prev = this.latestBills.get(payload.meter + '|' + (payload.accountEpoch || '-') + '|' + payload.readingDate);
      if (payload.revision !== (prev ? prev.revision + 1 : 1)) return { ok: false, reason: 'bill_predecessor_mismatch' };
    }
    // Persist the actual controller generation on new knowledge events. The
    // phone's opaque row.authority text alone does not establish provenance.
    let gen=type==='knowledge.row'?generation:undefined, ig;
    if (type === 'grid.switch' && payload.requestId) {
      const rq = this.requests.get(payload.requestId);
      if (!rq || rq.kind !== 'grid' || rq.value !== payload.action) return { ok: false, reason: 'switch_without_request' };
      if (payload.result === 'CONFIRMED' && (rq.state !== 'CONFIRMED' || rq.observed !== rq.value || (payload.grantId !== undefined && payload.grantId !== rq.grantId))) return { ok: false, reason: 'switch_not_confirmed' };
    } else if (type === 'grid.switch' && payload.source === 'MANUAL') return { ok: false, reason: 'switch_without_request' };
    if (col === 'command') {
      if (type === 'command.begin') {
        gen = generation;
        for (const c of this.commands.values()) {
          if (c.state === 'OPEN') return { ok: false, reason: 'command_in_progress', commandId: c.commandId };
          if (c.state === NEEDS_REVIEW && c.key === payload.key) return { ok: false, reason: 'unconfirmed_command_needs_review', commandId: c.commandId };
        }
        for (const r of this.requests.values()) if (r.kind === 'setting' && ['AUTHORIZED', 'EXECUTING', 'READBACK'].includes(r.state)) return { ok: false, reason: 'command_in_progress', commandId: r.requestId };
      } else {
        const c = this.commands.get(payload.commandId);
        if (!c) return { ok: false, reason: 'unknown_command' };
        // Only the phone that began a command may report its result; any current controller may review an uncertain one.
        if (type === 'command.finish' && c.by !== deviceId) return { ok: false, reason: 'not_command_owner' };
        if (type === 'command.finish' && c.state !== 'OPEN' && c.state !== NEEDS_REVIEW) return { ok: false, reason: 'already_finished' };
        if (type === 'command.review' && c.state !== NEEDS_REVIEW) return { ok: false, reason: 'not_reviewable' };
        // A write aimed at earlier equipment is never reviewed against replacement equipment.
        if (type === 'command.review' && c.equipment !== undefined && payload.equipment !== c.equipment) return { ok: false, reason: 'equipment_changed' };
        if (type === 'command.finish' && c.state === 'OPEN' && c.gen !== this.generation()) return { ok: false, reason: 'authority_changed' };
      }
    } else if (col === 'request') {
      const bad = this._requestStep(type, payload, deviceId, generation);
      if (bad && bad.reason) return bad;
      gen = bad ? bad.gen : undefined; ig = bad ? bad.ig : undefined;
    } else if (expectedRev === null && !spec.natural && !spec.upsert && !spec.lww && !spec.append) {
      return { ok: false, reason: 'expected_rev_required' };
    }
    if (expectedRev !== null && expectedRev !== (this.colRev[col] || 0)) return { ok: false, reason: 'conflict', currentRev: this.colRev[col] || 0 };
    const issueMono = type === 'request.execute' ? this.mono() : null;
    const out = this._write(type, deviceId, opId, payload, fp, gen, ig);
    if (out.ok && this.events.length >= this.compactAt) this.compact();
    // The one and only authority to move the breaker: issued with the first accepted execute, bound to this request, this controller
    // generation and this instruction, valid for seconds. A repeat of the same call never receives it again.
    if (out.ok && type === 'request.execute') {
      const elapsed = this.mono() - issueMono;
      if (Number.isSafeInteger(elapsed) && elapsed >= 0 && elapsed < GRANT_MS) {
        out.grant = { id: `${payload.requestId}-g${out.rev}`, requestId: payload.requestId, controllerGeneration: gen, intentGen: ig, validMs: GRANT_MS - elapsed };
        this.dispatchGrant = { ...out.grant, deviceId, issuedAt: issueMono };
      } else this.dispatchGrant = null;
    }
    return out;
  }

  /** Last server-side fence for a fake/commissioned actuator's actual dispatch.
   * Consumed once, only on current identity, exact request/target and both
   * generations. Restart/expiry never re-create it. This is deliberately NOT
   * a claim of atomicity with the physical device: another authority change
   * can still occur after this response. A hardware fence remains mandatory.
   */
  consumeDispatch(deviceId, p) {
    const g = this._guard(); if (g) return { allowed: false, reason: g.reason };
    if (!only(p, ['requestId', 'grantId', 'generation', 'intentGen', 'value']) ||
        !ID.test(p.requestId || '') || !ID.test(p.grantId || '') ||
        !Number.isSafeInteger(p.generation) || !Number.isSafeInteger(p.intentGen) ||
        !['ON', 'OFF'].includes(p.value))
      return { allowed: false, reason: 'invalid' };
    if (!this.isController(deviceId, p.generation) || p.generation !== this.generation())
      return { allowed: false, reason: 'not_controller' };
    const d = this.dispatchGrant, r = this.requests.get(p.requestId);
    if (!d || d.id !== p.grantId || d.requestId !== p.requestId || d.deviceId !== deviceId ||
        d.controllerGeneration !== p.generation || d.intentGen !== p.intentGen ||
        !r || r.state !== 'EXECUTING' || r.kind !== 'grid' || r.target !== 'grid' ||
        r.grantId !== d.id || r.value !== p.value || r.gen !== p.generation || r.ig !== p.intentGen)
      return { allowed: false, reason: 'not_live' };
    if (this.intentGen() !== p.intentGen) { this.dispatchGrant = null; return { allowed: false, reason: 'instruction_changed' }; }
    const age = this.mono() - d.issuedAt;
    if (!Number.isSafeInteger(age) || age < 0 || age >= GRANT_MS) {
      this.dispatchGrant = null; return { allowed: false, reason: 'grant_expired' };
    }
    // Consume BEFORE sending the response; lost response is never a retry permit.
    this.dispatchGrant = null;
    return { allowed: true };
  }

  _requestStep(type, p, deviceId, generation) {
    const r = this.requests.get(p.requestId);
    const live = (x) => this.isController(deviceId, generation) && generation === this.generation() && x.gen === generation;
    if (type === 'request.submit') {
      if (r || this.commands.has(p.requestId)) return { ok: false, reason: 'duplicate_request' };
      for (const x of this.requests.values()) {
        if (x.target === p.target && x.kind === p.kind && (x.state === 'OPEN' || ['AUTHORIZED', 'EXECUTING', 'READBACK', NEEDS_REVIEW].includes(x.state)))
          return { ok: false, reason: x.state === NEEDS_REVIEW ? 'unconfirmed_request_needs_review' : 'request_in_progress', requestId: x.requestId };
      }
      if (p.kind === 'setting') for (const c of this.commands.values()) if (c.state === 'OPEN' || (c.state === NEEDS_REVIEW && c.key === p.target)) return { ok: false, reason: 'command_in_progress', commandId: c.commandId };
      return null;
    }
    if (!r) return { ok: false, reason: 'unknown_request' };
    if (type === 'request.cancel') return r.state === 'OPEN' && (r.by === deviceId || this.isController(deviceId, generation)) ? null : { ok: false, reason: r.state === 'OPEN' ? 'not_requester' : 'not_cancellable' };
    if (type === 'request.authorize') {
      if (r.state !== 'OPEN') return { ok: false, reason: 'not_open' };
      if (generation !== this.generation()) return { ok: false, reason: 'authority_changed' };
      return { gen: generation, ig: this.intentGen() };
    }
    if (type === 'request.execute') {
      if (r.state !== 'AUTHORIZED') return { ok: false, reason: 'not_authorized' };
      if (!live(r)) return { ok: false, reason: 'authority_changed' };           // a previously authorized operation cannot run after authority changed
      if (r.ig !== this.intentGen()) return { ok: false, reason: 'instruction_changed' };   // the owner chose something else since the authorization
      return { gen: generation, ig: r.ig };
    }
    if (type === 'request.readback') {
      if (r.state !== 'EXECUTING') return { ok: false, reason: 'not_executing' };
      if (!live(r)) return { ok: false, reason: 'authority_changed' };
      if (p.grantId !== r.grantId) return { ok: false, reason: 'wrong_grant' };       // a read-back belongs to exactly one execution
      return { gen: generation };
    }
    if (type === 'request.confirm') {
      if (p.outcome === 'CONFIRMED' && r.state !== 'READBACK') return { ok: false, reason: 'readback_required' };
      // Done means the breaker itself reported the state that was asked for. Anything else can only be uncertain.
      if (p.outcome === 'CONFIRMED' && r.observed !== r.value) return { ok: false, reason: 'readback_mismatch' };
      // The master may refuse a request it has not authorized (nothing was done), for example while switching is not commissioned.
      if (r.state === 'OPEN' && p.outcome === 'REJECTED') return this.isController(deviceId, generation) && generation === this.generation() ? { gen: generation } : { ok: false, reason: 'authority_changed' };
      if (!['AUTHORIZED', 'EXECUTING', 'READBACK'].includes(r.state)) return { ok: false, reason: 'not_confirmable' };
      return live(r) ? { gen: generation } : { ok: false, reason: 'authority_changed' };
    }
    if (type === 'request.review') return r.state === NEEDS_REVIEW ? null : { ok: false, reason: 'not_reviewable' };
    return null;
  }

  /** Read-only evidence stamp for an advisory cost snapshot. Cache the
   * bounded ledger scan by relevant collection revisions; unrelated reports,
   * preferences and heartbeats do not invalidate it. */
  financeLedgerStamp(){
    if(this._guard())return null;
    const key=[this.colRev.meter,this.colRev.meterSel,this.colRev.bill].join(':');
    if(this.financeLedgerCache?.key===key)return this.financeLedgerCache.value;
    const value=ledgerStamp(this.events,this.colRev);
    this.financeLedgerCache={key,value};
    return value;
  }

  /** Current confirmed revision of an actual bill, not an account attestation. */
  latestBillEvidence(meter,date,accountEpoch){
    if(this._guard())return null;
    const b=this.latestBills.get(meter+'|'+(accountEpoch||'-')+'|'+date);
    return b?{...b}:null;
  }

  /** Records after [since], at most one page, in order; the caller continues from `upTo` until `more` is false. */
  read(since = 0, types = null) {
    const g = this._guard(); if (g) return g;
    if (!Number.isSafeInteger(since) || since < 0) return { ok: false, reason: 'invalid' };
    this._reconcile();
    let lo = 0, hi = this.events.length;
    while (lo < hi) { const m = (lo + hi) >> 1; if (this.events[m].rev > since) hi = m; else lo = m + 1; }
    // An optional type filter lets a screen ask for one kind of record (for example the switching history) without paging through the rest.
    let pool = this.events, from = lo;
    if (types) { pool = []; for (let i = lo; i < this.events.length; i++) if (types.includes(this.events[i].type)) pool.push(this.events[i]); from = 0; }
    const events = pool.slice(from, from + PAGE).map(({ fp, ...e }) => e);
    const upTo = events.length ? events[events.length - 1].rev : (types ? this.rev : since);
    const more = types ? from + PAGE < pool.length : lo + PAGE < this.events.length;
    return { ok: true, rev: this.rev, upTo, more, colRev: { ...this.colRev }, events,
      openCommands: [...this.commands.values()].filter((c) => c.state === 'OPEN' || c.state === NEEDS_REVIEW).map(({ events: ev, ...c }) => c),
      openRequests: [...this.requests.values()].filter((r) => !TERMINAL.has(r.state)).map(({ events: ev, ...r }) => r),
      floors: { ...this.floors }, telemetry: this.currentTelemetry(),
      equipment: Object.fromEntries([...this.equipment.entries()].map(([k, v]) => [k, { epochId: v.epochId, reason: v.reason, atMs: v.atMs, rev: v.rev }])) };
  }

  /** The master's latest reading and the breaker's. In memory only: after a restart phones see "no data", never an old number as current. */
  putTelemetry(deviceId, generation, snapshot) {
    if (!this.isController(deviceId, generation) || generation !== this.generation()) return { ok: false, reason: 'not_controller' };
    if (!snapshot || typeof snapshot !== 'object' || !only(snapshot, ['atMs', 'status', 'breaker', 'pvW', 'loadW', 'battV', 'battA', 'pausedForMs']) || !ms(snapshot.atMs)) return { ok: false, reason: 'invalid' };
    if (snapshot.pausedForMs !== undefined && !nat(snapshot.pausedForMs, 3_900_000)) return { ok: false, reason: 'invalid' };
    for (const k of ['pvW', 'loadW', 'battV', 'battA']) if (snapshot[k] !== undefined && !(typeof snapshot[k] === 'number' && Number.isFinite(snapshot[k]) && Math.abs(snapshot[k]) < 100_000)) return { ok: false, reason: 'invalid' };
    if (snapshot.status !== undefined && !validStatus(snapshot.status)) return { ok: false, reason: 'invalid' };
    if (snapshot.breaker !== undefined && !validBreaker(snapshot.breaker)) return { ok: false, reason: 'invalid' };
    const stamp=this.mono();
    if(!Number.isSafeInteger(stamp) || stamp<0)return {ok:false,reason:'invalid_clock'};
    this.telemetryMono=stamp;
    this.telemetry = { ...snapshot, by: deviceId, receivedAt: this.now(), generation };
    if (snapshot.pausedForMs !== undefined) this.pausedMono = Math.max(this.pausedMono, stamp + snapshot.pausedForMs);   // the vendor's cooldown follows the installation, not the phone
    return { ok: true };
  }

  /** After any change of authority (and after a restart) the new master waits, so two phones never poll the vendor in the same minute. */
  /** Remaining installation cooldown, monotonic. */
  cooldownMs() { return Math.min(3_900_000, Math.max(0, this.pausedMono - this.mono())); }

  /** The host's own collector met a provider refusal: recorded exactly like a controller's, so the next collector honours it. */
  hostCooldown(durationMs, reason) {
    const g = this._guard(); if (g) return g;
    const payload = { durationMs: Math.min(3_900_000, Math.max(1, Math.round(durationMs))), reason };
    if (!TYPES['provider.cooldown'].check(payload)) return { ok: false, reason: 'invalid' };
    return this._write('provider.cooldown', 'server', `host-cd-${this.rev + 1}-${++this.sysSeq}`.slice(0, 64), payload, 'host|' + canon(payload));
  }

  // Monotonic throughout (CP1-06): a wall-clock change on the host can neither end a cooldown nor the hold early.
  vendorWaitMs(holdMs = 20_000) {
    const g = this.generation(), t = this.mono();
    if (this.genSeen !== g) { this.genSeen = g; this.genChangedAt = t; }
    return Math.min(3_900_000, Math.max(0, this.genChangedAt + holdMs - t, this.pausedMono - t));
  }

  /** True while a master has sent telemetry recently: the host must not also poll the vendor. */
  currentTelemetry(){
    const t=this.telemetry;
    if(!t || this.telemetryMono===null || t.generation!==this.generation() ||
        !this.isController(t.by,t.generation))return null;
    const ageMs=this.mono()-this.telemetryMono;
    if(!Number.isSafeInteger(ageMs) || ageMs<0)return null;
    return {...t,ageMs};
  }
  masterIsCollecting(maxAgeMs=5*60_000){
    const t=this.currentTelemetry();
    return !!t && t.ageMs<maxAgeMs && Math.abs(t.atMs-t.receivedAt)<=120_000;
  }

  /**
   * Checkpoint and retention. Keeps every event that still matters (active-period meter history, latest upserts, open
   * and recent requests, bills, maintenance, switching history) and drops what is settled and old. The rewrite is atomic:
   * a crash leaves either the old journal or the new one. Observations older than a per-meter floor are then refused.
   */
  compact() {
    if (this.corrupt || this.fault) return false;
    const t = this.now();
    const anchorAt = {};
    for (const e of this.events) if (e.type === 'meter.row' && ['anchor', 'reconcile', 'physical', 'bill'].includes(e.payload.kind)) anchorAt[e.payload.meter] = Math.max(anchorAt[e.payload.meter] || 0, e.payload.atMs);
    const floorOf = (m) => Math.min(t - 120 * DAY, anchorAt[m] !== undefined ? anchorAt[m] - 40 * DAY : Infinity);
    const keepUpsert = new Map();
    this.upserts.forEach((v, k) => keepUpsert.set(k, v.rev));
    const lastBefore = new Map();
    const retainedPredictions=new Set([...this.prospectivePlans.values()].filter(p=>t<=p.retainUntil).map(p=>p.event.rev));
    const keep = [];
    for (const e of this.events) {
      const p = e.payload; let k = true;
      if (e.type === 'meter.row' && p.kind === 'observation' && p.atMs < floorOf(p.meter)) { k = false; lastBefore.set(p.meter, e); }
      else if (TYPES[e.type].upsert) { const key = `${e.type}|${TYPES[e.type].upsert(p)}`; k = keepUpsert.get(key) === e.rev || retainedPredictions.has(e.rev); }
      else if (e.type === 'grid.switch' && p.atMs < t - 400 * DAY) k = false;
      else if (e.type === 'provider.cooldown' && t - e.at > 2 * DAY && e.at <= t) k = false;
      else if (e.type === 'alert.event' && p.atMs < t - 60 * DAY) k = false;
      else if (e.type.startsWith('request.') || e.type.startsWith('command.') || e.type === 'sys.lapse') {
        const r = this.requests.get(p.requestId || p.commandId) || this.commands.get(p.requestId || p.commandId);
        k = !r || !(TERMINAL.has(r.state) || r.state === 'CONFIRMED' || r.state === 'REJECTED' || r.state === 'UNCONFIRMED' && false) || t - r.stateAt < 90 * DAY || r.state === NEEDS_REVIEW;
        if (r && (TERMINAL.has(r.state) || ['CONFIRMED', 'REJECTED'].includes(r.state)) && t - (r.stateAt || r.at) >= 90 * DAY) k = false;
      }
      if (k) keep.push(e);
    }
    // Continuity: the last dropped observation of each meter stays, so a counter delta across the cut remains computable.
    for (const e of lastBefore.values()) keep.push(e);
    keep.sort((a, b) => a.rev - b.rev);
    if (keep.length === this.events.length) return false;
    const floors = { ...this.floors };
    lastBefore.forEach((e, m) => { floors[m] = Math.max(floors[m] || 0, e.payload.atMs); });
    // The operation ids of everything dropped stay recognised (bounded), so a delayed retry of a superseded write is answered as a
    // duplicate and can never overwrite newer data after compaction or a restart.
    const keptRevs = new Set(keep.map((e) => e.rev));
    const opTail = this.opTail.concat(this.events.filter((e) => !keptRevs.has(e.rev)).map((e) => [e.opId, e.rev])).slice(-OP_TAIL_MAX);
    const cp = { t: 'checkpoint', rev: this.rev, colRev: { ...this.colRev }, floors, at: t, opTail };
    if (this.file) {
      const tmp = this.file + '.tmp';
      try {
        const fd = fs.openSync(tmp, 'w', 0o600);
        try {
          fs.writeSync(fd, keep.map((e) => JSON.stringify(e) + '\n').join('') + JSON.stringify(cp) + '\n'); fs.fsyncSync(fd);
        } finally { fs.closeSync(fd); }
        fs.renameSync(tmp, this.file);
        try { const dfd = fs.openSync(path.dirname(this.file), 'r'); try { fs.fsyncSync(dfd); } finally { fs.closeSync(dfd); } } catch (e) { /* directory sync is best effort */ }
      } catch (e) { try { fs.unlinkSync(tmp); } catch (x) { /* ignore */ } return false; }   // the old journal is untouched: keep going
    }
    // Rebuild derived state from what was kept.
    const keepRevs = new Set(keep.map((e) => e.rev));
    this.events = keep; this.floors = floors; this.compactions++; this.financeLedgerCache=null;this.prospectivePlans=new Map();
    this.ops = new Map(); this.naturals = new Map(); this.upserts = new Map(); this.lastObs = new Map(); this.latestBills=new Map();
    this.opTail = opTail; for (const [o, r] of opTail) this.ops.set(o, { fp: null, result: { ok: true, rev: r } });
    const reqs = this.requests, cmds = this.commands; this.requests = new Map(); this.commands = new Map();
    const rev = this.rev, colRev = { ...this.colRev };
    this.events = [];
    for (const e of keep) this._apply(e);
    this.rev = rev; this.colRev = colRev;
    // Request and command groups keep their final state even if only some events were retained.
    for (const [id, r] of reqs) if (this.requests.has(id)) Object.assign(this.requests.get(id), { state: r.state, stateAt: r.stateAt, gen: r.gen });
    for (const [id, c] of cmds) if (this.commands.has(id)) Object.assign(this.commands.get(id), { state: c.state });
    return keepRevs.size;
  }
}

module.exports = { SharedLog, TYPES, OPEN_MS, AUTH_MS, EXEC_MS, COMMAND_OPEN_MS: EXEC_MS };
