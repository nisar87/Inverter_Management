'use strict';
// The ONLY path from a control-logic decision (cut_grid / restore_grid / set_charge_amps) to a Tuya command.
// SAFE BY DEFAULT: it sends nothing unless `enabled`, `breakerSwitchingApproved` and `commandsEnabled` are all exactly true
// AND dryRun is exactly false. Any doubt (stale, disagreement, timeout, error) = do nothing and alert. It never cuts on doubt.
//
//   const sender = createCommandSender({ connector, fence, readBreaker, alert, clock, sleep, ...config });
//   await sender.send(decision, { state, settings, now, getFreshState })   // decision from control-logic.decide
//   await sender.armTest({ owner_ok, batteryHigh, gridPresent, loadLowW }, ctx)   // ONE owner-approved off-then-on cycle
//
// connector      createConnector(...) result (sendCommand, fence, appendLedger). The transport is reached ONLY through it.
// readBreaker()  async -> { closed, ageMs, source }  an INDEPENDENT local reading (never the command reply, never 'cloud').
// Breaker code 'switch': true = closed (grid connected), false = open (grid cut).
const crypto = require('crypto');
const { decide } = require('./control-logic');

const BREAKER_CODE = 'switch';
const HOUR_MS = 3_600_000;
const num = (v) => typeof v === 'number' && Number.isFinite(v);

function createCommandSender(opts) {
  const o = opts || {};
  const connector = o.connector;
  const clock = o.clock || { now: () => Date.now() };
  const sleep = o.sleep || ((ms) => new Promise((r) => setTimeout(r, ms)));
  const readBreaker = o.readBreaker;
  const cfg = {
    enabled: o.enabled === true,
    breakerSwitchingApproved: o.breakerSwitchingApproved === true,
    commandsEnabled: o.commandsEnabled === true,
    dryRun: o.dryRun !== false,                              // default ON
    maxTransitionsPerHour: num(o.maxTransitionsPerHour) ? o.maxTransitionsPerHour : 4,
    cooldownMs: num(o.cooldownMs) ? o.cooldownMs : 10 * 60_000,
    readbackTimeoutMs: num(o.readbackTimeoutMs) ? o.readbackTimeoutMs : 15_000,
    readbackPollMs: num(o.readbackPollMs) ? o.readbackPollMs : 1000,
    maxAgeMs: num(o.maxAgeMs) ? o.maxAgeMs : 30_000,        // how old the state handed to us may be
    chargeAmpsCode: typeof o.chargeAmpsCode === 'string' && o.chargeAmpsCode ? o.chargeAmpsCode : null, // unknown DP code: refuse until set
    armTestMaxLoadW: num(o.armTestMaxLoadW) ? o.armTestMaxLoadW : 500,
  };
  const fence = o.fence;
  const alerts = [];
  const seen = new Map();          // idempotency key -> result (this process)
  const transitions = [];          // timestamps of breaker transitions we sent
  let fault = null;
  let busy = false;
  let armTestUsed = false;

  function raise(level, code, message) {
    const a = { level, code, message };
    alerts.push(a);
    try { if (o.alert) o.alert(a); } catch (e) { /* an alert handler must never break safety logic */ }
    return a;
  }
  function log(step, data) { connector.appendLedger('step', { step, ...data }); }       // throws if the ledger is broken
  function tryLog(step, data) { try { log(step, data); } catch (e) { raise('critical', 'ledger_unavailable', 'Could not write audit line: ' + step); } }

  const gatesOpen = () => cfg.enabled === true && cfg.breakerSwitchingApproved === true && cfg.commandsEnabled === true;
  const gateBlockers = () => ['enabled', 'breakerSwitchingApproved', 'commandsEnabled'].filter((k) => cfg[k] !== true);
  const keyFor = (id, generation) => 'cs-' + crypto.createHash('sha256').update(String(id) + '|' + String(generation)).digest('hex').slice(0, 32);
  function recentTransitions(now) { return transitions.filter((t) => now - t < HOUR_MS); }

  function refuse(reason, extra) {
    raise('warn', 'send_refused', 'Command not sent: ' + reason);
    return { outcome: 'refused', reason, alerts: alerts.slice(-3), ...(extra || {}) };
  }

  // The checks that must hold both when the decision arrives and again right before sending.
  // Returns null when fine, else a reason string.
  function verify(decision, ctx) {
    if (!decision || typeof decision !== 'object') return 'no-decision';
    if (decision.source === 'ai' || decision.advice !== undefined || decision.ai !== undefined) return 'ai-input-rejected';
    if (!['cut_grid', 'restore_grid', 'set_charge_amps'].includes(decision.action)) return 'not-an-action';
    if (typeof decision.id !== 'string' || !decision.id) return 'no-decision-id';
    if (!ctx || !ctx.state || !ctx.settings || !num(ctx.now)) return 'no-state';
    if (Math.abs(clock.now() - ctx.now) > cfg.maxAgeMs) return 'state-stale';
    if (!num(ctx.state.authorityGeneration)) return 'no-generation';
    if (!Number.isInteger(fence) || connector.fence !== fence) return 'fencing-lost';
    if (ctx.state.manualOverride) return 'manual-override';
    // Re-run the pure decision on this state: it checks freshness, lease, dwell, sensor agreement, reserve, approvals.
    const again = decide(ctx.state, ctx.settings, ctx.now);
    if (again.action !== decision.action) return 'decision-no-longer-current';
    if (decision.action === 'set_charge_amps' && again.amps !== decision.amps) return 'decision-no-longer-current';
    return null;
  }

  // Wait for an independent breaker reading that matches `wantClosed`. -> { ok } or { ok:false, kind:'mismatch'|'timeout' }
  async function readBack(wantClosed, sentAt) {
    const deadline = sentAt + cfg.readbackTimeoutMs;
    let sawWrong = false;
    for (;;) {
      try {
        const r = await readBreaker();
        const now = clock.now();
        const valid = r && typeof r.closed === 'boolean' && num(r.ageMs) && r.ageMs >= 0 && r.source !== 'cloud'
          && r.ageMs <= now - sentAt;                        // the reading must have been taken after the send
        if (valid) { if (r.closed === wantClosed) return { ok: true }; sawWrong = true; }
      } catch (e) { /* a failing reader is just "no reading yet" */ }
      if (clock.now() >= deadline) return { ok: false, kind: sawWrong ? 'mismatch' : 'timeout' };
      await sleep(cfg.readbackPollMs);
    }
  }

  function setFault(code, message) { fault = { code, message, at: clock.now() }; tryLog('fault', { code }); raise('critical', code, message); }

  // One guarded send through the connector. Never retried. -> { outcome, ... }
  async function sendOne(key, code, value, isBreaker) {
    if (!gatesOpen() || cfg.dryRun !== false) return { outcome: 'refused', reason: 'gates-closed' };   // belt and braces
    if (seen.has(key)) return { ...seen.get(key), duplicate: true };
    try { log('send', { key, code, value }); } catch (e) { return { outcome: 'refused', reason: 'ledger-unavailable' }; }
    seen.set(key, { outcome: 'outcome-unknown', key });       // until we know better, a repeat is never sent
    let res;
    try { res = await connector.sendCommand({ idempotencyKey: key, code, value, fence, breakerSwitch: isBreaker }); }
    catch (e) { res = { key, outcome: 'error', error: String((e && e.message) || e).slice(0, 100) }; }
    const out = res.outcome === 'sent' ? { outcome: 'sent', key }
      : res.outcome === 'error' ? { outcome: 'outcome-unknown', key, error: res.error }
      : { outcome: 'refused', key, reason: res.reason || res.outcome };
    if (out.outcome === 'refused' && res.reason !== 'outcome-unknown') seen.delete(key); else seen.set(key, out);
    if (isBreaker && out.outcome !== 'refused') transitions.push(clock.now());
    tryLog('sent', { key, outcome: out.outcome });
    return out;
  }

  // Send a breaker position and read it back. -> { ok, ... }. On failure: fault; a failed CUT triggers one restore attempt.
  async function switchBreaker(key, wantClosed, label) {
    const sent = await sendOne(key, BREAKER_CODE, wantClosed, true);
    if (sent.outcome === 'refused') { raise('warn', 'send_refused', label + ': not sent (' + sent.reason + ')'); return { ok: false, outcome: 'refused', reason: sent.reason }; }
    const sentAt = clock.now();
    if (sent.outcome === 'outcome-unknown') {
      setFault('send_outcome_unknown', label + ': send outcome unknown; not sending again.');
    } else {
      const rb = await readBack(wantClosed, sentAt);
      tryLog('readback', { key, wantClosed, ok: rb.ok, kind: rb.kind });
      if (rb.ok) return { ok: true, outcome: 'confirmed' };
      setFault(rb.kind === 'timeout' ? 'readback_timeout' : 'readback_mismatch', label + ': breaker read-back ' + rb.kind + '; FAULT, no more commands.');
    }
    if (wantClosed === false) await restoreAfterFailure(key);
    return { ok: false, outcome: 'fault', fault };
  }

  // Closing the breaker is the safe direction: after a failed cut, try once to put the grid back.
  async function restoreAfterFailure(key) {
    const rkey = key + ':restore';
    const saved = fault;
    const sent = await sendOne(rkey, BREAKER_CODE, true, true);
    let ok = false;
    if (sent.outcome === 'sent') { const rb = await readBack(true, clock.now()); ok = rb.ok; tryLog('readback', { key: rkey, wantClosed: true, ok: rb.ok, kind: rb.kind }); }
    tryLog('restore_attempt', { key: rkey, outcome: sent.outcome, ok });
    fault = saved;                                              // the fault stays latched either way
    raise(ok ? 'warn' : 'critical', ok ? 'restore_ok' : 'restore_failed', ok ? 'Grid restored after failed cut; fault stays latched until the owner clears it.' : 'Automatic restore FAILED; owner must check the breaker now.');
    return ok;
  }

  async function send(decision, ctx) {
    if (busy) return refuse('busy');
    busy = true;
    try {
      if (fault) return refuse('fault-latched', { fault });
      let why = verify(decision, ctx);
      if (why) return refuse(why);
      const key = keyFor(decision.id, ctx.state.authorityGeneration);
      if (seen.has(key)) return { outcome: 'refused', reason: 'duplicate-or-outcome-unknown', key, duplicate: true };
      const isBreaker = decision.action !== 'set_charge_amps';
      const now = clock.now();
      if (decision.action === 'cut_grid') {   // restore is the safe direction: never held back by rate limit or cool-down
        const recent = recentTransitions(now);
        if (recent.length >= cfg.maxTransitionsPerHour) return refuse('rate-limit');
        if (recent.length && now - recent[recent.length - 1] < cfg.cooldownMs) return refuse('cool-down');
      }
      let cmd;
      if (decision.action === 'set_charge_amps') {
        if (!cfg.chargeAmpsCode) return refuse('charge-code-not-configured');
        if (!num(decision.amps) || decision.amps < 0 || decision.amps > ctx.settings.maxChargeA) return refuse('charge-amps-out-of-range');
        cmd = { code: cfg.chargeAmpsCode, value: decision.amps };
      } else cmd = { code: BREAKER_CODE, value: decision.action === 'restore_grid' };
      const wouldSend = { idempotencyKey: key, ...cmd, fence, breakerSwitch: isBreaker };
      if (cfg.dryRun !== false) return { outcome: 'dry-run', wouldSend, gatesOpen: gatesOpen(), blockedBy: gateBlockers() };
      if (!gatesOpen()) return refuse('gates-closed', { blockedBy: gateBlockers() });
      // Last look, right before sending: fresh state, same decision.
      if (typeof ctx.getFreshState === 'function') {
        let fresh;
        try { fresh = await ctx.getFreshState(); } catch (e) { return refuse('fresh-state-unavailable'); }
        why = verify(decision, fresh);
        if (why) return refuse('recheck-' + why);
      }
      if (!isBreaker) {
        const r = await sendOne(key, cmd.code, cmd.value, false);
        if (r.outcome === 'outcome-unknown') setFault('send_outcome_unknown', 'Charge command outcome unknown; not sending again.');
        return r.outcome === 'refused' ? refuse(r.reason) : r;     // no breaker read-back exists for charge current
      }
      const r = await switchBreaker(key, decision.action === 'restore_grid', decision.action);
      return { ...r, key };
    } finally { busy = false; }
  }

  // An owner request from the phone ("grid ON" / "grid OFF"). The caller has already applied the rules for the direction asked.
  // Here: every gate, a fresh state, our lease/fence, no latched fault, rate limit for a cut. Never retried. -> { outcome, ... }
  async function sendManual(action, requestId, ctx) {
    if (busy) return refuse('busy');
    busy = true;
    try {
      if (!['cut_grid', 'restore_grid'].includes(action) || typeof requestId !== 'string' || !requestId) return refuse('not-an-action');
      if (fault) return refuse('fault-latched', { fault });
      const c = ctx || {};
      if (!c.state || !c.settings || !num(c.now) || Math.abs(clock.now() - c.now) > cfg.maxAgeMs) return refuse('state-stale');
      if (!Number.isInteger(fence) || connector.fence !== fence) return refuse('fencing-lost');
      if (!num(c.state.authorityGeneration)) return refuse('no-generation');
      const now = clock.now();
      if (action === 'cut_grid') {
        const recent = recentTransitions(now);
        if (recent.length >= cfg.maxTransitionsPerHour) return refuse('rate-limit');
        if (recent.length && now - recent[recent.length - 1] < cfg.cooldownMs) return refuse('cool-down');
      }
      if (cfg.dryRun !== false) return { outcome: 'dry-run', gatesOpen: gatesOpen(), blockedBy: gateBlockers() };
      if (!gatesOpen()) return refuse('gates-closed', { blockedBy: gateBlockers() });
      const key = keyFor('manual:' + requestId, c.state.authorityGeneration);
      if (seen.has(key)) return { outcome: 'refused', reason: 'duplicate-or-outcome-unknown', key, duplicate: true };
      const r = await switchBreaker(key, action === 'restore_grid', 'manual ' + action);
      return { ...r, key };
    } finally { busy = false; }
  }

  // The owner-approved physical test: exactly ONE open-then-close cycle. Needs every flag; restores on any failure.
  async function armTest(p, ctx) {
    if (busy) return refuse('busy');
    busy = true;
    try {
      const a = p || {};
      if (a.owner_ok !== true || a.batteryHigh !== true || a.gridPresent !== true || !num(a.loadLowW)) return refuse('armtest-conditions-not-met');
      if (a.loadLowW > cfg.armTestMaxLoadW) return refuse('armtest-load-too-high');
      if (armTestUsed) return refuse('armtest-already-used');
      if (fault) return refuse('fault-latched', { fault });
      const c = ctx || {};
      if (!c.state || !c.settings || !num(c.now) || Math.abs(clock.now() - c.now) > cfg.maxAgeMs) return refuse('state-stale');
      if (!Number.isInteger(fence) || connector.fence !== fence) return refuse('fencing-lost');
      if (!num(c.state.authorityGeneration)) return refuse('no-generation');
      const s = c.state;
      const l = s.lease;
      const fresh = (x) => x && num(x.ageMs) && x.ageMs >= 0 && x.ageMs <= cfg.maxAgeMs;
      if (s.manualOverride) return refuse('manual-override');
      if (!(l && l.held === true && l.generation === s.authorityGeneration && num(l.validUntilMs) && l.validUntilMs > c.now)) return refuse('no-lease');
      if (!fresh(s.inverter) || !fresh(s.breaker) || s.breaker.source === 'cloud') return refuse('state-stale');
      if (s.breaker.closed !== true || s.inverter.gridInputPresent !== true) return refuse('armtest-grid-not-present');
      if (!num(s.inverter.loadW) || s.inverter.loadW > cfg.armTestMaxLoadW) return refuse('armtest-load-too-high');
      const now = clock.now();
      const recent = recentTransitions(now);
      if (recent.length + 2 > cfg.maxTransitionsPerHour) return refuse('rate-limit');
      if (recent.length && now - recent[recent.length - 1] < cfg.cooldownMs) return refuse('cool-down');
      const base = keyFor('armtest:' + (a.testId || now), s.authorityGeneration);
      const plan = [{ idempotencyKey: base + ':off', code: BREAKER_CODE, value: false, fence, breakerSwitch: true }, { idempotencyKey: base + ':on', code: BREAKER_CODE, value: true, fence, breakerSwitch: true }];
      if (cfg.dryRun !== false) return { outcome: 'dry-run', wouldSend: plan, gatesOpen: gatesOpen(), blockedBy: gateBlockers() };
      if (!gatesOpen()) return refuse('gates-closed', { blockedBy: gateBlockers() });
      armTestUsed = true;                                       // one shot, used even if it fails
      try { log('armtest_start', { base, loadLowW: a.loadLowW }); } catch (e) { return refuse('ledger-unavailable'); }
      const off = await switchBreaker(base + ':off', false, 'armTest OFF');   // a failed OFF already tries the restore
      if (!off.ok) { tryLog('armtest_end', { result: 'off-failed' }); return { ...off, outcome: 'armtest-failed', step: 'off' }; }
      const on = await sendOne(base + ':on', BREAKER_CODE, true, true);
      let ok = false;
      if (on.outcome === 'sent') { const rb = await readBack(true, clock.now()); ok = rb.ok; tryLog('readback', { key: base + ':on', wantClosed: true, ok: rb.ok, kind: rb.kind }); }
      if (!ok) {
        setFault('armtest_on_failed', 'armTest: ON step failed or did not read back; restoring.');
        await restoreAfterFailure(base + ':on');
        tryLog('armtest_end', { result: 'on-failed' });
        return { outcome: 'armtest-failed', step: 'on', fault };
      }
      tryLog('armtest_end', { result: 'ok' });
      return { outcome: 'armtest-ok', key: base };
    } finally { busy = false; }
  }

  function clearFault(p) { if (!p || p.owner_ok !== true) return false; fault = null; tryLog('fault_cleared', {}); return true; }

  return { send, sendManual, armTest, clearFault, get fault() { return fault; }, alerts, config: () => ({ ...cfg }) };
}

module.exports = { createCommandSender, BREAKER_CODE };
