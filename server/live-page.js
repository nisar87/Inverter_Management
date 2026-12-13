'use strict';
// Live page reader. Smart Solar shows the same readings on a public status page that updates every few seconds, much faster than the
// account-key status call (one a minute, and that call stays as the backup). This reads that page's data address, READ ONLY.
//
// Where each number sits on the page is DATA, not code: a small "mapping" (key, class name, position, safe range). If the page changes
// and the numbers stop making sense, the server may ask Claude for a NEW mapping. Claude only proposes positions; the program checks
// them against the safe ranges AND against the account-key reading before saving them. Claude never changes code, settings or control.
const fs = require('node:fs');
const path = require('node:path');

const REAL_ORIGIN = 'https://smartsolar.net.pk';
/** Production always uses the real address; only the release gate (E2E_TEST_MODE=1) may point at a fake page on this machine. */
function liveOrigin(env = process.env) {
  if (env.E2E_TEST_MODE !== '1' || !env.LIVE_PAGE_ORIGIN) return REAL_ORIGIN;
  return /^http:\/\/(127\.0\.0\.1|localhost):\d{2,5}$/.test(String(env.LIVE_PAGE_ORIGIN)) ? String(env.LIVE_PAGE_ORIGIN) : REAL_ORIGIN;
}

const NUMBER = /^-?\d+(\.\d+)?\s*[A-Za-z%°]*$/;
const STAMP = /^Update:\s*\d{1,2}:\d{2}\s+\d{1,2}-[A-Za-z]{3}-\d{2}$/;
// What each reading may be called and the range that is believable. The AI may move a reading to another place on the page;
// it can never change a name or a range.
const LIMITS = {
  PV_Watt: [0, 8000], PV_Volt: [0, 600], PV_Amp: [0, 150], PV_Efi: [0, 100],
  Output_Load_W: [0, 8000], Output_Load_VA: [0, 9000], Output_Load_A: [0, 80], Output_Load_P: [0, 150],
  Batt_Volt: [10, 70], Batt_Status: [0, 100], Batt_Flow_A: [0, 300], Batt_Flow_W: [0, 9000],
  AC_Volt: [0, 400], AC_Freq: [0, 80], AC_Amp: [0, 100], AC_Watt: [0, 9000],
  Output_Volt: [0, 400], Output_Freq: [0, 80], Inv_Fan: [0, 100],
  Inv_Temp: 'text', In_Mode: 'text', Last_Update: 'stamp'
};
const REQUIRED = ['PV_Watt', 'Output_Load_W', 'Batt_Volt', 'Batt_Status', 'AC_Volt', 'Last_Update'];

const DEFAULT_MAP = { version: 1, fields: [
  { key: 'PV_Watt', cls: 'd-data', index: 0 }, { key: 'PV_Volt', cls: 'd-data', index: 1 }, { key: 'PV_Amp', cls: 'd-data', index: 2 }, { key: 'PV_Efi', cls: 'd-data', index: 3 },
  { key: 'Output_Load_W', cls: 'd-data', index: 4 }, { key: 'Output_Load_VA', cls: 'd-data', index: 5 }, { key: 'Output_Load_A', cls: 'd-data', index: 6 }, { key: 'Output_Load_P', cls: 'd-data', index: 7 },
  { key: 'Batt_Volt', cls: 'd-data', index: 8 }, { key: 'Batt_Status', cls: 'd-data', index: 9 }, { key: 'Batt_Flow_A', cls: 'd-data', index: 10 }, { key: 'Batt_Flow_W', cls: 'd-data', index: 11 },
  { key: 'AC_Volt', cls: 'd-data', index: 12 }, { key: 'AC_Freq', cls: 'd-data', index: 13 }, { key: 'AC_Amp', cls: 'd-data', index: 14 }, { key: 'AC_Watt', cls: 'd-data', index: 15 },
  { key: 'Output_Volt', cls: 'i-d-m-r', index: 0 }, { key: 'Output_Freq', cls: 'i-d-m-l', index: 0 },
  { key: 'Inv_Temp', cls: 'y-fil-l', index: 0 }, { key: 'Inv_Fan', cls: 'y-fil-m', index: 0 }, { key: 'In_Mode', cls: 'y-fil-r', index: 0 },
  { key: 'Last_Update', cls: 'u-fil-l', index: 0 }
] };

/** A mapping from a file or from the AI is only used when it has exactly this shape. Returns the cleaned mapping or null. */
function cleanMap(m) {
  if (!m || typeof m !== 'object' || !Array.isArray(m.fields) || m.fields.length < REQUIRED.length || m.fields.length > 40) return null;
  const seen = new Set(), fields = [];
  for (const f of m.fields) {
    if (!f || typeof f !== 'object' || !Object.hasOwn(LIMITS, f.key) || seen.has(f.key)) return null;
    if (typeof f.cls !== 'string' || !/^[A-Za-z0-9_-]{1,40}$/.test(f.cls) || !Number.isInteger(f.index) || f.index < 0 || f.index > 63) return null;
    seen.add(f.key); fields.push({ key: f.key, cls: f.cls, index: f.index });
  }
  if (!REQUIRED.every(k => seen.has(k))) return null;
  return { version: Number.isInteger(m.version) ? m.version : 1, fields };
}

const ENTITIES = { '&amp;': '&', '&lt;': '<', '&gt;': '>', '&nbsp;': ' ', '&quot;': '"', '&#39;': "'" };
function clean(inner) {
  return String(inner).replace(/<[^>]*>/g, ' ')
    .replace(/&#(\d{1,5});/g, (_, n) => String.fromCodePoint(Number(n)))
    .replace(/&(amp|lt|gt|nbsp|quot);|&#39;/g, m => ENTITIES[m] ?? m)
    .replace(/\s+/g, ' ').trim();
}

/** All "leaf" boxes of the page, grouped by each class name they carry, in page order. */
function pageTexts(html) {
  const by = new Map();
  const re = /<div\s+class="([^"]*)"[^>]*>((?:(?!<\/?div)[\s\S])*)<\/div>/g;
  for (const m of String(html).matchAll(re)) {
    const text = clean(m[2]);
    for (const c of m[1].split(/\s+/).filter(Boolean)) { if (!by.has(c)) by.set(c, []); by.get(c).push(text); }
  }
  return by;
}

/** Read one page with one mapping. Returns { ok, data, problems }. A reading outside its safe range is a problem, never stored. */
function buildReading(html, map) {
  const by = pageTexts(html), data = {}, problems = [];
  for (const f of map.fields) {
    const raw = (by.get(f.cls) || [])[f.index];
    const limit = LIMITS[f.key];
    if (raw === undefined || raw === '') { problems.push(`${f.key}: nothing at ${f.cls}[${f.index}]`); continue; }
    if (limit === 'text') {
      const t = raw.replace(/℃/g, 'C').slice(0, 40);
      if (!/^[\w ,.\-+]{1,40}$/.test(t)) { problems.push(`${f.key}: unreadable text`); continue; }
      data[f.key] = t;
    } else if (limit === 'stamp') {
      if (!STAMP.test(raw)) { problems.push(`${f.key}: not a time stamp`); continue; }
      data[f.key] = raw;
    } else {
      if (!NUMBER.test(raw)) { problems.push(`${f.key}: not a number`); continue; }
      const n = parseFloat(raw);
      if (!Number.isFinite(n) || n < limit[0] || n > limit[1]) { problems.push(`${f.key}: ${n} outside ${limit[0]}..${limit[1]}`); continue; }
      data[f.key] = raw;
    }
  }
  const missing = REQUIRED.filter(k => !(k in data));
  if (missing.length) return { ok: false, data: {}, problems: problems.concat('missing ' + missing.join(',')) };
  // The page has one battery current/power pair. Line mode is charging; battery mode is discharging (rule, checked when it happens).
  const flowA = data.Batt_Flow_A ?? '0 A', flowW = data.Batt_Flow_W ?? '0 W';
  const discharging = /batter/i.test(data.In_Mode || '');
  delete data.Batt_Flow_A; delete data.Batt_Flow_W;
  data.Batt_Charge_A = discharging ? '0 A' : flowA; data.Batt_Charge_W = discharging ? '0 W' : flowW;
  data.Batt_Discharge_A = discharging ? flowA : '0 A'; data.Batt_Discharge_W = discharging ? flowW : '0 W';
  return { ok: problems.length === 0 || REQUIRED.every(k => k in data), data, problems };
}

/** Do two readings of the same moment agree? Account-key reading is slower, so the allowance is wide; this only catches a mapping that points at the wrong box. */
function agrees(live, reference) {
  const pairs = [['Batt_Volt', 2], ['Batt_Status', 15], ['AC_Volt', 30], ['Output_Load_W', 900], ['PV_Watt', 1200]];
  let compared = 0;
  for (const [k, tol] of pairs) {
    const a = parseFloat(live[k]), b = parseFloat(reference?.[k]);
    if (!Number.isFinite(a) || !Number.isFinite(b)) continue;
    compared++;
    if (Math.abs(a - b) > tol) return { ok: false, why: `${k}: page ${a}, account ${b}` };
  }
  return compared >= 3 ? { ok: true } : { ok: false, why: 'too few readings to compare with the account reading' };
}

class LivePage {
  constructor({ deviceId, poller, fetchImpl = fetch, now = Date.now, mapFile = null, origin = REAL_ORIGIN, msp = 3200, intervalMs = 10_000,
    ai = null, repairLog = null, log = () => {} }) {
    if (!/^[A-Za-z0-9]{6,32}$/.test(String(deviceId || ''))) throw new Error('invalid live page id');
    Object.assign(this, { deviceId, poller, fetch: fetchImpl, now, mapFile, origin, msp, intervalMs, ai, repairLog, log });
    this.busy = false; this.nextAt = 0; this.fails = 0; this.bad = 0; this.lastOkAt = null; this.lastError = null; this.repairs = []; this.repairing = false;
    this.mapSource = 'built-in'; this.map = this._load();
    this._publish();
  }
  _load() {
    try {
      if (this.mapFile && fs.existsSync(this.mapFile)) {
        const m = cleanMap(JSON.parse(fs.readFileSync(this.mapFile, 'utf8')));
        if (m) { this.mapSource = 'file'; return m; }
      }
    } catch (_) { /* an unreadable file means the built-in mapping */ }
    return DEFAULT_MAP;
  }
  _publish() {
    this.poller.live = { on: true, ok: this.lastError === null && this.lastOkAt !== null, lastOkAt: this.lastOkAt, problem: this.lastError,
      map: this.mapSource, repairsToday: this.repairs.filter(t => this.now() - t < 86_400_000).length };
  }
  async tick() {
    const t = this.now();
    if (this.busy || t < this.nextAt) return 'wait';
    this.busy = true;
    try {
      const url = `${this.origin}/index-data.php?dev_id=${encodeURIComponent(this.deviceId)}&dev_dm=0&msp=${this.msp}&dt=null`;
      let r;
      try { r = await this.fetch(url, { headers: { Accept: 'text/html', 'User-Agent': 'SolarMaster-server' }, signal: AbortSignal.timeout(8_000) }); }
      catch (_) { return this._fail(t, 'page not reachable', 'error'); }
      if (r.status === 403 || r.status === 429) { this.nextAt = t + 10 * 60_000; return this._fail(t, `page answered ${r.status}; pausing 10 minutes`, 'blocked', true); }
      if (!r.ok) return this._fail(t, `page answered ${r.status}`, 'error');
      let html;
      try { html = await r.text(); } catch (_) { return this._fail(t, 'page answer unreadable', 'error'); }
      if (html.length > 200_000) return this._fail(t, 'page answer too large', 'error');
      const out = buildReading(html, this.map);
      if (!out.ok) {
        this.bad++;
        this._fail(t, 'numbers not readable: ' + out.problems.slice(0, 3).join('; '), 'unreadable', true);
        if (this.bad >= 3) this._maybeRepair(html, out.problems).catch(() => {});
        return 'unreadable';
      }
      this.fails = 0; this.bad = 0; this.lastError = null; this.lastOkAt = t; this.nextAt = t + this.intervalMs - 500;
      this.poller.accept(out.data, t, 'live');
      this._publish();
      return 'ok';
    } finally { this.busy = false; }
  }
  _fail(t, why, word, keepSchedule = false) {
    this.fails++; this.lastError = why;
    if (!keepSchedule || this.nextAt <= t) this.nextAt = t + Math.min(300_000, this.intervalMs * 2 ** Math.min(this.fails, 5));
    if (this.fails === 1 || this.fails % 30 === 0) { try { this.log('live page: ' + why); } catch (_) { /* logging only */ } }
    this._publish();
    return word;
  }
  /** Ask for a new mapping at most 3 times a day and 30 minutes apart. Needs the account-key reading to prove the answer. */
  async _maybeRepair(html, problems) {
    if (!this.ai || this.repairing) return 'none';
    const t = this.now();
    this.repairs = this.repairs.filter(x => t - x < 86_400_000);
    if (this.repairs.length >= 3 || (this.repairs.length && t - this.repairs[this.repairs.length - 1] < 30 * 60_000)) return 'limit';
    const ref = this.poller.apiData, refFresh = this.poller.latest && this.poller.apiData && this.poller.lastApiAt && t - this.poller.lastApiAt < 3 * 60_000;
    if (!ref || !refFresh) {
      if (t - (this.lastNoRef ?? -Infinity) < 30 * 60_000) return 'none';
      this.lastNoRef = t; return this._note('no fresh account reading to check against', problems);
    }
    this.repairing = true; this.repairs.push(t);
    try {
      const proposed = await this.ai.propose({ texts: [...pageTexts(html)].map(([c, v]) => [c, v.slice(0, 24)]).slice(0, 80), old: this.map, problems: problems.slice(0, 6), reference: ref });
      const map = cleanMap(proposed);
      if (!map) return this._note('AI answer was not a valid mapping', problems);
      const out = buildReading(html, map);
      if (!out.ok || out.problems.length) return this._note('new mapping fails the safe ranges: ' + out.problems.slice(0, 2).join('; '), problems);
      const same = agrees(out.data, ref);
      if (!same.ok) return this._note('new mapping disagrees with the account reading (' + same.why + ')', problems);
      this._save(map);
      this.map = map; this.mapSource = 'ai'; this.bad = 0;
      this._record({ ok: true, fields: map.fields.length });
      try { this.log('live page: reading format changed; new mapping accepted after checks'); } catch (_) { /* logging only */ }
      return 'repaired';
    } catch (e) { return this._note('AI repair failed: ' + String(e?.message ?? e).slice(0, 60), problems); }
    finally { this.repairing = false; this._publish(); }
  }
  _note(why, problems) { this._record({ ok: false, why, problems: problems.slice(0, 3) }); try { this.log('live page: ' + why); } catch (_) { /* logging only */ } return 'rejected'; }
  _record(o) { try { if (this.repairLog) fs.appendFileSync(this.repairLog, JSON.stringify({ at: new Date(this.now()).toISOString(), ...o }) + '\n'); } catch (_) { /* best effort */ } }
  _save(map) {
    if (!this.mapFile) return;
    try {
      if (fs.existsSync(this.mapFile)) fs.copyFileSync(this.mapFile, this.mapFile + '.prev');
      const tmp = this.mapFile + '.tmp';
      fs.writeFileSync(tmp, JSON.stringify(map, null, 1), { mode: 0o600 }); fs.renameSync(tmp, this.mapFile);
    } catch (_) { /* the mapping still applies in memory */ }
  }
}

const REPAIR_SCHEMA = { type: 'object', additionalProperties: false, required: ['fields'], properties: { fields: { type: 'array', items: {
  type: 'object', additionalProperties: false, required: ['key', 'cls', 'index'],
  properties: { key: { type: 'string' }, cls: { type: 'string' }, index: { type: 'integer' } } } } } };

/** The only thing the AI is asked: where on the page is each named reading. Nothing else, and its answer is checked before use. */
function createRepairAi(provider) {
  return { async propose({ texts, old, problems, reference }) {
    const system = 'You map the text boxes of a solar inverter status web page to named readings. Reply only with the JSON mapping. '
      + 'Each field is {key, cls, index}: the CSS class name of the boxes and the zero-based position among the boxes with that class, in page order. '
      + 'Use exactly these keys: ' + Object.keys(LIMITS).join(', ') + '. Batt_Flow_A and Batt_Flow_W are the battery current and power pair on the page.';
    const refShort = Object.fromEntries(['PV_Watt', 'Output_Load_W', 'Batt_Volt', 'Batt_Status', 'AC_Volt', 'AC_Freq', 'Last_Update'].map(k => [k, reference?.[k]]));
    const user = JSON.stringify({ problems, oldMapping: old.fields, reference: refShort, boxesByClass: texts });
    const res = await provider.complete({ system, user, maxOutputTokens: 1200, schema: REPAIR_SCHEMA });
    if (!res || !res.text) throw new Error('empty answer');
    return JSON.parse(res.text);
  } };
}

module.exports = { LivePage, liveOrigin, buildReading, pageTexts, cleanMap, agrees, createRepairAi, DEFAULT_MAP, LIMITS, REQUIRED };
