'use strict';
// IL-07: reproducible, bounded review of a completed 24-hour campaign window.
// Snapshot only accepted minute data and already-synchronized outcome/knowledge records.
// Sample-derived energy is NOT a whole-house or billing total and is never extrapolated.
const DAY=86400000;
const REVIEW_GRACE_MS=2*3600000;
const int=(v,hi)=>Number.isSafeInteger(v)&&v>=0&&v<=hi;
const num=(v,lo,hi)=>typeof v==='number'&&Number.isFinite(v)&&v>=lo&&v<=hi;
const round=v=>Math.round(v*1000)/1000;
const fields=['day','from','to','asOf','expectedMinutes','pairedMinutes','loadMinutes','pvMinutes','batteryMinutes',
  'loadSampleKwh','pvSampleKwh','batteryMinV','batteryMaxV','chargeMinutes','chargeSampleAh','dischargeMinutes','dischargeSampleAh',
  'plansJudged','demandAboveBand','demandCompared','reserveCompared','knowledgeNew','knowledgeReviewed','knowledgeContradicted','consultations','heldResponses'];
function validReview(r){
  if(!r||typeof r!=='object'||Array.isArray(r)||Object.keys(r).sort().join()!==[...fields].sort().join())return false;
  if(!int(r.day,25)||r.day<1||!int(r.from,4e12)||r.to!==r.from+DAY||!int(r.asOf,4e12)||r.asOf<r.to||
    r.expectedMinutes!==Math.floor(r.to/60000)-Math.ceil(r.from/60000))return false;
  for(const k of ['pairedMinutes','loadMinutes','pvMinutes','batteryMinutes','chargeMinutes','dischargeMinutes'])
    if(!int(r[k],r.expectedMinutes))return false;
  if(r.pairedMinutes>Math.min(r.loadMinutes,r.pvMinutes,r.batteryMinutes))return false;
  for(const [v,c,hi] of [['loadSampleKwh','loadMinutes',3600],['pvSampleKwh','pvMinutes',3600],
      ['chargeSampleAh','chargeMinutes',12000],['dischargeSampleAh','dischargeMinutes',12000],
      ['batteryMinV','batteryMinutes',500],['batteryMaxV','batteryMinutes',500]]){
    if(r[c]===0 ? r[v]!==null : !num(r[v],0,hi))return false;
  }
  if(r.batteryMinV!==null&&r.batteryMinV>r.batteryMaxV)return false;
  for(const k of ['plansJudged','demandAboveBand','demandCompared','reserveCompared','knowledgeNew','knowledgeReviewed','knowledgeContradicted','consultations','heldResponses'])
    if(!int(r[k],1e6))return false;
  return r.demandAboveBand<=r.demandCompared&&r.demandCompared<=r.plansJudged&&r.reserveCompared<=r.plansJudged&&
    r.knowledgeContradicted<=r.knowledgeReviewed&&r.heldResponses<=r.consultations;
}
function qualifiedReview(r){return !!r&&r.expectedMinutes>0&&r.pairedMinutes*2>=r.expectedMinutes;}
function buildReview({campaign,history,shared,day,now}){
  const from=campaign.startedAt+(day-1)*DAY,to=from+DAY;
  if(!int(day,25)||day<1||!Number.isSafeInteger(from)||to>now||!history||history.reason())return null;
  const first=Math.ceil(from/60000),end=Math.floor(to/60000);
  const samples=history.rowsInRange(first,end).filter(r=>r.receivedAt<=now).map(r=>r.sample);
  const usable=(k,lo,hi)=>samples.map(s=>s[k]).filter(v=>num(v,lo,hi));
  const load=usable('loadW',0,150000),pv=usable('pvW',0,150000),battery=usable('battV',0.000001,500);
  const charge=usable('chargeA',0,500),discharge=usable('dischargeA',0,500);
  const sum=(xs,div)=>xs.length?round(xs.reduce((a,b)=>a+b,0)/div):null;
  const inDay=t=>Number.isSafeInteger(t)&&t>=from&&t<to;
  const r={day,from,to,asOf:now,expectedMinutes:end-first,
    pairedMinutes:samples.filter(s=>num(s.loadW,0,150000)&&num(s.pvW,0,150000)&&num(s.battV,0.000001,500)).length,
    loadMinutes:load.length,pvMinutes:pv.length,batteryMinutes:battery.length,loadSampleKwh:sum(load,60000),pvSampleKwh:sum(pv,60000),
    batteryMinV:battery.length?round(Math.min(...battery)):null,batteryMaxV:battery.length?round(Math.max(...battery)):null,
    chargeMinutes:charge.length,chargeSampleAh:sum(charge,60),dischargeMinutes:discharge.length,dischargeSampleAh:sum(discharge,60),
    plansJudged:0,demandAboveBand:0,demandCompared:0,reserveCompared:0,knowledgeNew:0,knowledgeReviewed:0,knowledgeContradicted:0,
    consultations:0,heldResponses:0};
  for(const [k,v] of shared?.upserts??[]){
    if(!k.startsWith('knowledge.row|'))continue;
    let p;try{p=JSON.parse(v.c);}catch(_){continue;}
    const row=p.row;if(!row||typeof row!=='object'||row.installation!==campaign.installation)continue;
    if(p.table==='experience_episode'&&row.kind==='NIGHT_PLAN'&&inDay(row.endedAt)&&['OBSERVED','VERIFIED'].includes(row.outcomeStatus)){
      let o;try{o=typeof row.outcome==='string'?JSON.parse(row.outcome):null;}catch(_){continue;}
      if(!o)continue;r.plansJudged++;
      if(typeof o.demandWithinBand==='boolean'){r.demandCompared++;if(!o.demandWithinBand)r.demandAboveBand++;}
      if(o.reserveComparable===true)r.reserveCompared++;
    }
    if(p.table==='knowledge_item'){
      if(inDay(row.createdAt))r.knowledgeNew++;
      if(inDay(row.updatedAt)){
        r.knowledgeReviewed++;
        if(['CONTRADICTED','REJECTED'].includes(row.status))r.knowledgeContradicted++;
      }
    }
  }
  for(const report of campaign.reports.values()){
    if(!inDay(Date.parse(report.generatedAt)))continue;
    r.consultations++;if(report.validationHold)r.heldResponses++;
  }
  return validReview(r)?r:null;
}
// Field names explicitly describe observed sample coverage; null values are omitted.
function reviewEvidence(r){
  if(!validReview(r))return null;
  const names={day:'reviewDay',expectedMinutes:'reviewExpectedMinutes',pairedMinutes:'reviewPairedMinutes',
    loadMinutes:'reviewLoadMinutes',pvMinutes:'reviewPvMinutes',batteryMinutes:'reviewBatteryMinutes',
    loadSampleKwh:'reviewLoadSampleKwh',pvSampleKwh:'reviewPvSampleKwh',batteryMinV:'reviewBatteryMinV',batteryMaxV:'reviewBatteryMaxV',
    chargeMinutes:'reviewChargeMinutes',chargeSampleAh:'reviewChargeSampleAh',dischargeMinutes:'reviewDischargeMinutes',
    dischargeSampleAh:'reviewDischargeSampleAh',plansJudged:'reviewPlansJudged',demandAboveBand:'reviewDemandAboveBand',
    demandCompared:'reviewDemandCompared',reserveCompared:'reviewReserveCompared',knowledgeNew:'reviewKnowledgeNew',
    knowledgeReviewed:'reviewKnowledgeReviewed',knowledgeContradicted:'reviewKnowledgeContradicted',
    consultations:'reviewConsultations',heldResponses:'reviewHeldResponses'};
  return Object.fromEntries(Object.entries(names).filter(([k])=>r[k]!==null).map(([k,v])=>[v,r[k]]));
}
module.exports={buildReview,validReview,reviewEvidence,qualifiedReview,REVIEW_GRACE_MS};
