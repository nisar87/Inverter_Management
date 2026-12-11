'use strict';
// IL-09/11: deterministic, immutable completion evidence; no provider call.
// Report sums sampled minutes only. No extrapolation, utility-bill savings, inferred SOC or health score.
const DAY=86400000, MIN=60000;
const int=(v,hi=Number.MAX_SAFE_INTEGER)=>Number.isSafeInteger(v)&&v>=0&&v<=hi;
const number=(v,lo,hi)=>typeof v==='number'&&Number.isFinite(v)&&v>=lo&&v<=hi;
const round=v=>Math.round(v*1000)/1000;
const statuses=['AI_SUGGESTION','HYPOTHESIS','SIMULATION_TESTED','OBSERVED','ESTABLISHED','CONTRADICTED','RETIRED','REJECTED'];
const kindCounts=()=>({routine:0,event:0,daily:0});
function financialSummary(c){
  const values=[...c.entries.values()];
  const attemptsByKind=kindCounts(), responsesByKind=kindCounts();
  const tokens={inputTokens:0,outputTokens:0,cacheCreationInputTokens:0,cacheReadInputTokens:0};
  let reconciledMicroUsd=0,estimatedMicroUsd=0,outstandingMicroUsd=0,settled=0,notSent=0,unknown=0,uncertainSettled=0;
  for(const v of values){
    attemptsByKind[v.kind]++;
    if(v.status==='settled'){
      settled++;
      if(!v.usage||v.anomaly){estimatedMicroUsd+=v.actual;uncertainSettled++;}
      else reconciledMicroUsd+=v.actual;
      if(v.usage)for(const k of Object.keys(tokens))tokens[k]+=v.usage[k];
      if(c.reports.has(v.key))responsesByKind[v.kind]++;
    }else if(v.status==='failed')notSent++;
    else{outstandingMicroUsd+=v.reserved;unknown++;}
  }
  const heldResponses=[...c.reports.values()].filter(v=>!!v.validationHold).length;
  return {allowanceMicroUsd:c.authorization.allowanceMicroUsd,marginMicroUsd:c.authorization.marginMicroUsd,
    reconciledMicroUsd,estimatedMicroUsd,outstandingMicroUsd,remainingMicroUsd:c.remaining(),
    attempts:values.length,settled,notSent,unknown,uncertainSettled,recordedResponses:c.reports.size,heldResponses,
    attemptsByKind,responsesByKind,reportedTokens:tokens};
}
function interval(c){
  if(c.startedAt===undefined)return {from:null,to:null,daysCompleted:0,elapsedMs:0};
  const from=c.startedAt,to=Math.max(from,Math.min(c.deadline(),c.stopReasonAt??c.completedAt));
  return {from,to,daysCompleted:Math.floor((to-from)/DAY),elapsedMs:to-from};
}
function measuredCoverage(history,range,asOf){
  const r={expectedMinutes:0,pairedMinutes:0,loadMinutes:0,pvMinutes:0,batteryMinutes:0,chargeMinutes:0,dischargeMinutes:0,
    loadSampleKwh:null,pvSampleKwh:null,batteryMinV:null,batteryMaxV:null,chargeSampleAh:null,dischargeSampleAh:null};
  if(range.from===null)return r;
  const start=Math.ceil(range.from/MIN),end=Math.floor(range.to/MIN);
  r.expectedMinutes=Math.max(0,end-start);
  let load=0,pv=0,charge=0,discharge=0;
  for(let m=start;m<end;m+=1440){
    for(const row of history.rowsInRange(m,Math.min(end,m+1440))){
      if(row.receivedAt>asOf)continue;
      const s=row.sample;
      const l=number(s.loadW,0,150000),p=number(s.pvW,0,150000),b=number(s.battV,0.000001,500);
      if(l){r.loadMinutes++;load+=s.loadW;}
      if(p){r.pvMinutes++;pv+=s.pvW;}
      if(b){r.batteryMinutes++;r.batteryMinV=Math.min(r.batteryMinV??s.battV,s.battV);r.batteryMaxV=Math.max(r.batteryMaxV??s.battV,s.battV);}
      if(l&&p&&b)r.pairedMinutes++;
      if(number(s.chargeA,0,500)){r.chargeMinutes++;charge+=s.chargeA;}
      if(number(s.dischargeA,0,500)){r.dischargeMinutes++;discharge+=s.dischargeA;}
    }
  }
  if(r.loadMinutes)r.loadSampleKwh=round(load/60000);
  if(r.pvMinutes)r.pvSampleKwh=round(pv/60000);
  if(r.chargeMinutes)r.chargeSampleAh=round(charge/60);
  if(r.dischargeMinutes)r.dischargeSampleAh=round(discharge/60);
  if(r.batteryMinutes){r.batteryMinV=round(r.batteryMinV);r.batteryMaxV=round(r.batteryMaxV);}
  return r;
}
/** Snapshot only campaign-attributed revisions already synchronized by the controller.
 * Unknown synchronization is represented as null, not zero. Subsequent measured outcomes
 * continue to update the existing knowledge repository; this historical snapshot stays fixed. */
function knowledgeSummary(c,shared){
  if(!shared?.upserts||shared.corrupt||shared.fault)return null;
  const counts=Object.fromEntries(statuses.map(k=>[k,0]));
  let adjudicatedReceipts=0,recoveredOnly=0;
  const canonical=new Set(),recovered=new Set();
  for(const [key,value] of shared.upserts){
    if(!key.startsWith('knowledge.row|'))continue;
    let p;try{p=JSON.parse(value.c);}catch(_){return null;}
    const row=p.row;if(!row||row.installation!==c.installation)continue;
    if(p.table==='knowledge_item'&&row.origin==='AI'){
      let prov;try{prov=JSON.parse(row.provenance);}catch(_){continue;}
      if(prov.campaignId===c.authorization.campaignId&&prov.provider==='anthropic'&&c.reports.has(prov.receipt)&&
        !c.reports.get(prov.receipt).validationHold&&statuses.includes(row.status))counts[row.status]++;
    }else if(p.table==='ai_consultation'&&typeof row.requestKey==='string'){
      const suffix='|'+c.authorization.campaignId+'|';
      const index=row.requestKey.lastIndexOf(suffix);
      if(index<0)continue;
      const receipt=row.requestKey.slice(index+suffix.length),prefix=row.requestKey.slice(0,index);
      if(!c.reports.has(receipt))continue;
      if(prefix===c.installation+'|il-receipt'&&['ACCEPTED_AS_HYPOTHESIS','REJECTED'].includes(row.validation))canonical.add(receipt);
      if(prefix===c.installation+'|il-recovered'&&row.validation==='RECOVERED_REVIEW')recovered.add(receipt);
    }
  }
  adjudicatedReceipts=canonical.size;recoveredOnly=[...recovered].filter(k=>!canonical.has(k)).length;
  return {revisions:Object.values(counts).reduce((a,b)=>a+b,0),byStatus:counts,adjudicatedReceipts,recoveredOnly};
}
function questions(c){
  const seen=new Set(),out=[];
  for(const report of [...c.reports.values()].reverse()){
    if(report.validationHold)continue;
    for(const v of [...(report.response?.missingInformation??[]),...(report.response?.measurements??[])]){
      if(typeof v!=='string'||!v.trim()||v.length>160)continue;
      const key=v.trim().toLowerCase();if(seen.has(key))continue;
      seen.add(key);out.push(v.trim());if(out.length>=10)return out;
    }
  }
  return out;
}
function buildCompletion({campaign:c,history,shared,now}){
  if(!c.authorization||c.completedAt===undefined||c._open()||!history||history.reason())return null;
  const range=interval(c);
  return {schema:1,campaignId:c.authorization.campaignId,asOf:now,completedAt:c.completedAt,completionReason:c.stopReason,
    ...range,coverage:measuredCoverage(history,range,now),
    observationWindows:c.slots?.size??0,dailyReviews:c.dailyReviews?.size??0,
    dailyAnalyses:[...c.reports.values()].filter(v=>v.reviewDay!==undefined&&!v.validationHold).length,
    financial:financialSummary(c),knowledge:knowledgeSummary(c,shared),suggestedMeasurements:questions(c)};
}
function validCompletion(r,c,at){
  if(!r||typeof r!=='object'||Array.isArray(r)||r.schema!==1||!c.authorization||c.completedAt===undefined||c._open()||
    r.campaignId!==c.authorization.campaignId||r.asOf!==at||!int(at,4e12)||at<c.completedAt||
    r.completedAt!==c.completedAt||r.completionReason!==c.stopReason)return false;
  const range=interval(c);
  if(Object.entries(range).some(([k,v])=>r[k]!==v)||r.observationWindows!==(c.slots?.size??0)||
    r.dailyReviews!==(c.dailyReviews?.size??0)||r.dailyAnalyses!==[...c.reports.values()].filter(v=>v.reviewDay!==undefined&&!v.validationHold).length||
    JSON.stringify(r.financial)!==JSON.stringify(financialSummary(c))||JSON.stringify(r.suggestedMeasurements)!==JSON.stringify(questions(c)))return false;
  const v=r.coverage,expected=range.from===null?0:Math.max(0,Math.floor(range.to/MIN)-Math.ceil(range.from/MIN));
  if(!v||v.expectedMinutes!==expected)return false;
  for(const k of ['pairedMinutes','loadMinutes','pvMinutes','batteryMinutes','chargeMinutes','dischargeMinutes'])if(!int(v[k],expected))return false;
  if(v.pairedMinutes>Math.min(v.loadMinutes,v.pvMinutes,v.batteryMinutes))return false;
  for(const [field,count,max] of [['loadSampleKwh','loadMinutes',90000],['pvSampleKwh','pvMinutes',90000],
    ['batteryMinV','batteryMinutes',500],['batteryMaxV','batteryMinutes',500],['chargeSampleAh','chargeMinutes',300000],['dischargeSampleAh','dischargeMinutes',300000]]){
    if(v[count]===0?v[field]!==null:!number(v[field],0,max))return false;
  }
  if(v.batteryMinV!==null&&v.batteryMinV>v.batteryMaxV)return false;
  const k=r.knowledge;
  if(k!==null){
    if(!k||!k.byStatus||Object.keys(k.byStatus).sort().join()!==[...statuses].sort().join()||
      !Object.values(k.byStatus).every(n=>int(n,1e6))||k.revisions!==Object.values(k.byStatus).reduce((a,b)=>a+b,0)||
      !int(k.adjudicatedReceipts,c.reports.size)||!int(k.recoveredOnly,c.reports.size-k.adjudicatedReceipts))return false;
  }
  return true;
}
module.exports={buildCompletion,validCompletion,financialSummary};
