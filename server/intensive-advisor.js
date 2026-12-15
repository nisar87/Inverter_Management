'use strict';
// IL-01/03/04/05/06/08: offline-testable consultation boundary. Production routing is deliberately not enabled here.
// Reuses the consult-2 sanitizer, schema, validator and response shape. No actuation or raw database uploads.
// The caller must derive authority from authenticated server generation and equipment identity, not client flags.
const { createHash } = require('crypto');
const { validEvent } = require('./intensive-events');
const { OUTCOME_TYPES } = require('./intensive-outcomes');
const { TYPE:RECOVERY_TYPE } = require('./intensive-recovery');
const { sanitizeConsultation, parseConsultation2, CONSULT2_SYSTEM, CONSULT2_SCHEMA, CONSULT2_VERSION, ESSENTIAL_TRIGGERS } = require('./ai-advisor');
// Facts the owner told us (knowledge/system-profile.json). Without them the AI answered every time that battery type, capacity,
// outages, tariff and limits were "missing", although the owner had given them. They are given as stated facts, never as measurements.
function ownerFacts() {
  try {
    const f = JSON.parse(require('fs').readFileSync(require('path').join(__dirname, 'knowledge', 'system-profile.json'), 'utf8'));
    const b = f.battery || {}, i = f.inverter || {}, pv = f.pv || {}, l = f.ownerLimits || {}, st = f.settingsSeen_2026_12_08 || {}, m = f.meters || {};
    return ' OWNER-STATED FACTS (told by the owner or read from his inverter page; they are not measurements, but you may rely on them and must NOT list them as missing information): ' +
      `battery bank ${b.count} x ${b.model} (${b.unitVolt} V, ${b.ahEach} Ah each) in ${b.wiring} = ${b.bankVolt} V, ${b.type}, ${b.ageNote}; ` +
      `inverter ${i.model}, ${i.ratedW} W, max PV input ${i.maxPvInputV} V; ${pv.panels} PV panels of about ${pv.wattEach} W (${pv.ageYears} years old), peak seen about ${pv.peakSeenW} W; ` +
      `charge current limits ${l.chargeCurrentMaxA} A maximum, ${l.chargeCurrentBaseA} A normal; inverter settings seen on 8 Dec 2026: bulk ${st.bulkV} V, float ${st.floatV} V, cut-off ${st.cutOffV} V, ` +
      `back to grid ${st.backToGridV} V, back to battery ${st.backToDischargeV} V, output priority ${st.outputSourcePriority}, charger priority ${st.chargerSourcePriority}; ` +
      `two utility meters with a ${m.limitUnitsPerMeter}-unit limit each (about ${m.billedCeilingDesired} billed ceiling wanted), tariff setting about 30 PKR per unit; ` +
      'a water pump of about 2500 W runs from the grid only, outside the inverter; the house is in northern Punjab, Pakistan (UTC+5) and grid outages are frequent; ' +
      'owner priorities in order: backup reserve, battery life, then the electricity bill. A fixed-rule controller switches the grid breaker; you only advise and never command equipment.';
  } catch (_) { return ''; }
}
const OWNER_FACTS = ownerFacts();
const PHASE_FOCUS = Object.freeze({
  household_discovery: 'Prioritize observed household demand, generation, grid availability, missing readings and uncertain patterns.',
  battery_and_charging: 'Prioritize measured battery response, reserve uncertainty, recovery and expected solar availability. Never infer unknown temperature, capacity or battery health.',
  energy_and_finance: 'Prioritize evidence of energy use, meter headroom and safe strategy comparisons. Never invent savings or tariff data.',
  advanced_decisions: 'Prioritize conflicting evidence, missed opportunities, prediction errors and competing interpretations. Do not treat future outcomes as known.',
  knowledge_consolidation: 'Prioritize contradictions, duplicate proposals, weak hypotheses, further measurements and support for existing bounded principles.'
});
function canonical(v) {
  if (Array.isArray(v)) return v.map(canonical);
  if (v && typeof v === 'object') return Object.fromEntries(Object.keys(v).sort().map(k => [k, canonical(v[k])]));
  return v;
}
function fingerprint(clean, equipmentEpoch, phase = null) {
  // These two arrays are sets of alternatives and current principles, not historical time series.
  const sort = xs => xs.map(canonical).sort((a,b) => {
    const x=JSON.stringify(a), y=JSON.stringify(b); return x < y ? -1 : x > y ? 1 : 0;
  });
  const evidence = { ...clean.evidence, alternatives: sort(clean.evidence.alternatives),
    currentPrinciples: sort(clean.evidence.currentPrinciples) };
  return 'il:' + createHash('sha256').update(JSON.stringify(canonical({ trigger:clean.trigger, evidence, equipmentEpoch, phase }))).digest('hex').slice(0, 56);
}
function isCurrent(check) { try { return typeof check === 'function' && check() === true; } catch (_) { return false; } }
const deny = status => ({ status });
class IntensiveAdvisor {
  constructor({ campaign, provider, pricing, maxOutputTokens = 4096, rejectDump = null }) {
    if (!campaign || !provider || !pricing || !Number.isInteger(maxOutputTokens) || maxOutputTokens < 900 || maxOutputTokens > 4096)
      throw new Error('Invalid intensive advisor configuration');
    Object.assign(this, { campaign, provider, pricing, maxOutputTokens, rejectDump });
  }

  /** equipmentEpoch is a trusted opaque server-side identity used only in the local deduplication hash.
   * No installation or equipment identifiers are sent to Claude. The controller generation is NOT in the hash:
   * transfer alone must not create a new paid question. */
  async consult(req, { current, equipmentEpoch, signal, eventQualified: reqEventQualified = false, reviewDay = null, event=null } = {}) {
    if (!isCurrent(current) || signal?.aborted) return deny('not_controller');
    if (typeof equipmentEpoch !== 'string' || !equipmentEpoch || equipmentEpoch.length > 160) return deny('unknown_equipment');
    const clean = sanitizeConsultation(req, true);
    if (!clean || clean.schema !== CONSULT2_VERSION) return deny('invalid_request');
    let status;
    try { status = this.campaign.status(); } catch (_) { return deny('ledger_error'); }
    if (status.state !== 'active') return deny(status.state);
    const daily=clean.trigger==='CAMPAIGN_DAILY_REVIEW';
    if(daily && (!Number.isInteger(reviewDay)||reviewDay<1||reviewDay!==status.daysCompleted||clean.evidence.reviewDay!==reviewDay))return deny('invalid_review_day');
    const observedEvent=clean.trigger==='CAMPAIGN_EVENT';
    if(observedEvent&&(!validEvent(event)||event.type!==clean.evidence.eventType||event.before!==clean.evidence.eventBefore||event.after!==clean.evidence.eventAfter||
      (OUTCOME_TYPES.includes(event.type)&&(event.expectedMinutes!==clean.evidence.eventExpectedMinutes||event.coveredMinutes!==clean.evidence.eventCoveredMinutes||event.upperKwh!==clean.evidence.eventUpperKwh))||
      (event.type===RECOVERY_TYPE&&(event.beforeNetMinutes!==clean.evidence.eventBeforeNetMinutes||event.afterNetMinutes!==clean.evidence.eventAfterNetMinutes))))return deny('event_not_qualified');
    const key=observedEvent?event.key:daily?'il:'+createHash('sha256').update(JSON.stringify([status.campaignId,'daily',reviewDay])).digest('hex').slice(0,56):fingerprint(clean,equipmentEpoch,status.phase);
    const focus = PHASE_FOCUS[status.phase];
    if (!focus) return deny('invalid_campaign_phase');
    const system = CONSULT2_SYSTEM + OWNER_FACTS + ' Campaign priority: ' + focus +
      ' Significant anomalies take precedence regardless of phase. Distinguish measured observations from hypotheses and unresolved uncertainty. ' +
      'Use only the supplied evidence and existing bounded principle kinds. Do not generate duplicate proposals or invent missing facts. '+
      'observed* fields summarize up to 30 accepted minutes; context* fields summarize up to six hours of current-generation, current-equipment samples. WindowMinutes is the number of possible minute buckets, and per-field counts are coverage. SampleKwh/SampleAh are integrals of recorded minute samples only, not extrapolated totals. Grid present means reported AC voltage at least 80 V, absent means exactly zero, and other or missing readings are uncertain; this is not evidence of a safe switching condition. GridPresentCharge and GridAbsentDischarge describe coincident readings, not proof of energy source or battery capacity. planning* fields are controller forecast/plan estimates, not measured outcomes. Compare forecasts and simulated alternatives only as estimates unless actual comparable evidence is supplied. finance* fields are the existing controller-published, server-fenced conditional billing-period projection. EstimatedUsedKwh and scenario Kwh are model inputs/estimates, not independently verified utility use; EnergyPkr and BasePkr are partial modelled charges in Pakistani rupees, not total payable, verified tariff savings or authority to switch meters. A missing base charge means unavailable, not zero. DaysUntilReading counts local dates. Never invent taxes, tariffs, actual bills or budget savings. '+
      'Use the phase to choose relevant questions. Keep existing validated principles unless new evidence justifies a different hypothesis; do not treat lack of data as a failure.'+
      (observedEvent&&event.type===RECOVERY_TYPE?' The inverter reported exactly zero AC input voltage for 30 consecutive minute samples, then reported AC voltage present for the following 30. Both windows had complete reported charge and discharge current; eventBefore and eventAfter are their mean net discharge current (reported discharge amperes minus charge amperes), and eventBeforeNetMinutes and eventAfterNetMinutes count the minutes at least 1 A net discharge out of 30. This is a measured continuation of net discharge after reported grid return, not proof of failed charging, unsafe conditions, battery state of charge, a switching requirement, or a diagnosis. The 1 A threshold is only an advisory screening criterion. Consider load, solar, planned operating mode and other missing evidence before proposing any bounded planning hypothesis.':observedEvent&&OUTCOME_TYPES.includes(event.type)?' A prospective planning estimate recorded before the measurement period is being compared with adjacent measured minute samples. eventBefore is the issued high night-demand or low calibrated solar-harvest estimate in kWh; eventAfter is the sampled integral in kWh; eventUpperKwh adds a conservative sensitivity bound for missing intervals using the maximum admitted sample. Counts describe covered versus expected minute intervals. A demand overrun or solar shortfall is not evidence of executed strategy effectiveness, physical fault, or guaranteed total energy. Consider only advisory hypotheses and missing measurements.':observedEvent?' A consecutive measured change was observed: grid voltage in V, load and PV in W, or battery voltage in V depending on eventType. The before and after values are two-minute means. This is a learning opportunity, not a confirmed fault, forecast error, battery charge estimate or permission to change electrical settings. Discuss causes only as hypotheses and request missing evidence.':'')+
      (clean.evidence.consolidation?' consolidation is a retrospective summary of the existing journal snapshots, grouped by campaign phases 1-5 (household discovery, battery/charging, energy/finance, advanced decisions, consolidation). CompletedDays counts elapsed whole campaign days; archivedDays counts recorded snapshots; qualifiedDays counts those meeting the paired measurement coverage gate. ExpectedMinutes refers only to archived snapshots. Missing snapshots and absent measurements are not zero energy. Sample quantities sum recorded minute buckets, not total use, generation, battery capacity, or utility savings. These historical windows may span controller and equipment changes, so never assume their battery or operating conditions match the current equipment. Plan comparison counts describe reported measured comparisons, not causal strategy benefits. Knowledge counters are snapshot-time counts, not distinct revisions across phases or proof of validation. Compare the accumulated evidence with the current validated principles and explicitly identify what remains uncertain. Do not turn a historical discrepancy into an electrical instruction.':'')+
      (daily?' Review this completed campaign day: compare measured coverage, sampled load and generation, battery behavior, plan comparisons, knowledge revisions and unresolved measurements. Sample energy is NOT a complete-day or whole-house total. Discuss missed opportunities only if supported; distinguish simulation, hypothesis and measured outcomes. Suggest the next evidence to collect.':'');
    const user = JSON.stringify(clean);
    // Essential describes priority, not proof of a newly observed event. A caller may supply a trusted
    // event qualification in a later production integration; absent that, use the regular opportunity cadence.
    const kind = observedEvent?'event':daily?'daily':ESSENTIAL_TRIGGERS.has(clean.trigger) && reqEventQualified === true ? 'event' : 'routine';
    let reserve, r;
    try {
      reserve = this.pricing.reserve(this.maxOutputTokens);
      // Synchronous authority check and durable reservation before any network operation.
      if (!isCurrent(current) || signal?.aborted) return deny('not_controller');
      r = this.campaign.reserve(key, reserve, { kind });
      if (!r.ok && r.reason === 'over_cap' && this.campaign.completeIfUnfundable(reserve))
        return deny('insufficient_safe_reserve');
    } catch (_) { return deny('ledger_error'); }
    if (!r.ok) {
      if (r.reason === 'cached' && r.report && !r.report.validationHold && isCurrent(current) && !signal?.aborted)
        return { status:'cached', consultation:r.report, key };
      // Only the admission path can assert that this invocation never reserved
      // or dispatched a provider call. Never mark unknown outcomes, existing
      // in-flight keys, provider errors or ledger failures as retryable.
      if(['rate_limited','routine_cooldown','event_cooldown','stale_observation'].includes(r.reason))
        return {status:r.reason,retrySafe:true};
      return deny(r.reason === 'cached' ? 'authority_changed' : r.reason);
    }
    if (!isCurrent(current) || signal?.aborted) {
      try { this.campaign.fail(r.id, false); } catch (_) { return deny('ledger_error'); }
      return deny('not_controller');
    }
    let reply;
    try { reply = await this.provider.complete({ system, user, maxOutputTokens:this.maxOutputTokens, schema:CONSULT2_SCHEMA, signal }); }
    catch (e) {
      try {
        // Only a proven pre-dispatch failure releases the reservation. A credit or account rejection
        // must not silently start another provider or retry against purchased credits.
        this.campaign.fail(r.id, e?.notSent !== true);
        if (e?.spendLimit || [401, 402, 403].includes(e?.statusCode)) this.campaign.stop('provider_credit_unavailable');
      } catch (_) { return deny('ledger_error'); }
      return deny('provider_error');
    }
    const actual = this.pricing.actual(reply, this.maxOutputTokens);
    const parsed = parseConsultation2(reply?.text);
    const stale = !isCurrent(current) || !!signal?.aborted;
    const hold = stale ? 'authority_or_equipment_changed' : !actual || actual.anomalous || actual.microUsd > reserve ? 'usage_unreconciled' : null;
    if (!parsed && this.rejectDump) {
      // Keep the LAST answer that was refused, so the owner's engineer can see why (advice text only: no keys, no personal data).
      try { require('node:fs').writeFileSync(this.rejectDump, JSON.stringify({ at: new Date(this.campaign.now()).toISOString(), stopReason: reply?.stopReason ?? null,
        blockTypes: reply?.blockTypes ?? null, usage: reply?.usage ?? null, text: String(reply?.text ?? '').slice(0, 60_000) }), { mode: 0o600 }); } catch (_) { /* diagnostics only */ }
    }
    const consultation = parsed ? { kind:'consultation', trigger:clean.trigger, response:parsed, provider:'anthropic',
      model:reply.model === this.pricing.model ? reply.model : null, generatedAt:new Date(this.campaign.now()).toISOString(),
      evidence:clean.evidence, campaignId:status.campaignId, phase:status.phase, ...(daily?{reviewDay}:{}), ...(observedEvent?{eventType:event.type,eventAt:event.atMs}:{}),
      costMicroUsd:actual?.microUsd ?? reserve, costEstimated:!actual || actual.estimated,
      ...(hold ? { validationHold:hold } : {}) } : undefined;
    try {
      // Persist cost and validated-format response atomically; these are hypotheses, not validated knowledge.
      this.campaign.settle(r.id, actual?.microUsd ?? reserve, consultation, actual?.usage ?? null, actual?.anomalous === true);
    } catch (_) { return deny('ledger_error'); }
    if (hold) return { status:stale ? 'authority_changed' : 'usage_unreconciled', key };
    return consultation ? { status:'ok', consultation, key, costMicroUsd:actual.microUsd } :
      { status:'rejected_output', key, costMicroUsd:actual.microUsd, why:reply?.text ? 'answer_failed_validation' : `no_usable_answer_${reply?.stopReason ?? 'unknown'}` };
  }
}
module.exports = { IntensiveAdvisor, PHASE_FOCUS, fingerprint };
