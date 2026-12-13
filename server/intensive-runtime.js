'use strict';
// Production coordination boundary. Only the owner session can authorize spending.
// A restored credential does not activate a campaign. Missing/changed financial state blocks
// all automatic paid consultations until independently reconciled. No provider fallback on a request.
const fs = require('fs');
const path = require('path');
const { createHash } = require('crypto');
const { IntensiveCampaign, FRESH } = require('./intensive-campaign');
const { buildReview,reviewEvidence,qualifiedReview } = require('./intensive-review');
const {buildConsolidation}=require('./intensive-consolidation');
const { detectEvents }=require('./intensive-events');
const { detectOutcomes,OUTCOME_TYPES }=require('./intensive-outcomes');
const { detectRecovery,TYPE:RECOVERY_TYPE }=require('./intensive-recovery');
const {financeContext,sameFinance}=require('./intensive-finance');
const { contextEvidence,equipmentBoundary,currentBattery,phoneEvidence }=require('./intensive-evidence');
const { buildCompletion }=require('./intensive-summary');
const { FinancialBackup,hasRecoveryHold,backupFile }=require('./intensive-backup');
const { IntensiveAdvisor } = require('./intensive-advisor');
const { createClaudeProvider } = require('./ai-claude');
const { createClaudePricing } = require('./ai-claude-pricing');
const digest = value => createHash('sha256').update(JSON.stringify(value)).digest('hex');
const number = v => typeof v === 'number' && Number.isFinite(v);
const recent = (v, now) => Number.isSafeInteger(v) && v > 0 && v <= now && now-v <= FRESH;
const stoppedUnsafely = new Set(['usage_unreconciled','usage_exceeded_reservation']);
const fields = ['ownerAuthorized','firstCampaignConfirmed','eligibleCreditConfirmed','creditOnlyConfirmed','confirmedStandardPricing',
  'allowanceMicroUsd','marginMicroUsd','creditExpiresAt','model','inputUsdPerMTok','outputUsdPerMTok','returnOpenAi'];

/** Existing authenticated vendor snapshot AND existing durable minute history must corroborate
 * measured fields. Compatibility/display zeros, stale or future observations, old generations,
 * history backfill, partial snapshots and demo (the app does not link in Demo mode) do not qualify.
 * This trusts an enrolled healthy controller, as does the existing evidence architecture; it
 * is not cryptographic attestation by the inverter/vendor. No extra vendor requests are made. */
function qualifyDetail({ authority, shared, history, id, generation, now, maxAgeMin = 2, slackMs = FRESH }) {
  const no = why => ({ ok: false, why });
  if (!authority?.advisoryAuthorityTag(id,generation)) return no('authority_not_current');
  if (!shared || shared.corrupt || shared.fault) return no('shared_state_unavailable');
  if (!history || history.reason()) return no('history_unavailable');
  const t=shared.currentTelemetry(), s=t?.status;
  if (!s) return no('no_telemetry');
  if (t.by!==id || t.generation!==generation) return no('telemetry_not_from_this_source');
  if (t.ageMs>FRESH || !recent(t.atMs,now) || !recent(t.receivedAt,now) || !recent(s.fetchedAt,now)) return no('server_reading_not_fresh');
  if (!Number.isSafeInteger(s.updateAgeMin) || s.updateAgeMin<0) return no('vendor_report_time_unreadable');
  if (s.updateAgeMin>maxAgeMin) return no(`vendor_report_is_${s.updateAgeMin}_min_old_limit_${maxAgeMin}`);
  if (typeof s.lastUpdate!=='string' || !s.lastUpdate.trim()) return no('vendor_report_time_missing');
  if (!number(s.oPvW) || s.oPvW<0 || !number(s.oLoadW) || s.oLoadW<0 || !number(s.oBattV) || s.oBattV<=0) return no('vendor_values_missing');
  // `slackMs` is FRESH for phones. The host sees a vendor report that is minutes old, so it widens only this row window.
  const slackRecent=(v)=>Number.isSafeInteger(v) && v>0 && v<=now && now-v<=slackMs;
  for(const r of history.rowsInRange(Math.max(1,Math.ceil((now-slackMs)/60000)),Math.floor(now/60000)+1).reverse()){
    const v=r.sample, atMs=v.minute*60000;
    if(r.by!==id || r.generation!==generation || !slackRecent(r.receivedAt) || !slackRecent(atMs) || Math.abs(atMs-s.fetchedAt)>slackMs)continue;
    if(v.pvW===s.oPvW && v.loadW===s.oLoadW && v.battV===s.oBattV)return {ok:true,atMs:slackMs>FRESH?s.fetchedAt:atMs};
  }
  return no('no_history_row_matches_the_reading');
}
function qualifyObservation(args) { const r=qualifyDetail(args); return r.ok?{atMs:r.atMs}:null; }

/** Identity never leaves the server. Existing shared battery profiles are included so a
 * synchronized replacement invalidates a response; Android also rechecks its local epochs.
 * A new controller generation by itself does not create a new paid evidence fingerprint. */
function equipmentTag(shared,installation) {
  if (!shared?.equipment || shared.corrupt || shared.fault) return null;
  const inverter=shared.equipment.get('inverter')?.epochId;
  if(!inverter)return null;
  const battery=currentBattery(shared,installation);
  if(!battery.ok)return null;
  const epochs=['inverter','array','breaker'].map(k=>[k,shared.equipment.get(k)?.epochId??null]);
  // Retain the previous fingerprint shape for unaffected installations.
  return digest({epochs,battery:battery.profile?[battery.profile.epochId]:[]});
}

/** Compact measured summaries. Do not extrapolate energy over missing minutes.
 * Only current-generation rows under the current equipment identity; no IDs or raw history leave the server. */
function observationSummary({history,shared,id,generation,now,qualifiedAt,startedAt,installation}) {
  const boundary=equipmentBoundary(shared,installation);
  if(boundary===null||!Number.isSafeInteger(startedAt)||!Number.isSafeInteger(qualifiedAt))return null;
  const minute=Math.floor(qualifiedAt/60000);
  const from=Math.max(minute-29, Math.ceil(Math.max(boundary,startedAt)/60000));
  const values=[];
  if(from>minute)return null;
  for(const r of history.rowsInRange(Math.max(1,from),minute+1)){
    const s=r.sample;
    if(r.by!==id||r.generation!==generation||s.minute<from||s.minute>minute||r.receivedAt>now||r.receivedAt<s.minute*60000)continue;
    if(number(s.pvW)&&s.pvW>=0&&number(s.loadW)&&s.loadW>=0&&number(s.battV)&&s.battV>0)values.push(s);
  }
  if(!values.length)return null;
  const round=(n,step)=>Math.round(n/step)*step;
  return {observedMinutes:values.length,
    observedLoadMeanW:round(values.reduce((n,v)=>n+v.loadW,0)/values.length,25),
    observedPvMeanW:round(values.reduce((n,v)=>n+v.pvW,0)/values.length,25),
    observedBatteryMinV:Math.max(0.001,round(Math.min(...values.map(v=>v.battV)),0.1)),
    observedBatteryMaxV:Math.max(0.001,round(Math.max(...values.map(v=>v.battV)),0.1))};
}

class IntensiveRuntime {
  constructor({campaign,pricing,provider,binding,liveEnabled,history,openAiConfigured,now=Date.now}) {
    Object.assign(this,{campaign,pricing,binding,liveEnabled,history,historyStream:history.streamId,openAiConfigured,now});
    this.advisor=new IntensiveAdvisor({campaign,pricing,provider,rejectDump:campaign&&campaign.file?String(campaign.file)+'.last-rejected.json':null});
  }
  configurationValid(){
    return this.liveEnabled===true && !this.campaign.archivalOnly && !hasRecoveryHold(this.campaign.file) && this.campaign.checkIntegrity() &&
      (!this.financialBackup||(this.financialBackup.integrity({required:!!this.campaign.authorization})&&(!this.campaign.authorization||this.financialBackup.ready()))) && !this.history.reason() && this.history.streamId===this.historyStream &&
      (!this.campaign.authorization || this.campaign.authorization.binding===this.binding);
  }
  status() {
    let configured=this.configurationValid();
    let s=this.campaign.status();
    if(configured){
      try{
        this.captureReviews(s);
        if(s.state==='complete'&&!this.campaign.finalSummary&&(this.campaign.dailyReviews?.size??0)===s.daysCompleted){
          const summary=buildCompletion({campaign:this.campaign,history:this.history,shared:this.shared,now:this.now()});
          if(summary)this.campaign.recordFinalSummary(summary);
        }
      }catch(_){/* An incomplete report cannot enable a different paid provider. */}
      configured=this.configurationValid();s=this.campaign.status();
    }
    s.finalReportReady=!!this.campaign.finalSummary;
    const healthy=configured && s.state!=='reconciliation_required';
    const wantsReturn=healthy&&s.state==='complete'&&this.campaign.authorization?.returnOpenAi===true;
    const transitionBlockReason=!wantsReturn?null:
      s.uncertain>0||s.reservedMicroUsd>0||stoppedUnsafely.has(s.completionReason)?'unreconciled_spending':
      !s.finalReportReady?'completion_report_pending':
      !this.openAiConfigured?'normal_provider_unavailable':null;
    const normalAllowed=wantsReturn&&transitionBlockReason===null;
    const state=!configured ? 'reconciliation_required' : s.state;
    const reviewOpportunityDay=healthy&&s.state==='active'&&s.daysCompleted>=1&&
      !this.campaign.dailyAttempts.has(s.daysCompleted)&&
      qualifiedReview(this.campaign.dailyReviews.get(s.daysCompleted))?s.daysCompleted:0;
    return {...s,state,configured,normalAllowed,transitionBlockReason,reviewOpportunityDay,
      provider:healthy && s.state==='active'?'anthropic':normalAllowed?'openai':'local',
      model:healthy && s.state==='active'?this.pricing.model:null,configuredClaudeModel:this.pricing.model};
  }
  captureReviews(s){
    if(this.campaign.finalSummary||this.campaign.archivalOnly)return;
    for(let day=1;day<=s.daysCompleted;day++){
      const prior=this.campaign.dailyReviews?.get(day),now=this.now();
      if(prior&&!this.campaign.canRefreshReview(prior,now))continue;
      const review=buildReview({campaign:this.campaign,history:this.history,shared:this.shared,day,now});
      if(review)this.campaign.recordReview(review);
    }
  }
  reviews(){
    const s=this.status();
    if(s.state==='reconciliation_required')return {status:s.state};
    const reviews=[...this.campaign.dailyReviews?.values()??[]].map(review=>{
      const analysis=[...this.campaign.reports.values()].find(v=>v.reviewDay===review.day);
      return {review,analysis:analysis&&!analysis.validationHold?{interpretation:analysis.response.interpretation,missingInformation:analysis.response.missingInformation,measurements:analysis.response.measurements,confidence:analysis.response.confidence,model:analysis.model}:null};
    });
    return {status:'ok',campaignId:s.campaignId,reviews};
  }
  summary(){
    const s=this.status();
    if(s.state==='reconciliation_required')return {status:s.state};
    if(!this.campaign.finalSummary)return {status:'not_complete'};
    return {status:'ok',report:this.campaign.finalSummary};
  }
  eventOpportunity(context,s=this.status()){
    if(s.state!=='active'||!this.configurationValid()||!context)return null;
    const {authority,shared,history,id,generation,credential}=context, now=this.now();
    if(history?.streamId!==this.historyStream||authority?.authenticate(credential)!==id||
      this.campaign._open()||now-(this.campaign.lastAttemptAt??-Infinity)<60000||
      now-(this.campaign.lastEventAt??-Infinity)<5*60000)return null;
    const epoch=equipmentTag(shared,this.campaign.installation), q=qualifyObservation({...context,now});
    if(!epoch||!q)return null;
    const boundary=equipmentBoundary(shared,this.campaign.installation);if(boundary===null)return null;
    const fromMs=Math.max(s.startedAt,boundary);
    const evidence={history,shared,id,generation,now,qualifiedAt:q.atMs,fromMs,campaignId:s.campaignId,equipmentEpoch:epoch,
      installation:this.campaign.installation};
    const recent=detectEvents(evidence).find(e=>!this.campaign.keys.has(e.key));
    if(recent)return recent;
    const recovery=detectRecovery(evidence).find(e=>!this.campaign.keys.has(e.key));
    if(recovery)return recovery;
    return detectOutcomes(evidence).find(e=>!this.campaign.keys.has(e.key))??null;
  }
  /** Read-only receipt recovery: journal insertion order is stable across replay. Never dispatch,
   * reserve, renew, or turn a held response into usable knowledge on a read. Wait briefly while
   * the original controller commits its Room transaction. Held responses are also archival evidence.
   * All reads are still fenced by the local financial/configuration witness. */
  receiptPage({campaignId,after=0,limit=4}={}){
    if(!this.configurationValid())return {status:'reconciliation_required'};
    if(typeof campaignId!=='string'||campaignId!==this.campaign.authorization?.campaignId)
      return {status:'campaign_changed'};
    if(!Number.isSafeInteger(after)||after<0||!Number.isSafeInteger(limit)||limit<1||limit>8)
      return {status:'invalid_request'};
    const entries=[...this.campaign.reports.entries()];
    if(after>entries.length)return {status:'receipt_cursor_invalid'};
    const receipts=[];
    let upTo=after;
    for(let i=after;i<Math.min(entries.length,after+limit);i++){
      const [key,consultation]=entries[i];
      const stamp=Date.parse(consultation.generatedAt);
      if(!/^il:[a-f0-9]{56}$/.test(key)||consultation.campaignId!==campaignId||consultation.provider!=='anthropic'||
        !Number.isSafeInteger(stamp))return {status:'reconciliation_required'};
      if(this.now()-stamp<180000)break; // do not jump over an immature receipt
      receipts.push({ordinal:i+1,key,consultation});upTo=i+1;
    }
    return {status:'ok',schema:1,campaignId,after,upTo,total:entries.length,more:upTo<entries.length,receipts};
  }
  /** Owner-facing setup information: only reviewed rates and readiness, never keys, bindings or vault contents. */
  ownerStatus(){
    const s=this.status(),vaultReady=!this.financialBackup||this.financialBackup.ready();
    return {...s,setup:{canAuthorize:s.state==='not_authorized'&&s.configured&&vaultReady,
      vaultReady,model:this.pricing.model,inputUsdPerMTok:this.inputPrice,outputUsdPerMTok:this.outputPrice,
      minimumReservationMicroUsd:this.pricing.reserve(this.advisor.maxOutputTokens??4096),
      maximumAllowanceMicroUsd:100000000,returnOpenAiAvailable:this.openAiConfigured,
      providerCreditVerified:false}};
  }
  backupPage(q){
    if(!this.configurationValid())return {status:'reconciliation_required'};
    return this.financialBackup?.page(this.campaign,q)??{status:'backup_not_configured'};
  }
  normalAllowed(){return this.status().normalAllowed===true;}
  authorize(body){
    if(this.financialBackup && !this.financialBackup.ready())throw Error('initialize the financial recovery vault first');
    if(!this.configurationValid() || this.campaign.authorization || !body || typeof body!=='object' || Array.isArray(body) ||
      Object.keys(body).some(k=>!fields.includes(k)) || body.ownerAuthorized!==true || body.firstCampaignConfirmed!==true ||
      body.eligibleCreditConfirmed!==true || body.creditOnlyConfirmed!==true || body.confirmedStandardPricing!==true ||
      typeof body.returnOpenAi!=='boolean' || (body.returnOpenAi && !this.openAiConfigured) || body.model!==this.pricing.model ||
      body.inputUsdPerMTok!==this.inputPrice || body.outputUsdPerMTok!==this.outputPrice)
      throw Error('explicit authorization and confirmed credit-only configuration required');
    if(!Number.isSafeInteger(body.allowanceMicroUsd)||!Number.isSafeInteger(body.marginMicroUsd)||
      body.allowanceMicroUsd-body.marginMicroUsd<this.pricing.reserve(this.advisor.maxOutputTokens??4096))
      throw Error('allowance cannot cover one safe reservation');
    this.campaign.authorize({...body,binding:this.binding});
    if(this.markerFile){try{fs.writeFileSync(this.markerFile,`campaign authorised ${new Date(this.now()).toISOString()} allowance ${body.allowanceMicroUsd}\n`,{mode:0o600,flag:'w'});}catch(_){/* the ledger and witness still guard; the marker is the second place */}}
    if(this.financialBackup&&!this.financialBackup.refresh(this.campaign))throw Error('financial checkpoint required');
    return this.status();
  }
  stop(){if(!this.campaign.checkIntegrity())throw Error('campaign unavailable');this.campaign.stop('owner_stopped');return this.status();}
  observe(context){
    this.shared=context.shared;
    if(!this.configurationValid() || !this.campaign.authorization || context.history?.streamId!==this.historyStream)return false;
    const q=qualifyObservation({...context,now:this.now()});
    return !!q && this.campaign.observe({...q,real:true,qualified:true,authoritative:true});
  }
  async consult(body, context) {
    if(!this.configurationValid())return {status:'reconciliation_required'};
    try{if(this.financialBackup&&!this.financialBackup.verifiedHead())return {status:'backup_not_configured'};}
    catch(_){return {status:'reconciliation_required'};}
    this.shared=context.shared;
    const s=this.status();
    if(body?.providerMode==='normal' || (body?.providerMode==='intensive' && body.campaignId!==s.campaignId))
      return {status:'campaign_changed'};
    if(['CAMPAIGN_DISCOVERY','CAMPAIGN_DAILY_REVIEW','CAMPAIGN_EVENT'].includes(body?.trigger) && body?.providerMode!=='intensive')return {status:'invalid_request'};
    const {authority,shared,history,id,generation,credential}=context;
    if(history?.streamId!==this.historyStream)return {status:'reconciliation_required'};
    const authTag=authority?.advisoryAuthorityTag(id,generation), epoch=equipmentTag(shared,this.campaign.installation);
    if(!authTag || authority.authenticate(credential)!==id)return {status:'not_controller'};
    if(!epoch)return {status:'unknown_equipment'};
    const q=qualifyObservation({...context,now:this.now()});
    if(!q)return {status:'no_qualified_observation',retrySafe:true};
    this.observe(context);
    const finance=financeContext({...context,now:this.now()});
    const current=()=>this.configurationValid() && authority.authenticate(credential)===id &&
      authority.advisoryAuthorityTag(id,generation)===authTag && equipmentTag(shared,this.campaign.installation)===epoch &&
      history.streamId===this.historyStream && !history.reason() &&
      sameFinance(finance,financeContext({...context,now:this.now()}));
    // Derive the observed fields here, independently of the requesting phone's evidence.
    const window={...context,now:this.now(),qualifiedAt:q.atMs,startedAt:this.campaign.startedAt,installation:this.campaign.installation};
    const measured=observationSummary(window);
    const wider=contextEvidence(window);
    if(!measured||!wider)return {status:'no_qualified_observation',retrySafe:true};
    // Only the last phase receives the bounded archive of preceding phases.
    // Historical snapshots are not asserted to belong to today's equipment.
    const consolidation=s.phase==='knowledge_consolidation'?buildConsolidation(this.campaign,s.daysCompleted):null;
    const observed={...measured,...wider,...finance,...(consolidation?{consolidation}:{})};
    let reviewDay=null,event=null;
    let evidence={...phoneEvidence(body?.evidence),...observed};
    if(body?.trigger==='CAMPAIGN_DAILY_REVIEW'){
      reviewDay=s.daysCompleted;
      if(s.state!=='active'||reviewDay<1||body.reviewDay!==reviewDay)return {status:'invalid_review_day'};
      const review=this.campaign.dailyReviews?.get(reviewDay);
      if(!qualifiedReview(review))return {status:'insufficient_coverage'};
      // The day, all measured aggregates and comparison counts are derived here. No phone can fabricate them.
      evidence={currentPrinciples:body?.evidence?.currentPrinciples,...observed,...reviewEvidence(review)};
    }
    if(body?.trigger==='CAMPAIGN_EVENT'){
      event=this.eventOpportunity(context,this.status());
      if(!event||body.eventKey!==event.key)return {status:'event_not_qualified'};
      evidence={currentPrinciples:body?.evidence?.currentPrinciples,...observed,
        eventType:event.type,eventBefore:event.before,eventAfter:event.after,
        ...(OUTCOME_TYPES.includes(event.type)?{eventExpectedMinutes:event.expectedMinutes,eventCoveredMinutes:event.coveredMinutes,eventUpperKwh:event.upperKwh}:{}),
        ...(event.type===RECOVERY_TYPE?{eventBeforeNetMinutes:event.beforeNetMinutes,eventAfterNetMinutes:event.afterNetMinutes}:{})};
    }else if(body?.eventKey!==undefined)return {status:'invalid_request'};
    // The phone can request the current opportunity, never grant itself event-rate privilege.
    return this.advisor.consult({...body,evidence},{current,equipmentEpoch:epoch,reviewDay,event});
  }
  close(){this.campaign.close();}
}
function unavailable(){return {status:()=>({state:'reconciliation_required',provider:'local',configured:false,normalAllowed:false}),
  ownerStatus:()=>({state:'reconciliation_required',provider:'local',configured:false,normalAllowed:false,setup:{canAuthorize:false,vaultReady:false,providerCreditVerified:false}}),
  normalAllowed:()=>false,backupPage:()=>({status:'reconciliation_required'}),eventOpportunity:()=>null,summary:()=>({status:'reconciliation_required'}),receiptPage:()=>({status:'reconciliation_required'}),reviews:()=>({status:'reconciliation_required'}),authorize:()=>{throw Error('campaign unavailable');},stop:()=>{throw Error('campaign unavailable');},
  observe:()=>false,consult:async()=>({status:'reconciliation_required'}),close:()=>{}};}

/** Startup never authorizes or dispatches. An existing ledger, restored Claude configuration,
 * or explicit runtime flag opts this installation into the safety gate even if incomplete.
 * The local witness detects one-sided missing/rolled-back state; simultaneous loss of both
 * still requires human reconciliation and no automatic renewal. Off-host ledger recovery is separate. */
function createIntensiveRuntime({env=process.env,installation,history,shared=null,now=Date.now,fetchImpl,defaultFile,openAiConfigured=false,vaultState=null,markerFile=null}) {
  const file=env.INTENSIVE_LEDGER_FILE || defaultFile || path.join(__dirname,'intensive-campaign.jsonl');
  const guardFile=file+'.witness';
  const requested=!!(env.INTENSIVE_LIVE_ENABLED || env.INTENSIVE_LEDGER_FILE || env.ANTHROPIC_API_KEY || env.CLAUDE_MODEL ||
    env.CLAUDE_INPUT_USD_PER_MTOK || env.CLAUDE_OUTPUT_USD_PER_MTOK || fs.existsSync(file) || fs.existsSync(guardFile) || fs.existsSync(backupFile(file)) || hasRecoveryHold(file));
  if(!requested)return null;
  let campaign;
  try {
    if(hasRecoveryHold(file))return unavailable();
    if(!installation || !history?.streamId || history.reason() || env.INTENSIVE_LIVE_ENABLED!=='1' || !env.ANTHROPIC_API_KEY)
      return unavailable();
    const inputPrice=Number(env.CLAUDE_INPUT_USD_PER_MTOK), outputPrice=Number(env.CLAUDE_OUTPUT_USD_PER_MTOK);
    const pricing=createClaudePricing({model:env.CLAUDE_MODEL,confirmedInputUsdPerMTok:inputPrice,
      confirmedOutputUsdPerMTok:outputPrice,confirmedStandardPricing:true});
    // The actual owner confirms these rates separately on authorization; construction alone is not spending consent.
    const provider=createClaudeProvider({apiKey:env.ANTHROPIC_API_KEY,model:pricing.model,now,...(fetchImpl?{fetchImpl}:{})});
    const binding=digest({installation,stream:history.streamId,model:pricing.model,inputPrice,outputPrice,key:env.ANTHROPIC_API_KEY});
    campaign=new IntensiveCampaign({file,guardFile,installation,now});
    // A campaign was authorised here before, yet its ledger is gone: never treat this as a fresh installation (a second US$100).
    if(markerFile && fs.existsSync(markerFile) && !campaign.authorization){campaign.close();return unavailable();}
    const runtime=new IntensiveRuntime({campaign,pricing,provider,binding,liveEnabled:true,history,openAiConfigured:openAiConfigured===true,now});
    Object.assign(runtime,{inputPrice,outputPrice,shared,markerFile,
      financialBackup:vaultState?new FinancialBackup({file,installation,vaultState,now}):null});
    return runtime;
  } catch(_){campaign?.close();return unavailable();}
}
module.exports={createIntensiveRuntime,qualifyObservation,qualifyDetail,equipmentTag};
