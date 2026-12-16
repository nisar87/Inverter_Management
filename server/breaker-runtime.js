'use strict';
// The server's grid-breaker decision loop. It looks at the live readings, asks control-logic.decide() what to do, and
//   - ALWAYS records the answer (dry run): the owner and the engineer can see what it WOULD do, on real data;
//   - hands the answer to the command sender ONLY when a sender was given. The sender itself still refuses unless all
//     three switches (enabled, breakerSwitchingApproved, commandsEnabled) are true and dryRun is false.
// Anything unknown stays unknown: a missing number makes decide() hold and say why. This file invents no electrical limits.
//
//   const rt = createBreakerRuntime({ getLatest, getSettings, stateFile, logFile, sender, flags, now, bankWh, extra });
//   rt.tick()      // call every few seconds; never throws
//   rt.status()    // small, secret-free summary for the phone / engineer
const fs = require('fs');
const path = require('path');
const { decide, COVER } = require('./control-logic');

const num = (v) => typeof v === 'number' && Number.isFinite(v);
const toNum = (v) => { const t = String(v ?? '').trim(); return /^-?\d+(\.\d+)?/.test(t) ? parseFloat(t) : null; };
const GRID_ON_V = 180;                 // same threshold as breaker-readback.js
const MAX_GAP_MS = 3 * 60_000;         // a gap in samples longer than this restarts the "sustained" counters
const SAMPLE_KEEP_MS = 70 * 60_000;
const GRACE_MS = 150_000;              // a short dip (up to 2.5 min) below the cover line does not restart the sunshine counter
const LEASE_MS = 60_000;
const BATTERY_MARGIN_PCT = 5;          // we treat the reported battery % as 5 points optimistic (a lower bound is what the rules want)

function createBreakerRuntime(opts) {
  const o = opts || {};
  const now = o.now || (() => Date.now());
  const flags = o.flags || {};          // { enabled, breakerSwitchingApproved } (the same words the rules use)
  const sender = o.sender || null;
  const bankWh = num(o.bankWh) && o.bankWh > 0 ? o.bankWh : undefined;   // owner-set battery energy; unset = runway unknown = hold
  const extra = typeof o.extra === 'function' ? o.extra : () => ({});    // externalLoadW, pumpEvidence, meterReconnectAllowed, chargeA, manualOverride when known
  const samples = [];                   // { t, solarW, loadW }
  let solarSince = null, solarFailSince = null, deficitSince = null, lastSampleAt = null, lastSampledFetch = null;
  let persisted = { lastSwitchAtMs: now(), cutByUs: false, transitions: [] };   // after a restart we wait one dwell before any switch
  try { if (o.stateFile) persisted = { ...persisted, ...JSON.parse(fs.readFileSync(o.stateFile, 'utf8')) }; } catch (e) { /* first run */ }
  const save = () => { if (!o.stateFile) return; try { fs.mkdirSync(path.dirname(o.stateFile), { recursive: true, mode: 0o700 }); fs.writeFileSync(o.stateFile + '.tmp', JSON.stringify(persisted), { mode: 0o600 }); fs.renameSync(o.stateFile + '.tmp', o.stateFile); } catch (e) { /* best effort */ } };
  // A fault is remembered across restarts. The owner clears it by creating the clear-fault file in the state folder (see README).
  const faultOnDisk = () => persisted.fault && persisted.fault.code ? persisted.fault : null;
  function checkClearFile() {
    if (o.clearFaultFile && faultOnDisk() && fs.existsSync(o.clearFaultFile)) {
      try { fs.unlinkSync(o.clearFaultFile); } catch (e) { return; }
      if (sender && typeof sender.clearFault === 'function') sender.clearFault({ owner_ok: true });
      persisted.fault = null; save();
    }
  }
  function noteFault() {
    const f = sender && sender.fault;
    if (f && !faultOnDisk()) { persisted.fault = { code: f.code, at: f.at }; save(); }
  }
  let last = { at: null, action: 'hold', reason: 'not started yet', alerts: [] };
  let lastLogged = '';
  let sending = false;

  function record(settings, latest, t) {
    if (!latest || !latest.data || latest.fetchedAt === lastSampledFetch) return;
    lastSampledFetch = latest.fetchedAt;
    const d = latest.data, solarW = toNum(d.PV_Watt), loadW = toNum(d.Output_Load_W);
    if (solarW === null || loadW === null) { solarSince = null; deficitSince = null; return; }
    if (lastSampleAt !== null && t - lastSampleAt > MAX_GAP_MS) { solarSince = null; deficitSince = null; }
    lastSampleAt = t;
    samples.push({ t, solarW, loadW });
    while (samples.length && t - samples[0].t > SAMPLE_KEEP_MS) samples.shift();
    const surplus = solarW >= settings.solarOffW && solarW >= loadW * COVER;
    const deficit = solarW <= settings.solarOnW && loadW > solarW;
    if (surplus) { solarSince = solarSince ?? t; solarFailSince = null; }
    else { solarFailSince = solarFailSince ?? t; if (t - solarFailSince > GRACE_MS) solarSince = null; }
    deficitSince = deficit ? (deficitSince ?? t) : null;
  }

  function buildState(settings, latest, t) {
    const d = latest && latest.data ? latest.data : {};
    const ageMs = latest && Number.isFinite(latest.fetchedAt) ? t - latest.fetchedAt : NaN;
    const acV = toNum(d.AC_Volt), batt = toNum(d.Batt_Status);
    const closed = acV === null ? undefined : acV >= GRID_ON_V;
    const recent = persisted.transitions.filter((x) => t - x < 3_600_000);
    const ex = extra() || {};
    return {
      enabled: flags.enabled === true, breakerSwitchingApproved: flags.breakerSwitchingApproved === true,
      manualOverride: ex.manualOverride === true || (ex.manualOverride && typeof ex.manualOverride === 'object') ? ex.manualOverride : false,
      // This server is the one controller. The lease is only a statement of that and is renewed every tick; fencing is in the connector.
      lease: { held: true, generation: 1, validUntilMs: t + LEASE_MS }, authorityGeneration: 1,
      inverter: { ageMs, solarW: toNum(d.PV_Watt), loadW: toNum(d.Output_Load_W), gridInputPresent: closed },
      // The breaker reading is the inverter's own grid input, NOT the Tuya cloud. (A real power cut looks the same as an open breaker.)
      breaker: { ageMs, closed, powerW: toNum(d.AC_Watt), source: 'vendor-grid-input' },
      batteryLowPct: batt === null ? undefined : Math.max(0, batt - BATTERY_MARGIN_PCT), reserveRequiredPct: undefined, bankWh,
      externalLoadW: ex.externalLoadW, pumpEvidence: ex.pumpEvidence, meterReconnectAllowed: ex.meterReconnectAllowed, chargeA: ex.chargeA,
      openCause: persisted.cutByUs ? 'CONTROLLER_CONFIRMED' : undefined, faultOrTrip: ex.faultOrTrip === true ? true : undefined,
      solarSustainedMin: solarSince === null ? 0 : (t - solarSince) / 60_000, deficitSustainedMin: deficitSince === null ? 0 : (t - deficitSince) / 60_000,
      lastSwitchAtMs: persisted.lastSwitchAtMs, lastChargeChangeAtMs: persisted.lastChargeChangeAtMs ?? persisted.lastSwitchAtMs, transitionsLastHour: recent.length,
    };
  }

  function logChange(entry) {
    const sig = entry.action + '|' + entry.reason;
    if (sig === lastLogged || !o.logFile) return;
    lastLogged = sig;
    try { fs.mkdirSync(path.dirname(o.logFile), { recursive: true, mode: 0o700 }); fs.appendFileSync(o.logFile, JSON.stringify(entry) + '\n', { mode: 0o600 }); } catch (e) { /* best effort */ }
  }

  async function tick() {
    if (sending) return last;
    try {
      const t = now();
      checkClearFile();
      const settings = o.getSettings();
      const latest = o.getLatest();
      record(settings, latest, t);
      const state = buildState(settings, latest, t);
      // The owner's one supervised test: a file that only someone on the server can create. It is removed first, so it can never repeat.
      if (sender && o.armTestFile && fs.existsSync(o.armTestFile)) {
        try { fs.unlinkSync(o.armTestFile); } catch (e) { /* if it cannot be removed, do not run */ return last; }
        const batt = state.batteryLowPct;
        if (faultOnDisk()) {
          last = { ...last, at: t, armTest: { outcome: 'refused', reason: 'fault remembered from before; owner must check the breaker and clear it' } };
          logChange({ at: t, action: 'armtest', reason: 'refused: fault remembered from before' });
          return last;
        }
        persisted.cutByUs = true; save();     // written BEFORE any OFF is sent: after a restart we still know we may have cut the grid
        sending = true;
        try {
          const res = await sender.armTest({ owner_ok: true, testId: 'owner-' + t, batteryHigh: num(batt) && batt >= (o.armTestMinBatteryPct || 80), gridPresent: state.breaker.closed === true, loadLowW: state.inverter.loadW },
            { state: { ...state, manualOverride: false }, settings, now: t });
          last = { ...last, at: t, armTest: { outcome: res.outcome, reason: res.reason, step: res.step } };
          logChange({ at: t, action: 'armtest', reason: String(res.outcome) + (res.reason ? ': ' + res.reason : '') });
          if (res.outcome === 'armtest-ok') { persisted.cutByUs = false; persisted.lastSwitchAtMs = now(); save(); }
          else if (res.outcome === 'refused' || res.outcome === 'dry-run') { persisted.cutByUs = false; save(); }   // nothing was sent
          noteFault();
        } finally { sending = false; }
        return last;
      }
      const decision = decide(state, settings, t);
      last = { at: t, action: decision.action, amps: decision.amps, reason: decision.reason, wouldHaveDone: decision.wouldHaveDone, alerts: (decision.alerts || []).slice(0, 5) };
      logChange({ at: t, action: decision.action, reason: decision.reason, wouldHaveDone: decision.wouldHaveDone, flags: { enabled: state.enabled, approved: state.breakerSwitchingApproved },
        // The numbers behind the decision, so a hold can be explained afterwards (no secrets here).
        inputs: { solarW: state.inverter.solarW, loadW: state.inverter.loadW, battPct: state.batteryLowPct, sunMin: Math.round(state.solarSustainedMin * 10) / 10, gridIn: state.breaker.closed, extW: state.externalLoadW, pump: state.pumpEvidence } });
      if (sender && decision.action !== 'hold' && faultOnDisk()) {
        last.sent = { outcome: 'refused', reason: 'fault remembered from before; owner must check the breaker and clear it' };
      } else if (sender && decision.action !== 'hold') {
        sending = true;
        try {
          if (decision.action === 'cut_grid') { persisted.cutByUs = true; save(); }   // written BEFORE the OFF is sent
          const id = 'rt-' + decision.action + '-' + Math.floor(t / 60_000);
          const ctx = { state, settings, now: t, getFreshState: async () => { const t2 = now(); return { state: buildState(settings, o.getLatest(), t2), settings, now: t2 }; } };
          const res = await sender.send({ id, action: decision.action, amps: decision.amps, reason: decision.reason }, ctx);
          last.sent = { outcome: res.outcome, reason: res.reason };
          if (decision.action === 'cut_grid' && (res.outcome === 'refused' || res.outcome === 'dry-run')) { persisted.cutByUs = false; save(); }   // nothing was sent
          noteFault();
          if (res.outcome === 'confirmed' || res.outcome === 'sent') {
            const t3 = now();
            if (decision.action === 'cut_grid') { persisted.cutByUs = true; persisted.transitions.push(t3); persisted.lastSwitchAtMs = t3; }
            if (decision.action === 'restore_grid') { persisted.cutByUs = false; persisted.transitions.push(t3); persisted.lastSwitchAtMs = t3; }
            if (decision.action === 'set_charge_amps') persisted.lastChargeChangeAtMs = t3;
            persisted.transitions = persisted.transitions.filter((x) => t3 - x < 3_600_000);
            save();
          }
        } finally { sending = false; }
      }
    } catch (e) { last = { at: now(), action: 'hold', reason: 'decision loop error: ' + String((e && e.message) || e).slice(0, 80), alerts: [] }; sending = false; }
    return last;
  }

  function status() {
    const sc = sender ? sender.config() : null;
    return { last, mode: !sender ? 'dry-run (no sender)' : (sc && sc.dryRun === false && sc.enabled && sc.breakerSwitchingApproved && sc.commandsEnabled ? 'live' : 'dry-run (gates closed)'),
      fault: (sender && sender.fault ? { code: sender.fault.code, at: sender.fault.at } : faultOnDisk()), cutByUs: persisted.cutByUs === true, flags: { enabled: flags.enabled === true, breakerSwitchingApproved: flags.breakerSwitchingApproved === true } };
  }
  /** The same state the loop decides on, for the owner-request handler. -> { state, settings, now } */
  function snapshot() { const t = now(); const settings = o.getSettings(); return { state: buildState(settings, o.getLatest(), t), settings, now: t }; }
  /** A confirmed switch made for the owner's request: the loop must know, so its dwell time and "cut by us" memory stay true. */
  function noteManual(closed) {
    const t = now();
    persisted.cutByUs = closed !== true; persisted.transitions.push(t); persisted.lastSwitchAtMs = t;
    persisted.transitions = persisted.transitions.filter((x) => t - x < 3_600_000);
    save();
  }
  /** For the owner-request handler: a fault (in memory or remembered from before a restart) stops every request. */
  function faulted() { return !!((sender && sender.fault) || faultOnDisk()); }
  /** Written BEFORE a manual OFF is sent (true) and undone if nothing was sent (false). */
  function markCut(v) { persisted.cutByUs = v === true; save(); }
  function afterManual() { noteFault(); }
  /** The last real actions (cuts, restores, charge changes, test), newest first. Holds are left out: they are not something the system did. */
  function events(limit = 50) {
    if (!o.logFile) return [];
    let lines; try { lines = fs.readFileSync(o.logFile, 'utf8').split('\n'); } catch (e) { return []; }
    const out = [];
    for (let i = lines.length - 1; i >= 0 && out.length < limit; i--) {
      let e; try { e = JSON.parse(lines[i]); } catch (_) { continue; }
      if (!e || !Number.isFinite(e.at) || !e.action || e.action === 'hold') continue;
      out.push({ at: e.at, action: String(e.action).slice(0, 30), reason: String(e.reason || '').slice(0, 160), inputs: e.inputs && typeof e.inputs === 'object' ? e.inputs : null });
    }
    return out;
  }
  return { tick, status, events, snapshot, noteManual, faulted, markCut, afterManual, _state: () => ({ persisted, samples }) };
}

module.exports = { createBreakerRuntime };
