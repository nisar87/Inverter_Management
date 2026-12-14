'use strict';
// Answers the owner's "Request grid ON / OFF" from the phone, on the server. The request is a record in the shared log; this
// handler claims it as the host controller, checks it, switches through the command sender, reads the result back from the
// inverter, and closes the record. It never retries a command. When the sender is not live, the request is refused plainly.
//   ON  (close the breaker, grid connected): the safe direction. Needs fresh data and an open sender.
//   OFF (open the breaker, house on solar and battery): needs the same checks as automatic cutting that matter right now:
//        grid present, battery above its reserve, runway long enough, pump known to be off.
const { runwayMin } = require('./control-logic');
const num = (v) => typeof v === 'number' && Number.isFinite(v);

function createGridRequestHandler({ shared, authority, hostId, sender, snapshot, extra, readBreaker, now = Date.now, log = () => {}, onSwitched = () => {}, faulted = () => false, markCut = () => {}, afterManual = () => {} }) {
  let busy = false;
  const done = new Set();
  const w = (type, id, payload, tag) => shared.write({ deviceId: hostId, generation: authority.generation, opId: ('srv-' + id + '-' + tag).slice(0, 64), type, payload });

  function offChecks(snap, ex) {
    const s = snap.state, set = snap.settings;
    if (s.breaker.closed !== true) return 'grid is already off';
    const need = Math.max(set.reservePct, 0), low = s.batteryLowPct;
    if (!num(low)) return 'battery level unknown';
    if (low < need) return 'battery below the reserve';
    const rw = runwayMin(low, set.runwayFloorPct, s.bankWh, s.inverter.loadW);
    if (rw === null) return 'battery runway unknown';
    if (rw < set.minRunwayMin) return 'battery runway too short';
    if (!(ex && ex.pumpEvidence === 'CLEAR')) return 'pump may be running';
    return null;
  }

  async function handle(r) {
    const id = r.requestId, on = r.value === 'ON';
    const reject = (why) => { log('grid request ' + id + ' rejected: ' + why); return w('request.confirm', id, { requestId: id, outcome: 'REJECTED', reason: String(why).slice(0, 80) }, 'rej'); };
    if (!sender) return reject('not_commissioned');
    const c = sender.config();
    if (!(c.enabled && c.breakerSwitchingApproved && c.commandsEnabled) || c.dryRun !== false) return reject('not_commissioned');
    if (sender.fault || faulted()) return reject('interlock:breaker fault latched, owner must check');
    const snap = snapshot();
    if (!snap.state || !snap.state.inverter || !(snap.state.breaker && typeof snap.state.breaker.closed === 'boolean')) return reject('interlock:no fresh reading');
    if (!(snap.state.inverter.ageMs >= 0 && snap.state.inverter.ageMs <= 60_000)) return reject('interlock:reading is old');
    const ex = extra ? extra() : {};
    ex.pumpEvidence = ex.pumpEvidence || snap.state.pumpEvidence;
    if (!on && snap.state.breaker.closed === true) { const why = offChecks(snap, ex); if (why) return reject('interlock:' + why); }
    const a = w('request.authorize', id, { requestId: id }, 'a'); if (!a.ok) return log('grid request ' + id + ' authorize: ' + a.reason);
    const e = w('request.execute', id, { requestId: id }, 'e'); if (!e.ok) return log('grid request ' + id + ' execute: ' + e.reason);
    const grantId = shared.requests.get(id).grantId;
    let outcome = 'UNCONFIRMED', observed = 'UNKNOWN', reason = 'no read-back';
    try {
      if (snap.state.breaker.closed === on) { observed = on ? 'ON' : 'OFF'; outcome = 'CONFIRMED'; reason = 'already in that state'; }   // nothing to send
      else {
        if (!on) markCut(true);   // remembered on disk BEFORE the OFF is sent
        const res = await sender.sendManual(on ? 'restore_grid' : 'cut_grid', id, { state: snap.state, settings: snap.settings, now: snap.now });
        afterManual();
        if (!on && (res.outcome === 'refused' || res.outcome === 'dry-run')) markCut(false);   // nothing was sent
        if (res.outcome === 'confirmed') { try { onSwitched(on); } catch (_) { /* bookkeeping only */ } outcome = 'CONFIRMED'; observed = on ? 'ON' : 'OFF'; reason = 'confirmed by inverter'; }
        else reason = String(res.reason || res.outcome).slice(0, 60);
      }
    } catch (err) { reason = 'error'; }
    if (outcome !== 'CONFIRMED') { try { const rb = await readBreaker(); observed = rb.closed ? 'ON' : 'OFF'; } catch (_) { /* stays UNKNOWN */ } }
    w('request.readback', id, { requestId: id, observed, grantId }, 'r');
    const cf = w('request.confirm', id, { requestId: id, outcome: observed === r.value && outcome === 'CONFIRMED' ? 'CONFIRMED' : 'UNCONFIRMED', reason }, 'c');
    log('grid request ' + id + ' ' + r.value + ' -> ' + outcome + ' (' + reason + ')');
    try { w('grid.switch', id, { atMs: now(), source: 'MANUAL', action: r.value, solarW: num(snap.state.inverter.solarW) ? snap.state.inverter.solarW : null, reason: 'owner request: ' + reason.slice(0, 80), result: outcome === 'CONFIRMED' ? 'CONFIRMED' : 'UNCONFIRMED', requestId: id, grantId}, 'g'); } catch (_) { /* record only */ }
    return cf;
  }

  async function tick() {
    if (busy) return;
    busy = true;
    try {
      if (!(authority.generation >= 1)) return;
      for (const r of [...shared.requests.values()]) {
        if (r.kind !== 'grid' || r.state !== 'OPEN' || done.has(r.requestId)) continue;
        done.add(r.requestId);                  // one attempt per request, whatever happens
        await handle(r);
      }
    } catch (err) { log('grid requests: ' + String((err && err.message) || err).slice(0, 80)); }
    finally { busy = false; }
  }
  return { tick };
}
module.exports = { createGridRequestHandler };
