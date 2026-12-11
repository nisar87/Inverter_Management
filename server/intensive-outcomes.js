'use strict';
// Prospective planning comparisons, not estimates of executed strategy success.
// The retained server acceptance event must precede the measured interval and
// carry the server-recorded controller generation. SharedLog preserves the first
// prospective plan through compaction until its comparison windows have expired.
const {createHash}=require('crypto');
const MIN=60000, DAY=86400000, ZONE=5*3600000;
const OUTCOME_AGE=3*3600000, MAX_SAMPLE_W=150000;
const TYPES=['NIGHT_DEMAND_OVERRUN','SOLAR_FORECAST_SHORTFALL'];
const num=(v,lo,hi)=>typeof v==='number'&&Number.isFinite(v)&&v>=lo&&v<=hi;
const minute=t=>Number.isSafeInteger(t)&&t>0&&t%MIN===0;
const round=v=>Math.round(v*1000)/1000;
function readJson(s){try{return typeof s==='string'?JSON.parse(s):null;}catch(_){return null;}}
function nextDay(t){return Math.floor((t+ZONE)/DAY)*DAY-ZONE+DAY;}
/** Extract only a prospective, original server-accepted plan.
 * A legacy event lacking a server-stamped generation is not proof of the writer's
 * authority at issuance. Do not promote a local assertion to trusted provenance. */
function prospectiveRecord(e){
  if(e?.type!=='knowledge.row'||e.payload?.table!=='experience_episode'||
    !Number.isSafeInteger(e.gen)||e.gen<1||typeof e.by!=='string')return null;
  const r=e.payload.row;
  if(!r||typeof r.installation!=='string'||!r.installation||r.kind!=='NIGHT_PLAN'||
    r.outcomeStatus!=='PENDING'||r.outcome!=null||r.decisionStatus!=='SIMULATED'||
    r.authority!=='controller@'+e.gen||!minute(r.startedAt)||!minute(r.endedAt)||
    r.endedAt-r.startedAt<60*MIN||r.endedAt-r.startedAt>18*3600000||
    !Number.isSafeInteger(r.createdAt)||!Number.isSafeInteger(e.at)||
    r.createdAt>e.at||e.at>r.startedAt||r.createdAt<r.startedAt-60*MIN||
    r.episodeKey!==r.installation+'|NIGHT_PLAN|'+r.startedAt/MIN||
    e.payload.key!==r.episodeKey)return null;
  const equipment=readJson(r.equipment),s=readJson(r.situation);
  if(!equipment||typeof equipment.inverter!=='string'||!equipment.inverter||
    !s||!Number.isSafeInteger(s.atMs)||s.atMs>r.createdAt||r.createdAt-s.atMs>120000)return null;
  // Preserve the original even when its forecast is missing; a later revision
  // is not an original issuance. Retain through the following local day's
  // comparison window. No new journal schema or synthetic issuance timestamp.
  const day=nextDay(s.atMs),solarTo=nextDay(e.at)===day?day+DAY:0;
  return {key:r.episodeKey,event:e,installation:r.installation,inverter:equipment.inverter,
    from:r.startedAt,to:r.endedAt,nightHighKwh:s.nightHighKwh,
    solarFrom:solarTo?day:0,solarTo,harvestLowKwh:s.harvestLowKwh,
    retainUntil:Math.max(r.endedAt,solarTo)+OUTCOME_AGE};
}
function firstProspectiveRecords(events){
  const first=new Map();
  for(const e of events??[]){
    const p=prospectiveRecord(e);
    if(p&&!first.has(p.key))first.set(p.key,p);
  }
  return first;
}
function predictionWindows({shared,installation,id,generation,fromMs,now}){
  if(!shared||shared.corrupt||shared.fault||!installation)return [];
  const inverter=shared.equipment?.get('inverter')?.epochId;
  if(!inverter)return [];
  const candidates=new Map();
  const originals=shared.prospectivePlans??firstProspectiveRecords(shared.events);
  for(const p of originals.values()){
    const e=p.event;
    if(p.installation!==installation||p.inverter!==inverter||e.by!==id||e.gen!==generation||
      p.from<fromMs||e.at<fromMs||e.at>now||now>p.retainUntil)continue;
    function add(type,from,to,predicted,limit){
      if(from<fromMs||e.at>from||to>now||now-to>OUTCOME_AGE||!num(predicted,0.5,limit))return;
      const key=type+'|'+from+'|'+to;
      if(!candidates.has(key))candidates.set(key,{type,from,to,predicted});
    }
    // Raw learned band, not adjusted plan demand or executed strategy results.
    add(TYPES[0],p.from,p.to,p.nightHighKwh,100);
    if(p.solarTo)add(TYPES[1],p.solarFrom,p.solarTo,p.harvestLowKwh,200);
  }
  return [...candidates.values()];
}
/** Integrate adjacent accepted minute endpoints; no interpolation across gaps.
 * For a shortfall, include an intentionally generous upper sensitivity bound
 * for missing intervals using the typed history's maximum admitted sample.
 * This is not a physical guarantee of continuous power between samples. */
function measuredWindow({history,id,generation,now,from,to,field}){
  if(!history||history.reason()||!minute(from)||!minute(to)||to<=from)return null;
  const start=from/MIN,end=to/MIN,expected=end-start;
  if(expected>1440)return null;
  const values=new Map(),duplicates=new Set();
  // A full 24-hour integral needs 1,441 endpoints. The history query is
  // intentionally bounded at 1,440 keys, so fetch the final endpoint separately.
  for(const row of [...history.rowsInRange(start,end),...history.rowsInRange(end,end+1)]){
    const s=row.sample;
    if(row.by!==id||row.generation!==generation||!Number.isSafeInteger(row.receivedAt)||
      row.receivedAt>now||row.receivedAt<s.minute*MIN||row.receivedAt-s.minute*MIN>120000||
      !Number.isSafeInteger(s.minute)||s.minute<start||s.minute>end||!num(s[field],0,MAX_SAMPLE_W))continue;
    if(values.has(s.minute))duplicates.add(s.minute);
    values.set(s.minute,s[field]);
  }
  for(const m of duplicates)values.delete(m);
  let covered=0,sum=0,run=0,largest=0;
  for(let m=start;m<end;m++){
    if(values.has(m)&&values.has(m+1)){
      covered++;sum+=(values.get(m)+values.get(m+1))/2;run=0;
    }else{largest=Math.max(largest,++run);}
  }
  if(!covered)return null;
  const sampleKwh=sum/60000;
  return {expected,covered,largest,sampleKwh,upperKwh:sampleKwh+(expected-covered)*MAX_SAMPLE_W/60000};
}
function detectOutcomes(ctx){
  const {campaignId,equipmentEpoch,qualifiedAt,now}=ctx;
  if(!campaignId||!equipmentEpoch||!Number.isSafeInteger(qualifiedAt)||qualifiedAt>now||now-qualifiedAt>120000)return [];
  const found=[];
  for(const w of predictionWindows(ctx)){
    // Require the final endpoint to be no later than the current corroborated minute.
    if(w.to>qualifiedAt)continue;
    const night=w.type===TYPES[0];
    const m=measuredWindow({...ctx,...w,field:night?'loadW':'pvW'});
    if(!m)continue;
    // A missing interval cannot make a positive demand overrun larger.
    // Solar shortfall is much more conservative: even the bounded missing
    // sample energy must remain materially below the issued estimate.
    const qualifies=night?m.covered/m.expected>=0.9&&m.sampleKwh>=1.25*w.predicted&&m.sampleKwh-w.predicted>=0.5:
      m.covered/m.expected>=0.99&&m.largest<=5&&m.upperKwh<=0.75*w.predicted&&w.predicted-m.upperKwh>=0.5;
    if(!qualifies)continue;
    const key='il:'+createHash('sha256').update(JSON.stringify([campaignId,equipmentEpoch,w.type,w.from,w.to])).digest('hex').slice(0,56);
    found.push({key,type:w.type,atMs:w.to,before:round(w.predicted),after:round(m.sampleKwh),
      expectedMinutes:m.expected,coveredMinutes:m.covered,upperKwh:round(m.upperKwh)});
  }
  return found.sort((a,b)=>TYPES.indexOf(a.type)-TYPES.indexOf(b.type)||b.atMs-a.atMs);
}
function validOutcome(e){
  if(!TYPES.includes(e?.type)||!Number.isSafeInteger(e.expectedMinutes)||e.expectedMinutes<60||e.expectedMinutes>1440||
    !Number.isSafeInteger(e.coveredMinutes)||e.coveredMinutes<1||e.coveredMinutes>e.expectedMinutes||
    !num(e.before,0.5,e.type===TYPES[0]?100:200)||!num(e.after,0,3600)||
    !num(e.upperKwh,e.after,3600))return false;
  if(Math.abs(e.upperKwh-e.after-(e.expectedMinutes-e.coveredMinutes)*MAX_SAMPLE_W/60000)>0.002)return false;
  return e.type===TYPES[0]?e.coveredMinutes/e.expectedMinutes>=0.9&&e.after+0.001>=1.25*e.before&&e.after-e.before+0.001>=0.5:
    e.expectedMinutes===1440&&e.coveredMinutes/e.expectedMinutes>=0.99&&e.upperKwh<=0.75*e.before+0.001&&e.before-e.upperKwh+0.001>=0.5;
}
module.exports={detectOutcomes,measuredWindow,predictionWindows,prospectiveRecord,firstProspectiveRecords,validOutcome,OUTCOME_AGE,OUTCOME_TYPES:TYPES};
