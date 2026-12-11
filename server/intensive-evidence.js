'use strict';
// Bounded, current-equipment/current-generation observations for advisory learning.
// Distinguish received sample coverage from elapsed time, and reported quantities
// from estimated planning context. Do not infer a utility bill, SOC, capacity or savings.
const MIN=60000;
const number=(v,lo,hi)=>typeof v==='number'&&Number.isFinite(v)&&v>=lo&&v<=hi;
const finiteTime=v=>Number.isSafeInteger(v)&&v>=0;
const round=(v,step=0.001)=>Math.round(v/step)*step;
const ranges=Object.freeze({
  contextWindowMinutes:[1,360],contextLoadMinutes:[0,360],contextPvMinutes:[0,360],
  contextBatteryMinutes:[0,360],contextGridMinutes:[0,360],contextGridPresentMinutes:[0,360],
  contextGridAbsentMinutes:[0,360],contextGridIndeterminateMinutes:[0,360],
  contextLongestGridAbsentRunMinutes:[0,360],contextChargeMinutes:[0,360],contextDischargeMinutes:[0,360],
  contextCoincidentMinutes:[0,360],contextPvBelowLoadMinutes:[0,360],
  contextLoadSampleKwh:[0,900],contextPvSampleKwh:[0,900],
  contextLoadP90W:[0,150000],contextBatteryMinV:[0.001,500],contextBatteryMaxV:[0.001,500],
  contextChargeSampleAh:[0,3000],contextDischargeSampleAh:[0,3000],
  contextGridPresentChargeMinutes:[0,360],contextGridPresentChargeSampleAh:[0,3000],
  contextGridAbsentDischargeMinutes:[0,360],contextGridAbsentDischargeSampleAh:[0,3000]
});
const planningRanges=Object.freeze({
  planningNightTypicalKwh:[0,100],planningNightHours:[0,24],
  planningForecastLowKwh:[0,200],planningForecastTypicalKwh:[0,200],
  planningRemainingHarvestKwh:[0,200],planningMeterHeadroomKwh:[-1000,1000],
  planningEffectiveBankKwh:[0,200],planningEssentialLoadW:[0,150000]
});
// Include the last known physical battery replacement as well as inverter/array/breaker epochs.
/** Use the campaign's logical installation, not the latest profile in a shared
 * legacy journal. Unbound/foreign profiles remain archived. An ambiguous pair
 * of active local banks cannot qualify as a current equipment identity. */
function currentBattery(shared,installation){
  if(typeof installation!=='string'||!installation)return {ok:false};
  const active=[];
  for(const [k,v] of shared?.upserts??[]){
    if(!k.startsWith('knowledge.row|equipment_profile|'))continue;
    let r;try{r=JSON.parse(v.c).row;}catch(_){return {ok:false};}
    if(r?.installation!==installation||r.kind!=='battery'||r.retiredAt!=null)continue;
    if(!finiteTime(r.startedAt)||typeof r.epochId!=='string'||!r.epochId||
      k!=='knowledge.row|equipment_profile|'+r.epochId)return {ok:false};
    active.push({epochId:r.epochId,startedAt:r.startedAt});
  }
  return active.length>1?{ok:false}:{ok:true,profile:active[0]??null};
}
function equipmentBoundary(shared,installation){
  const battery=currentBattery(shared,installation);
  if(!battery.ok)return null;
  let boundary=battery.profile?.startedAt??0;
  for(const k of ['inverter','array','breaker']){
    const at=shared?.equipment?.get(k)?.atMs;
    if(finiteTime(at))boundary=Math.max(boundary,at);
  }
  return boundary;
}
function contextEvidence({history,shared,id,generation,now,startedAt,qualifiedAt,installation}){
  const boundary=equipmentBoundary(shared,installation);
  if(boundary===null||!finiteTime(startedAt)||!finiteTime(qualifiedAt)||qualifiedAt>now||history?.reason())return null;
  const last=Math.floor(qualifiedAt/MIN);
  const first=Math.max(1,last-359,Math.ceil(Math.max(boundary,startedAt)/MIN));
  if(first>last)return null;
  const rows=history.rowsInRange(first,last+1).filter(r=>r.by===id&&r.generation===generation&&
    r.receivedAt<=now&&r.receivedAt>=r.sample.minute*MIN);
  if(!rows.length)return null;
  const values=(key,lo,hi)=>rows.map(r=>r.sample[key]).filter(v=>number(v,lo,hi));
  const load=values('loadW',0,150000),pv=values('pvW',0,150000),battery=values('battV',0.000001,500);
  const charge=values('chargeA',0,500),discharge=values('dischargeA',0,500);
  const grid=values('acV',0,5000);
  const present=v=>number(v,80,5000);
  const absent=v=>v===0;
  const paired=rows.filter(({sample:s})=>number(s.loadW,0,150000)&&number(s.pvW,0,150000));
  const sum=(a,d)=>round(a.reduce((x,y)=>x+y,0)/d);
  const gc=rows.filter(({sample:s})=>present(s.acV)&&number(s.chargeA,0,500)).map(r=>r.sample.chargeA);
  const gd=rows.filter(({sample:s})=>absent(s.acV)&&number(s.dischargeA,0,500)).map(r=>r.sample.dischargeA);
  let longest=0,run=0,previous=null;
  for(const {sample:s} of rows){
    run=absent(s.acV)?(previous===s.minute-1?run+1:1):0;
    previous=s.minute;longest=Math.max(longest,run);
  }
  const p90=load.length?[...load].sort((a,b)=>a-b)[Math.ceil(load.length*0.9)-1]:null;
  return {contextWindowMinutes:last-first+1,contextLoadMinutes:load.length,contextPvMinutes:pv.length,
    contextBatteryMinutes:battery.length,contextGridMinutes:grid.length,
    contextGridPresentMinutes:grid.filter(present).length,contextGridAbsentMinutes:grid.filter(absent).length,
    contextGridIndeterminateMinutes:grid.filter(v=>!present(v)&&!absent(v)).length,
    contextLongestGridAbsentRunMinutes:longest,contextChargeMinutes:charge.length,contextDischargeMinutes:discharge.length,
    contextCoincidentMinutes:paired.length,contextPvBelowLoadMinutes:paired.filter(({sample:s})=>s.pvW<s.loadW).length,
    ...(load.length?{contextLoadSampleKwh:sum(load,60000),contextLoadP90W:round(p90,25)}:{}),
    ...(pv.length?{contextPvSampleKwh:sum(pv,60000)}:{}),
    ...(battery.length?{contextBatteryMinV:Math.max(0.001,round(Math.min(...battery),0.1)),contextBatteryMaxV:Math.max(0.001,round(Math.max(...battery),0.1))}:{}),
    ...(charge.length?{contextChargeSampleAh:sum(charge,60)}:{}),
    ...(discharge.length?{contextDischargeSampleAh:sum(discharge,60)}:{}),
    contextGridPresentChargeMinutes:gc.length,...(gc.length?{contextGridPresentChargeSampleAh:sum(gc,60)}:{}),
    contextGridAbsentDischargeMinutes:gd.length,...(gd.length?{contextGridAbsentDischargeSampleAh:sum(gd,60)}:{})};
}
// Namespace ownership: missing independently derived fields must remain missing.
// Otherwise a phone could supply the omitted value of an unmeasured quantity.
function phoneEvidence(input){
  if(!input||typeof input!=='object'||Array.isArray(input))return {};
  return Object.fromEntries(Object.entries(input).filter(([k])=>! /^(observed|context|review|event|finance|consolidation)/.test(k)));
}
module.exports={contextEvidence,equipmentBoundary,currentBattery,phoneEvidence,ranges,planningRanges};
