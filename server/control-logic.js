'use strict';
// Pure decision function for grid cut / restore and charge current. It NEVER sends anything: it only says what it would do.
//
//   decide(state, settings, now) -> { action, amps?, reason, alerts, wouldHaveDone? }
//   action is one of: 'hold' | 'cut_grid' | 'restore_grid' | 'set_charge_amps' (with amps = n)
//
// The breaker is on the GRID line: closed = grid connected, open ("cut") = house runs on solar and battery.
// Order of importance: backup reserve first, then battery life, then billing.
// By default nothing is enabled, so the function only ever returns 'hold'. With enabled=false (or breaker switching not
// approved) it still works out what it WOULD have done and reports that in wouldHaveDone, for dry-run logging.
// Manual controls always win. When unsure the answer is 'hold' plus an alert.
// This module reads no AI or advice input at all: the only inputs are the telemetry in `state` and the numbers in `settings`.
//
// state (all plain numbers / booleans; ages in milliseconds):
//   enabled, breakerSwitchingApproved   both must be true to act (default false)
//   manualOverride                      true or { mode } when the owner has taken manual control
//   lease { held, generation, validUntilMs } and authorityGeneration   this node must hold the current controller lease
//   inverter { ageMs, solarW, loadW, gridInputPresent }
//   breaker  { ageMs, closed, powerW, source }          source 'cloud' is never accepted for switching
//   batteryLowPct, reserveRequiredPct, bankWh           reserve estimate (lower bound), dynamic requirement, battery energy
//   externalLoadW, pumpEvidence ('CLEAR' needed to cut), openCause, faultOrTrip, meterReconnectAllowed
//   solarSustainedMin, deficitSustainedMin, lastSwitchAtMs, lastChargeChangeAtMs, transitionsLastHour, chargeA

// Same numbers as the phone's CommandInterlocks / EnergyDecisionEngine (maxDataAgeSec = 180, contradiction at 50 W).
const DEFAULT_MAX_AGE_MS = 180_000;
const CONTRADICTION_W = 50;
// On this hybrid inverter the sun feeds the house first, so solar power follows the load and sits at or just under it.
// 'Solar covers the load' therefore means solar >= 85% of the load (not >= 100%), plus the 500 W floor.
const COVER = 0.85;
const RECLOSABLE = new Set(['CONTROLLER_CONFIRMED', 'POWER_RESTORE']);
// Settings that must exist (they come from config-sync defaults). A missing one means: hold and alert.
const NEEDED = ['reservePct', 'runwayFloorPct', 'minRunwayMin', 'solarOnW', 'solarOffW', 'heavyExternalW', 'dwellMin', 'maxChargeA', 'baseChargeA'];

const num = (v) => typeof v === 'number' && Number.isFinite(v);
const alert = (level, code, message) => ({ level, code, message });

/** Minutes the battery alone can carry the load from the lower-bound level down to the floor (same formula as the phone). */
function runwayMin(lowPct, floorPct, bankWh, loadW) {
  if (![lowPct, floorPct, bankWh, loadW].every(num) || bankWh <= 0 || loadW < 0 || lowPct < 0 || lowPct > 100) return null;
  const usableWh = Math.max(0, lowPct - floorPct) / 100 * bankWh;
  if (loadW < 1) return usableWh > 0 ? Infinity : 0;
  return usableWh / loadW * 60;
}

/** The plain rules, with no safety gates: what would we do if every gate were open? Returns { action, amps?, reason, alerts }. */
function candidate(s, c) {
  const inv = s.inverter, br = s.breaker, alerts = [];
  const hold = (reason, extra = []) => ({ action: 'hold', reason, alerts: alerts.concat(extra) });
  if (s.faultOrTrip === true) return hold('breaker fault or trip: never switch', [alert('critical', 'breaker_fault', 'Breaker reports a fault or trip; owner must look at it.')]);
  const need = Math.min(100, Math.max(c.reservePct, num(s.reserveRequiredPct) ? s.reserveRequiredPct : 0));
  const low = num(s.batteryLowPct) && s.batteryLowPct >= 0 && s.batteryLowPct <= 100 ? s.batteryLowPct : null;

  if (br.closed) {
    // Grid is connected. Cutting needs a stable surplus, a safe reserve, enough runway and no grid-only load.
    const surplus = inv.solarW >= c.solarOffW && inv.solarW >= inv.loadW * COVER;
    if (!surplus) return chargeRule(s, c, low, need, 'solar not enough to cut the grid');
    if (!(num(s.solarSustainedMin) && s.solarSustainedMin >= c.dwellMin)) return hold('waiting for stable sun');
    if (!num(s.externalLoadW) || s.externalLoadW < 0) return hold('external (grid-only) load unknown', [alert('warn', 'external_load_unknown', 'Pump or other grid-only load is unknown; not cutting.')]);
    if (s.externalLoadW >= c.heavyExternalW) return hold('heavy grid-only load running');
    if (s.pumpEvidence !== 'CLEAR') return hold('no clear evidence the pump is off', [alert('warn', 'pump_evidence', 'Pump state not confirmed clear; not cutting.')]);
    if (low === null) return hold('reserve unknown', [alert('warn', 'reserve_unknown', 'Battery reserve unknown; not cutting.')]);
    if (low < need) return chargeRule(s, c, low, need, 'reserve below requirement');
    const rw = runwayMin(low, c.runwayFloorPct, s.bankWh, inv.loadW);
    if (rw === null) return hold('runway unknown', [alert('warn', 'runway_unknown', 'Battery size or load unknown, so runway cannot be worked out; not cutting.')]);
    if (rw < c.minRunwayMin) return hold('runway too short');
    if (c.maxTransitionsPerHour !== undefined && !(num(s.transitionsLastHour) && s.transitionsLastHour < c.maxTransitionsPerHour))
      return hold('too many switches in the last hour');
    return { action: 'cut_grid', reason: 'solar sufficient, reserve and runway safe', alerts };
  }

  // Grid is cut. Restore when the reserve is needed or the battery is really being drawn down.
  if (!RECLOSABLE.has(s.openCause)) return hold('breaker was opened by something other than this controller: not closing it', [alert('warn', 'open_cause', 'Breaker is open for a reason this controller did not confirm; owner must check.')]);
  const reserveNeeded = low !== null && low < need;
  const lowSolar = inv.solarW <= c.solarOnW;
  const deficit = lowSolar && inv.loadW > inv.solarW && num(s.deficitSustainedMin) && s.deficitSustainedMin >= c.dwellMin;
  if (low === null && !deficit) return hold('reserve unknown', [alert('warn', 'reserve_unknown', 'Battery reserve unknown while on battery.')]);
  if (!reserveNeeded && !deficit) return hold('no need to restore the grid');
  if (s.meterReconnectAllowed !== true) return hold('meter budget does not allow reconnecting', [alert('critical', 'meter_locked', 'Grid should be restored but the meter budget does not allow it (or is unknown).')]);
  if (c.maxTransitionsPerHour !== undefined && !(num(s.transitionsLastHour) && s.transitionsLastHour < c.maxTransitionsPerHour))
    return hold('too many switches in the last hour');
  return { action: 'restore_grid', reason: reserveNeeded ? 'reserve below requirement' : 'battery being drawn down', alerts };
}

/** Charge current while the grid is on: full allowed current when the reserve is short, otherwise the gentle base current. */
function chargeRule(s, c, low, need, why) {
  if (!num(s.chargeA)) return { action: 'hold', reason: why + '; charge current unknown', alerts: [] };
  const want = Math.min(c.maxChargeA, low !== null && low < need ? c.maxChargeA : c.baseChargeA);
  if (want === s.chargeA) return { action: 'hold', reason: why + '; charge current already right', alerts: [] };
  return { action: 'set_charge_amps', amps: want, reason: low !== null && low < need ? 'reserve short: charge at the allowed maximum' : 'reserve fine: charge at base current', alerts: [] };
}

function decide(state, settings, now) {
  const s = state && typeof state === 'object' ? state : {};
  const set = settings && typeof settings === 'object' ? settings : {};
  const alerts = [];
  const blockers = []; // each { reason, alert? }; the first one is the headline reason
  const block = (reason, code, message, level = 'warn') => { blockers.push(reason); alerts.push(alert(level, code, message)); };

  // 1. Switches default to off.
  if (s.enabled !== true) blockers.push('control is disabled (enabled is not true): dry run only');
  // 2. Manual always wins.
  if (s.manualOverride) block('manual override is active: manual controls win', 'manual_override', 'Manual override active; automatic control stands down.', 'info');
  // 3. Settings must be complete; we never invent electrical limits.
  const missing = NEEDED.filter((k) => !num(set[k]));
  if (missing.length) block('missing settings: ' + missing.join(', '), 'settings_missing', 'Required settings missing (' + missing.join(', ') + '); holding.', 'critical');
  // 4. This node must hold the controller lease for the current generation.
  const l = s.lease;
  if (!(l && l.held === true && num(l.generation) && l.generation === s.authorityGeneration && num(l.validUntilMs) && num(now) && l.validUntilMs > now))
    block('this node does not hold a valid controller lease', 'no_lease', 'Not the controller (no valid lease or fencing token); not acting.');
  // 5. Telemetry must be present, fresh and local.
  const maxAge = num(set.maxTelemetryAgeMs) && set.maxTelemetryAgeMs > 0 ? set.maxTelemetryAgeMs : DEFAULT_MAX_AGE_MS;
  const inv = s.inverter, br = s.breaker;
  const fresh = (x) => x && num(x.ageMs) && x.ageMs >= 0 && x.ageMs <= maxAge;
  const invOk = fresh(inv) && num(inv.solarW) && inv.solarW >= 0 && num(inv.loadW) && inv.loadW >= 0;
  const brOk = fresh(br) && typeof br.closed === 'boolean';
  if (!invOk) block('inverter telemetry missing or stale', 'inverter_stale', 'Inverter data missing, invalid or older than the allowed age; holding.', 'critical');
  if (!brOk) block('breaker telemetry missing or stale', 'breaker_stale', 'Breaker data missing, invalid or older than the allowed age; holding.', 'critical');
  if (brOk && br.source === 'cloud') block('breaker reading is from the cloud: never used for switching', 'cloud_data', 'Only a fresh local reading may drive switching.');
  // 6. Inverter and breaker must agree.
  if (invOk && brOk) {
    const carrying = num(br.powerW) && br.powerW > CONTRADICTION_W;
    if (!br.closed && (carrying || inv.gridInputPresent === true)) block('sensors disagree: breaker open but grid is flowing', 'sensor_disagree', 'Breaker says open but power/grid input is present; holding.', 'critical');
    if (br.closed && inv.gridInputPresent === false) block('sensors disagree: breaker closed but inverter sees no grid', 'sensor_disagree', 'Breaker says closed but the inverter sees no grid input (outage or wiring); holding.', 'critical');
  }

  // Work out what we would do (only when the inputs are usable), then apply dwell and the approval switches to it.
  let cand = null;
  const usable = !missing.length && invOk && brOk;
  if (usable) {
    const c = { reservePct: set.reservePct, runwayFloorPct: set.runwayFloorPct, minRunwayMin: set.minRunwayMin, solarOnW: set.solarOnW, solarOffW: set.solarOffW,
      heavyExternalW: set.heavyExternalW, dwellMin: set.dwellMin, maxChargeA: set.maxChargeA, baseChargeA: set.baseChargeA };
    if (num(set.maxTransitionsPerHour)) c.maxTransitionsPerHour = set.maxTransitionsPerHour;
    cand = candidate(s, c);
    alerts.push(...cand.alerts);
    if (cand.action === 'set_charge_amps') cand.amps = Math.max(0, Math.min(cand.amps, c.maxChargeA)); // hard cap, always
    const isSwitch = cand.action === 'cut_grid' || cand.action === 'restore_grid';
    const dwellMs = set.dwellMin * 60_000;
    const last = isSwitch ? s.lastSwitchAtMs : cand.action === 'set_charge_amps' ? s.lastChargeChangeAtMs : undefined;
    if (cand.action !== 'hold') {
      if (!num(last) || !num(now)) block('time of last change unknown: dwell cannot be checked', 'dwell_unknown', 'Last switch time unknown; holding.');
      else if (now - last < dwellMs) {
        block('dwell time not elapsed since last change', 'dwell', 'Waiting for the dwell time after the last change.', 'info');
        // Reserve protection: say loudly if we are waiting while the battery is already at or under the floor.
        if (cand.action === 'restore_grid' && num(s.batteryLowPct) && s.batteryLowPct <= set.runwayFloorPct)
          alerts.push(alert('critical', 'low_battery_waiting', 'Battery at or below the floor and the grid restore is waiting for dwell.'));
      }
    }
    if (isSwitch && s.breakerSwitchingApproved !== true) block('breaker switching is not approved (breakerSwitchingApproved is not true)', 'not_approved', 'Breaker switching not approved; dry run only.', 'info');
  }

  if (blockers.length) {
    const out = { action: 'hold', reason: blockers[0], alerts };
    if (cand && cand.action !== 'hold') { out.wouldHaveDone = { action: cand.action, reason: cand.reason }; if (cand.amps !== undefined) out.wouldHaveDone.amps = cand.amps; }
    return out;
  }
  const out = { action: cand.action, reason: cand.reason, alerts };
  if (cand.amps !== undefined) out.amps = cand.amps;
  return out;
}

module.exports = { COVER, decide, runwayMin, NEEDED, DEFAULT_MAX_AGE_MS };
