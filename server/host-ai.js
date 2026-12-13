'use strict';
// The server as its own observer for the AI learning campaign (advice only, never equipment).
// Until now a paid consultation needed the controller PHONE to upload telemetry and minute history and to ask.
// Phones now only display what the server collects, so nothing ever qualified and nothing was asked.
// This module turns the vendor snapshot the server already polled into one minute-history row under a fixed
// host identity, and asks the campaign for a consultation through the SAME gates as a phone would
// (authority tag, fresh matching observation, equipment identity, reservation, ledger, cap).
// Off unless HOST_AI=1 (and HOST_COLLECTS=1 so the server really is the collector).
const crypto = require('crypto');
const { CONSULT2_VERSION } = require('./ai-advisor');
const { qualifyDetail } = require('./intensive-runtime');

const HOST_ID = 'host-collector-1';
const FRESH = 120000, SLOT = 30 * 60000, RETRY = 10 * 60000, LOG_EVERY = 10 * 60000;
// The vendor publishes a new report about every 5 minutes. A report up to 6 minutes old is still the newest one that exists.
// Phones keep the strict 2 minute rule; only this server-built context widens it.
const MAX_REPORT_AGE_MIN = 6, ROW_SLACK_MS = MAX_REPORT_AGE_MIN * 60000 + FRESH;
const MONTHS = { jan: 0, feb: 1, mar: 2, apr: 3, may: 4, jun: 5, jul: 6, aug: 7, sep: 8, oct: 9, nov: 10, dec: 11 };
const STRICT = /^\s*(-?\d+(?:\.\d+)?)\s*[A-Za-z%]{0,4}\s*$/;

function num(v, lo, hi) {
  if (typeof v === 'number') return Number.isFinite(v) && v >= lo && v <= hi ? v : null;
  if (typeof v !== 'string') return null;
  const m = STRICT.exec(v);
  if (!m) return null;
  const n = Number(m[1]);
  return Number.isFinite(n) && n >= lo && n <= hi ? n : null;
}
const text = v => (typeof v === 'string' && v.trim() && v.length <= 100 && !/[\u0000-\u001f\u007f]/.test(v) ? v.trim() : null);

/** "Update: 06:06 8-Dec-26" in the vendor's zone (fixed offset, Pakistan has no DST) -> epoch ms or null. */
function vendorTime(s, offsetMin) {
  const m = /(\d{1,2}):(\d{2})\s+(\d{1,2})-([A-Za-z]{3})-(\d{2})/.exec(String(s ?? ''));
  if (!m || MONTHS[m[4].toLowerCase()] === undefined) return null;
  const ms = Date.UTC(2000 + Number(m[5]), MONTHS[m[4].toLowerCase()], Number(m[3]), Number(m[1]), Number(m[2])) - offsetMin * 60000;
  return Number.isFinite(ms) ? ms : null;
}

/** One minute-history sample and the telemetry status from a vendor "data" object. Unknown stays null, never zero. */
function fromVendor(data, fetchedAt, offsetMin) {
  const d = data && typeof data === 'object' ? data : {};
  const temps = String(d.Inv_Temp ?? '').match(/-?\d+(?:\.\d+)?/g)?.map(Number).filter(v => v >= -40 && v <= 125).slice(0, 8) ?? [];
  const lastUpdate0 = String(d.Last_Update ?? '').replace(/^\s*Update:/i, '').trim();
  const stampAt = vendorTime(lastUpdate0, offsetMin);
  const sample = {
    // One vendor report = one minute of history, stamped at the vendor's own time (never one row per poll).
    minute: stampAt !== null && stampAt <= fetchedAt + 60000 ? Math.floor(stampAt / 60000) : Math.floor(fetchedAt / 60000),
    acV: num(d.AC_Volt, 0, 5000), acHz: num(d.AC_Freq, 0, 200), outV: num(d.Output_Volt, 0, 5000),
    loadVA: num(d.Output_Load_VA, 0, 150000), loadW: num(d.Output_Load_W, 0, 150000), loadPct: num(d.Output_Load_P, 0, 100),
    battV: num(d.Batt_Volt, 0.000001, 500), chargeA: num(d.Batt_Charge_A, 0, 500), dischargeA: num(d.Batt_Discharge_A, 0, 500),
    reportedSoc: num(d.Batt_Status, 0, 100), pvV: num(d.PV_Volt, 0, 5000), pvW: num(d.PV_Watt, 0, 150000),
    temps: temps.length ? temps : null, mode: text(d.In_Mode) ?? text(d.Inv_Mode), faultCode: text(d.Dev_Error)
  };
  const lastUpdate = String(d.Last_Update ?? '').replace(/^\s*Update:/i, '').trim();
  const at = vendorTime(lastUpdate, offsetMin);
  const age = at === null || at > fetchedAt + 60000 ? -1 : Math.max(0, Math.floor((fetchedAt - at) / 60000));
  const status = { oPvW: sample.pvW, oLoadW: sample.loadW, oBattV: sample.battV, fetchedAt, updateAgeMin: age, lastUpdate };
  return { sample, status };
}

class HostAi {
  constructor({ authority, shared, history, intensive, poller, financeProjection = null, now = Date.now, offsetMin = 300, log = () => {} }) {
    Object.assign(this, { authority, shared, history, intensive, poller, financeProjection, now, offsetMin, log });
    this.credential = crypto.randomBytes(24).toString('hex'); // process-local, never sent anywhere
    this.lastMinute = 0; this.lastLogAt = -Infinity; this.busy = false; this.lastRoutineTry = -Infinity; this.hold = new Map(); this.last = null;
  }
  /** The history may accept the host identity for the current controller generation only. */
  isHost(id, generation) { return id === HOST_ID && Number.isSafeInteger(generation) && generation >= 1 && generation === this.authority.generation; }
  _authority() {
    const a = this.authority, self = this;
    return {
      get generation() { return a.generation; },
      advisoryAuthorityTag: (id, g) => (self.isHost(id, g) ? `host:${g}` : null),
      authenticate: c => (c === self.credential ? HOST_ID : null)
    };
  }
  _context(telemetry) {
    const shared = Object.create(this.shared);
    Object.defineProperty(shared, 'currentTelemetry', { value: () => telemetry });
    return { authority: this._authority(), shared, history: this.history, financeProjection: this.financeProjection,
      id: HOST_ID, credential: this.credential, generation: this.authority.generation,
      maxAgeMin: MAX_REPORT_AGE_MIN, slackMs: ROW_SLACK_MS };
  }
  _result(kind, r) {
    const line = `${kind}:${r?.status ?? 'none'}${r?.why ? ' (' + r.why + ')' : ''}${r?.costMicroUsd !== undefined ? ' cost=' + r.costMicroUsd : ''}`;
    const n = this.now();
    // Log when the outcome changes, and repeat an unchanged one at most every ten minutes, so the VM journal stays readable.
    const shape = line.replace(/\d+/g, '#');   // a growing age is the same problem, not a new one
    if (shape !== this.last || n - this.lastLogAt >= LOG_EVERY) { this.last = shape; this.lastLogAt = n; this.log('host-ai ' + line); }
    return r;
  }
  /** One step, called about once a minute. Never throws; returns a short word for tests and logs. */
  async tick() {
    if (this.busy) return 'busy';
    this.busy = true;
    try {
      const rt = this.intensive;
      if (!rt || this.authority.generation < 1) return this._result('wait', { status: 'no_generation' }).status;
      const lat = this.poller.latest, n = this.now();
      if (!lat || !Number.isSafeInteger(lat.fetchedAt) || lat.fetchedAt > n || n - lat.fetchedAt > FRESH)
        return this._result('wait', { status: 'stale_data' }).status;
      const { sample, status } = fromVendor(lat.data, lat.fetchedAt, this.offsetMin);
      const generation = this.authority.generation;
      if (status.updateAgeMin < 0) return this._result('wait', { status: 'vendor_report_time_unreadable' }).status;
      if (sample.minute > this.lastMinute && status.updateAgeMin <= MAX_REPORT_AGE_MIN) {
        const has = Object.entries(sample).some(([k, v]) => k !== 'minute' && v !== null);
        if (!has) return this._result('wait', { status: 'no_measurements' }).status;
        const a = this.history.append(HOST_ID, { streamId: this.history.streamId, generation, samples: [sample] });
        if (!a.ok && a.reason !== 'minute_conflict') return this._result('history', { status: a.reason }).status;
        this.lastMinute = sample.minute;
      }
      const ctx = this._context({ by: HOST_ID, generation, ageMs: n - lat.fetchedAt, atMs: lat.fetchedAt, receivedAt: n, status });
      rt.observe(ctx);
      const ctxQ = { ...ctx, now: this.now() };
      const s = rt.status();
      if (s.state !== 'active') {
        const d = qualifyDetail(ctxQ);
        return this._result('campaign', { status: s.state, why: d.ok ? undefined : d.why }).status;
      }
      const base = { schema: CONSULT2_VERSION, providerMode: 'intensive', campaignId: s.campaignId, evidence: { currentPrinciples: [] } };
      const tries = [];
      const event = rt.eventOpportunity(ctx, s);
      if (event) tries.push(['event', { ...base, trigger: 'CAMPAIGN_EVENT', eventKey: event.key }]);
      if (s.reviewOpportunityDay > 0) tries.push(['daily', { ...base, trigger: 'CAMPAIGN_DAILY_REVIEW', reviewDay: s.reviewOpportunityDay }]);
      if (n - this.lastRoutineTry >= SLOT) tries.push(['routine', { ...base, trigger: 'CAMPAIGN_DISCOVERY' }]);
      for (const [kind, body] of tries) {
        if ((this.hold.get(kind) ?? 0) > n) continue;
        const r = await rt.consult(body, ctx);
        if (r.status === 'no_qualified_observation') {
          // Say why, in words, so the owner can read it on the VM.
          const d = qualifyDetail({ ...ctx, now: this.now() });
          r.why = d.ok ? 'waiting_for_a_vendor_report_inside_the_campaign_window' : d.why;
        }
        // A harmless "not yet" must not use up the 30 minute slot; a real attempt does.
        if (kind === 'routine' && !r.retrySafe) this.lastRoutineTry = n;
        this._result(kind, r);
        // Anything but a real answer or a harmless "not yet" waits before the same kind is tried again.
        if (!['ok', 'cached'].includes(r.status) && !r.retrySafe) this.hold.set(kind, n + RETRY);
        if (r.status === 'ok') return kind + ':ok';
        if (!r.retrySafe && r.status !== 'cached') return kind + ':' + r.status;
      }
      return 'idle';
    } catch (e) {
      return this._result('error', { status: String(e?.message ?? e).slice(0, 60) }).status;
    } finally { this.busy = false; }
  }
}

module.exports = { HostAi, HOST_ID, fromVendor, vendorTime, MAX_REPORT_AGE_MIN };
