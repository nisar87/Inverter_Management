'use strict';
// PLAYBOOK: local, free, inspectable store of lessons distilled from paid AI advice, so the app needs the API less over time.
// HARD RULES: nothing here changes settings or sends commands. Items only INFORM advice. AI output is never trusted:
// every AI item starts 'proposed' and becomes 'accepted' only when real observations confirm it (verify). Anything that touches
// electrical limits or breaker control is auto-rejected with reason 'needs_owner'. All functions are pure (they return a new
// playbook) and take an injected clock / fs; only createStore touches the disk.
const nodeFs = require('fs');
const crypto = require('crypto');

const DAY_MS = 86_400_000;
const KINDS = ['parameter', 'rule', 'forecast_bias'];
const STATUSES = ['proposed', 'accepted', 'rejected', 'retired'];
const SOURCES = ['history', 'ai', 'observed'];

// Allow-list: the only keys a learned item may carry, with kind, bounds and unit. Nothing electrical is on it.
const ALLOW = {
  solar_forecast_bias_pct: { kind: 'forecast_bias', min: -50, max: 50, unit: '%' },
  load_forecast_bias_pct: { kind: 'forecast_bias', min: -50, max: 50, unit: '%' },
  evening_load_kw: { kind: 'parameter', min: 0, max: 50, unit: 'kW' },
  daily_load_kwh: { kind: 'parameter', min: 0, max: 500, unit: 'kWh' },
  solar_peak_hour: { kind: 'parameter', min: 5, max: 19, unit: 'h' },
  cloudy_day_solar_factor: { kind: 'parameter', min: 0, max: 1, unit: 'ratio' },
  'rule.cloudy_day_expect_low_solar': { kind: 'rule', min: 0, max: 1, unit: 'bool' },
  'rule.weekend_higher_load': { kind: 'rule', min: 0, max: 1, unit: 'bool' },
  'rule.evening_peak_after_sunset': { kind: 'rule', min: 0, max: 1, unit: 'bool' },
};
// Anything that smells like electrical limits or breaker control is never learned automatically.
const OWNER_ONLY = /breaker|relay|switch|cut|restore|grid_?(on|off|cut|connect)|amp|current|volt|limit|cutoff|reserve|floor|charge_?a|max_|min_|threshold|command|trip|fuse|inverter_?mode|setpoint|control/i;

const MIN_EVIDENCE = 3, AI_CONF_CAP = 0.5, MAX_ITEMS = 500, MAX_HISTORY = 5000;
const DEFAULTS = {
  minDays: 7, minImprovement: 0.10, retireBelow: 0, acceptConfidence: 0.6, freshDays: 14, hitTolerance: 0.15,
};

const clamp01 = (x) => Math.max(0, Math.min(1, x));
const isNum = (v) => typeof v === 'number' && Number.isFinite(v);
const round = (x, d = 4) => Math.round(x * 10 ** d) / 10 ** d;
const day = (ms) => new Date(ms + 5 * 3600000).toISOString().slice(0, 10); // Pakistan date (UTC+5)

function canon(v) {
  if (Array.isArray(v)) return '[' + v.map(canon).join(',') + ']';
  if (v && typeof v === 'object') return '{' + Object.keys(v).sort().map((k) => JSON.stringify(k) + ':' + canon(v[k])).join(',') + '}';
  return JSON.stringify(v === undefined ? null : v);
}
const sha = (s) => crypto.createHash('sha256').update(s).digest('hex');
const clone = (o) => JSON.parse(JSON.stringify(o));

// ---------- playbook + hash-chained history ----------
function emptyPlaybook() { return { v: 1, version: 0, items: [], history: [], metrics: { errors: [] } }; }

function record(pb, now, op, id, detail) {
  const prev = pb.history.length ? pb.history[pb.history.length - 1].sum : '0'.repeat(64);
  const e = { seq: pb.history.length + 1, at: now, op, id: id || null, detail: detail || null, prev };
  pb.version += 1;
  e.version = pb.version;
  e.state = sha(canon(pb.items)); // so a hand-edited item is caught too
  e.sum = sha(prev + canon(e));
  pb.history.push(e);
  if (pb.history.length > MAX_HISTORY) throw new Error('history full: archive it first');
  return pb;
}

/** { ok, error?, at? }: checks every link, every sum and that the items still match the last recorded state. */
function verifyChain(pb) {
  if (!pb || pb.v !== 1 || !Array.isArray(pb.items) || !Array.isArray(pb.history)) return { ok: false, error: 'bad shape' };
  let prev = '0'.repeat(64);
  for (let i = 0; i < pb.history.length; i++) {
    const { sum, ...rest } = pb.history[i];
    if (rest.seq !== i + 1 || rest.prev !== prev) return { ok: false, error: 'broken link', at: i + 1 };
    if (sha(prev + canon(rest)) !== sum) return { ok: false, error: 'bad sum', at: i + 1 };
    prev = sum;
  }
  const last = pb.history[pb.history.length - 1];
  if (last ? last.state !== sha(canon(pb.items)) || last.version !== pb.version : pb.items.length || pb.version) return { ok: false, error: 'items changed outside history', at: pb.history.length };
  return { ok: true };
}

// ---------- (2) propose ----------
/** Validate an AI (or other) item. Returns { ok, item?, errors[] , rejected? }. Does not touch the playbook. */
function validateItem(raw, now) {
  const errors = [];
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return { ok: false, errors: ['not an object'] };
  const key = raw.key, kind = raw.kind;
  if (typeof key !== 'string' || !/^[a-z0-9_.]{1,64}$/.test(key)) errors.push('bad key');
  if (!KINDS.includes(kind)) errors.push('bad kind');
  const ev = raw.evidence;
  if (!ev || typeof ev !== 'object' || !Number.isInteger(ev.n) || ev.n < 1 || ev.n > 100000) errors.push('evidence.n must be a positive integer');
  const src = ev && ev.source !== undefined ? ev.source : 'ai';
  if (!SOURCES.includes(src)) errors.push('bad evidence.source');
  if (errors.length) return { ok: false, errors };
  const text = [key, raw.id, raw.unit, typeof raw.value === 'string' ? raw.value : ''].join(' ');
  if (OWNER_ONLY.test(text) || OWNER_ONLY.test(key)) {
    return { ok: false, rejected: true, reason: 'needs_owner', errors: ['touches electrical limits or breaker control'], key, kind };
  }
  const spec = ALLOW[key];
  if (!spec) return { ok: false, errors: ['key not on allow-list'] };
  if (spec.kind !== kind) errors.push('kind does not match key');
  const value = typeof raw.value === 'boolean' ? (raw.value ? 1 : 0) : raw.value;
  if (!isNum(value) || value < spec.min || value > spec.max) errors.push(`value out of bounds ${spec.min}..${spec.max}`);
  if (raw.unit !== undefined && raw.unit !== spec.unit) errors.push('unit must be ' + spec.unit);
  if (ev.n < MIN_EVIDENCE) errors.push(`evidence.n below ${MIN_EVIDENCE}`);
  const fs_ = isNum(ev.firstSeen) ? ev.firstSeen : now, ls = isNum(ev.lastSeen) ? ev.lastSeen : now;
  if (fs_ > ls || ls > now + DAY_MS) errors.push('bad evidence dates');
  if (errors.length) return { ok: false, errors };
  const conf = isNum(raw.confidence) ? clamp01(raw.confidence) : 0.3;
  return {
    ok: true, errors: [],
    item: { kind, key, value, unit: spec.unit, evidence: { n: ev.n, firstSeen: fs_, lastSeen: ls, source: src }, confidence: src === 'ai' ? Math.min(conf, AI_CONF_CAP) : conf, status: 'proposed' },
  };
}

const idFor = (item) => 'pb_' + sha(canon({ k: item.kind, key: item.key, v: item.value })).slice(0, 12);

/** propose(pb, raw, now) -> { playbook, result:{ok,id?,status?,reason?,errors} }. Never accepts: new items are 'proposed' or 'rejected'. */
function propose(pb, raw, now) {
  const out = clone(pb);
  const v = validateItem(raw, now);
  if (v.rejected) {
    const item = { id: 'pb_' + sha(canon({ key: v.key, t: now, n: out.items.length })).slice(0, 12), kind: v.kind, key: v.key, value: null, unit: null,
      evidence: { n: raw.evidence.n, firstSeen: now, lastSeen: now, source: raw.evidence.source || 'ai' }, confidence: 0, status: 'rejected', reason: 'needs_owner' };
    out.items.push(item); record(out, now, 'reject', item.id, 'needs_owner');
    return { playbook: out, result: { ok: false, id: item.id, status: 'rejected', reason: 'needs_owner', errors: v.errors } };
  }
  if (!v.ok) return { playbook: pb, result: { ok: false, errors: v.errors } };
  if (out.items.length >= MAX_ITEMS) return { playbook: pb, result: { ok: false, errors: ['playbook full'] } };
  const item = { id: idFor(v.item), ...v.item };
  const same = out.items.find((x) => x.id === item.id);
  if (same) {
    if (same.status === 'rejected') return { playbook: pb, result: { ok: false, id: same.id, status: 'rejected', errors: ['already rejected'] } };
    same.evidence.n = Math.max(same.evidence.n, item.evidence.n); same.evidence.lastSeen = Math.max(same.evidence.lastSeen, item.evidence.lastSeen);
    record(out, now, 'reaffirm', same.id, null);
    return { playbook: out, result: { ok: true, id: same.id, status: same.status, errors: [] } };
  }
  // A different value for the same key replaces an unproven proposal; it never replaces an accepted item.
  const clash = out.items.find((x) => x.key === item.key && x.status === 'proposed');
  if (clash) { clash.status = 'retired'; clash.reason = 'superseded'; }
  out.items.push(item); record(out, now, 'propose', item.id, item.key);
  return { playbook: out, result: { ok: true, id: item.id, status: 'proposed', errors: [] } };
}

// ---------- (3) verify ----------
// observations: [{ date:'YYYY-MM-DD', actual:number, baseline:number }] for parameter / forecast_bias
//               [{ date, held:boolean }] for rule.
// Item prediction: forecast_bias -> baseline*(1+value/100); parameter -> value; rule -> held fraction.
function score(item, obs) {
  const seen = new Map();
  for (const o of obs || []) if (o && typeof o.date === 'string') seen.set(o.date, o); // one per day, later wins
  const rows = [...seen.values()].sort((a, b) => (a.date < b.date ? -1 : 1));
  if (item.kind === 'rule') {
    const r = rows.filter((o) => typeof o.held === 'boolean');
    return { days: r.length, rate: r.length ? r.filter((o) => o.held).length / r.length : null, rows: r };
  }
  const r = rows.filter((o) => isNum(o.actual) && isNum(o.baseline));
  const pred = (o) => (item.kind === 'forecast_bias' ? o.baseline * (1 + item.value / 100) : item.value);
  const mae = (f) => (r.length ? r.reduce((a, o) => a + Math.abs(o.actual - f(o)), 0) / r.length : null);
  const withItem = mae(pred), base = mae((o) => o.baseline);
  const improvement = base !== null && base > 0 ? (base - withItem) / base : (base === 0 && withItem === 0 ? 0 : null);
  return { days: r.length, withItem, base, improvement, rows: r };
}

/** Promotes proposed -> accepted ONLY on confirming observations; retires accepted items whose recent window stops holding. */
function verify(pb, id, observations, now, opts = {}) {
  const o = { ...DEFAULTS, ...opts };
  const item0 = pb.items.find((x) => x.id === id);
  if (!item0) return { playbook: pb, decision: 'unknown', reasons: ['no such item'] };
  if (item0.reason === 'needs_owner' || item0.status === 'rejected') return { playbook: pb, decision: 'unchanged', reasons: ['rejected items are never promoted'] };
  if (item0.status === 'retired') return { playbook: pb, decision: 'unchanged', reasons: ['retired'] };
  const s = score(item0, observations);
  const window = s.rows.slice(-o.minDays);
  const ws = score(item0, window);
  const holds = item0.kind === 'rule' ? (ws.rate !== null && ws.rate >= 0.8) : (ws.improvement !== null && ws.improvement >= o.minImprovement);
  const failing = item0.kind === 'rule' ? (ws.rate !== null && ws.rate < 0.5) : (ws.improvement !== null && ws.improvement < o.retireBelow);
  const out = clone(pb);
  const item = out.items.find((x) => x.id === id);
  if (s.days < o.minDays) return { playbook: pb, decision: 'unchanged', reasons: [`need ${o.minDays} distinct days, have ${s.days}`] };
  const sum = item.kind === 'rule' ? `held ${round(ws.rate, 2)}` : `error ${round(ws.withItem)} vs baseline ${round(ws.base)}`;
  if (item.status === 'proposed' && holds) {
    item.status = 'accepted'; item.confidence = Math.max(item.confidence, o.acceptConfidence);
    item.evidence = { ...item.evidence, n: item.evidence.n + ws.days, lastSeen: now, source: 'observed' };
    record(out, now, 'accept', id, sum);
    return { playbook: out, decision: 'accepted', reasons: [sum] };
  }
  if (item.status === 'accepted' && failing) {
    item.status = 'retired'; item.reason = 'stopped_holding'; item.confidence = Math.min(item.confidence, 0.2);
    record(out, now, 'retire', id, sum);
    return { playbook: out, decision: 'retired', reasons: [sum] };
  }
  if (item.status === 'accepted') { item.evidence = { ...item.evidence, lastSeen: now }; record(out, now, 'reconfirm', id, sum); return { playbook: out, decision: 'unchanged', reasons: ['still holds: ' + sum] }; }
  return { playbook: pb, decision: 'unchanged', reasons: ['not confirmed: ' + sum] };
}

// ---------- (4) aiNeed / shouldCallAi ----------
const accepted = (pb, now, o) => pb.items.filter((x) => x.status === 'accepted' && x.confidence >= o.acceptConfidence && now - x.evidence.lastSeen <= o.freshDays * DAY_MS);
const coveredKeys = (pb, now, o) => new Set(accepted(pb, now, o).map((x) => x.key));

/** Trend of the nightly mean error: negative slope (falling) is good. Returns null with fewer than 4 points. */
function errorTrend(pb) {
  const e = (pb.metrics && pb.metrics.errors || []).filter((x) => isNum(x.mae));
  if (e.length < 4) return null;
  const h = Math.floor(e.length / 2);
  const mean = (a) => a.reduce((s, x) => s + x.mae, 0) / a.length;
  const early = mean(e.slice(0, h)), late = mean(e.slice(h));
  return early > 0 ? (late - early) / early : 0; // -0.3 = errors fell 30%
}

/** aiNeed(pb, now, { decisions:[key...] }) -> { score 0..1, reasons[] }. 1 = still needs the API fully. */
function aiNeed(pb, now, opts = {}) {
  const o = { ...DEFAULTS, ...opts };
  const cov = coveredKeys(pb, now, o);
  const decisions = Array.isArray(opts.decisions) && opts.decisions.length ? opts.decisions : Object.keys(ALLOW);
  const covered = decisions.filter((k) => cov.has(k)).length / decisions.length;
  const trend = errorTrend(pb);
  const trendNeed = trend === null ? 0.5 : clamp01(0.5 + trend); // falling errors -> lower need
  const proposed = pb.items.filter((x) => x.status === 'proposed').length;
  const reasons = [`${Math.round(covered * 100)}% of recent decisions covered by accepted local items`];
  reasons.push(trend === null ? 'forecast error trend unknown (too few nights)' : `forecast error ${trend <= 0 ? 'fell' : 'rose'} ${Math.round(Math.abs(trend) * 100)}%`);
  if (proposed) reasons.push(`${proposed} proposed item(s) still waiting for observations`);
  const stale = pb.items.filter((x) => x.status === 'accepted').length - cov.size;
  if (stale > 0) reasons.push(`${stale} accepted item(s) stale or low confidence`);
  const score = clamp01(0.7 * (1 - covered) + 0.3 * trendNeed);
  return { score: round(score, 3), reasons };
}

/** Full explanation: { call, reason }. question: { keys:[...] } the lessons this advice would need. */
function callDecision({ playbook, now, question, callsToday = 0, dailyBudget = 5, opts = {} }) {
  const o = { ...DEFAULTS, ...opts };
  if (!(Number.isInteger(dailyBudget) && dailyBudget >= 0)) return { call: false, reason: 'invalid budget: not calling' };
  if (callsToday >= dailyBudget) return { call: false, reason: `daily budget of ${dailyBudget} calls used` };
  const keys = question && Array.isArray(question.keys) ? question.keys : [];
  if (!keys.length) return { call: true, reason: 'question names no keys: cannot be answered locally' };
  const cov = coveredKeys(playbook, now, o);
  const missing = keys.filter((k) => !cov.has(k));
  if (!missing.length) return { call: false, reason: 'accepted local items cover every key' };
  return { call: true, reason: 'not covered locally: ' + missing.join(', ') };
}
const shouldCallAi = (args) => callDecision(args).call;

// ---------- (5) nightly selfCheck ----------
// predictions: [{ itemId, date, predicted }]   actuals: { 'YYYY-MM-DD': number } or [{ date, value }]
/** Scores yesterday's predictions, nudges each item's confidence (EMA), records the mean error. Returns { playbook, report }. */
function selfCheck(pb, predictions, actuals, now, opts = {}) {
  const o = { ...DEFAULTS, ...opts };
  const act = Array.isArray(actuals) ? Object.fromEntries(actuals.map((a) => [a.date, a.value])) : (actuals || {});
  const out = clone(pb);
  const per = [];
  for (const p of predictions || []) {
    const item = out.items.find((x) => x.id === p.itemId);
    const a = act[p.date];
    if (!item || !isNum(p.predicted) || !isNum(a)) { per.push({ itemId: p.itemId, scored: false }); continue; }
    const err = Math.abs(p.predicted - a) / Math.max(Math.abs(a), 1e-6);
    const s = clamp01(1 - err / (2 * o.hitTolerance)); // 1 at perfect, 0 at double tolerance
    const before = item.confidence;
    if (item.status !== 'rejected') item.confidence = round(clamp01(0.8 * item.confidence + 0.2 * s), 4);
    item.evidence.n += 1; item.evidence.lastSeen = now;
    per.push({ itemId: p.itemId, scored: true, relError: round(err), hit: err <= o.hitTolerance, confidence: [before, item.confidence] });
  }
  const scored = per.filter((x) => x.scored);
  const mae = scored.length ? round(scored.reduce((a, x) => a + x.relError, 0) / scored.length) : null;
  if (mae !== null) { out.metrics.errors.push({ date: day(now - DAY_MS), mae }); out.metrics.errors = out.metrics.errors.slice(-90); }
  record(out, now, 'selfcheck', null, `scored ${scored.length}, mae ${mae}`);
  return { playbook: out, report: { scored: scored.length, skipped: per.length - scored.length, mae, hitRate: scored.length ? round(scored.filter((x) => x.hit).length / scored.length, 3) : null, items: per } };
}

// ---------- store: atomic 0600 file, verified on load ----------
function createStore({ file, fs = nodeFs, now = Date.now }) {
  const tmp = file + '.tmp';
  function load() {
    let text;
    try { text = fs.readFileSync(file, 'utf8'); } catch (e) { if (e && e.code === 'ENOENT') return emptyPlaybook(); throw new Error('cannot read playbook'); }
    let pb; try { pb = JSON.parse(text); } catch { throw new Error('playbook is not valid JSON'); }
    const c = verifyChain(pb);
    if (!c.ok) throw new Error('playbook failed integrity check: ' + c.error);
    return pb;
  }
  function save(pb) {
    const c = verifyChain(pb);
    if (!c.ok) throw new Error('refusing to save: ' + c.error);
    const fd = fs.openSync(tmp, 'w', 0o600);
    try { fs.writeSync(fd, JSON.stringify(pb, null, 1)); fs.fsyncSync(fd); } finally { fs.closeSync(fd); }
    fs.chmodSync(tmp, 0o600);
    fs.renameSync(tmp, file);
    return pb;
  }
  return { load, save, now };
}

module.exports = { ALLOW, DEFAULTS, emptyPlaybook, validateItem, propose, verify, verifyChain, aiNeed, shouldCallAi, callDecision, selfCheck, createStore, errorTrend };
