'use strict';
// Historical phase comparisons from the existing immutable daily journal.
// No raw replies, private identifiers, new provider calls or inferred totals.
const {validReview,qualifiedReview}=require('./intensive-review');
const MIN=60000,DAY=86400000;
const integer=(v,lo,hi)=>Number.isSafeInteger(v)&&v>=lo&&v<=hi;
const counts=['expectedMinutes','pairedMinutes','loadMinutes','pvMinutes','batteryMinutes',
  'chargeMinutes','dischargeMinutes','plansJudged','demandCompared','demandAboveBand','reserveCompared',
  'knowledgeNew','knowledgeReviewed','knowledgeContradicted'];
const amounts=[['loadSampleKwh','loadMinutes',18000],['pvSampleKwh','pvMinutes',18000],
  ['chargeSampleAh','chargeMinutes',60000],['dischargeSampleAh','dischargeMinutes',60000]];
const keys=['phase','completedDays','archivedDays','qualifiedDays',...counts,...amounts.map(x=>x[0])].sort().join();
function validConsolidation(v){
  if(!Array.isArray(v)||v.length<4||v.length>5)return false;
  return v.every((p,i)=>{
    if(!p||typeof p!=='object'||Array.isArray(p)||Object.keys(p).sort().join()!==keys||
      p.phase!==i+1||!integer(p.completedDays,i<4?5:1,i<4?5:4)||
      !integer(p.archivedDays,0,p.completedDays)||!integer(p.qualifiedDays,0,p.archivedDays)||
      !integer(p.expectedMinutes,p.archivedDays*1439,p.archivedDays*1440))return false;
    for(const k of counts.slice(1,7))if(!integer(p[k],0,p.expectedMinutes))return false;
    for(const k of counts.slice(7))if(!integer(p[k],0,5e6))return false;
    if(p.pairedMinutes>Math.min(p.loadMinutes,p.pvMinutes,p.batteryMinutes)||
      p.demandAboveBand>p.demandCompared||p.demandCompared>p.plansJudged||p.reserveCompared>p.plansJudged||
      p.knowledgeContradicted>p.knowledgeReviewed)return false;
    for(const [k,count,hi] of amounts){
      if(p[count]===0?p[k]!==null:typeof p[k]!=='number'||!Number.isFinite(p[k])||p[k]<0||p[k]>hi)return false;
    }
    return true;
  });
}
function buildConsolidation(campaign,completedDays){
  if(!integer(completedDays,20,24)||!Number.isSafeInteger(campaign.startedAt))return null;
  const phases=[];
  for(let first=1;first<=completedDays;first+=5){
    const completed=Math.min(5,completedDays-first+1),reviews=[];
    for(let day=first;day<first+completed;day++){
      const r=campaign.dailyReviews?.get(day);
      if(r===undefined)continue;
      const from=campaign.startedAt+(day-1)*DAY;
      if(!validReview(r)||r.day!==day||r.from!==from||r.to!==from+DAY)return null;
      reviews.push(r);
    }
    const p={phase:(first-1)/5+1,completedDays:completed,archivedDays:reviews.length,
      qualifiedDays:reviews.filter(qualifiedReview).length};
    for(const k of counts)p[k]=reviews.reduce((n,r)=>n+r[k],0);
    for(const [k,count] of amounts)
      p[k]=p[count]===0?null:Math.round(reviews.reduce((n,r)=>n+(r[k]??0),0)*1000)/1000;
    phases.push(p);
  }
  return validConsolidation(phases)?phases:null;
}
module.exports={buildConsolidation,validConsolidation};
