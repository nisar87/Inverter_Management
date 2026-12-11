'use strict';
// IL-05: a measured post-return observation, not a claim of a battery/charger
// fault or an instruction to change charging. The same grid return may create
// one immediate GRID_RETURN event and, later, at most one qualified follow-up.
const {createHash}=require('crypto');
const MIN=60000, WINDOW=30, MAX_AGE=30*MIN;
const TYPE='GRID_RETURN_CONTINUED_DISCHARGE';
const number=(v,lo,hi)=>typeof v==='number'&&Number.isFinite(v)&&v>=lo&&v<=hi;
const round=v=>Math.round(v*1000)/1000;
function validRecovery(e){
  return e?.type===TYPE&&number(e.before,1,500)&&number(e.after,1,500)&&
    Number.isSafeInteger(e.beforeNetMinutes)&&e.beforeNetMinutes>=24&&e.beforeNetMinutes<=WINDOW&&
    Number.isSafeInteger(e.afterNetMinutes)&&e.afterNetMinutes>=24&&e.afterNetMinutes<=WINDOW&&
    e.expectedMinutes===undefined&&e.coveredMinutes===undefined&&e.upperKwh===undefined;
}
function detectRecovery({history,id,generation,now,qualifiedAt,fromMs,campaignId,equipmentEpoch}){
  if(!history||history.reason()||!campaignId||!equipmentEpoch||!Number.isSafeInteger(qualifiedAt)||
    !Number.isSafeInteger(now)||!Number.isSafeInteger(fromMs)||qualifiedAt>now||now-qualifiedAt>120000)return [];
  const last=Math.floor(qualifiedAt/MIN);
  // Last 30 outage samples + first 30 post-return samples + opportunity lifetime.
  const first=Math.max(1,Math.ceil(fromMs/MIN),last-(2*WINDOW+MAX_AGE/MIN-1));
  if(last-first+1<2*WINDOW)return [];
  const byMinute=new Map(),duplicates=new Set();
  for(const row of history.rowsInRange(first,last+1)){
    const s=row.sample;
    if(!s||!Number.isSafeInteger(s.minute)||s.minute<first||s.minute>last||row.by!==id||
      row.generation!==generation||!Number.isSafeInteger(row.receivedAt)||row.receivedAt>now||
      row.receivedAt<s.minute*MIN||row.receivedAt-s.minute*MIN>120000)continue;
    if(byMinute.has(s.minute))duplicates.add(s.minute);
    byMinute.set(s.minute,s);
  }
  for(const minute of duplicates)byMinute.delete(minute);
  function sampleWindow(start,present){
    let total=0,count=0;
    for(let m=start;m<start+WINDOW;m++){
      const s=byMinute.get(m);
      if(!s||(present?!number(s.acV,80,5000):s.acV!==0)||
        !number(s.chargeA,0,500)||!number(s.dischargeA,0,500))return null;
      const net=s.dischargeA-s.chargeA;
      total+=net;if(net>=1)count++;
    }
    // The screening criterion is deliberately descriptive and conservative:
    // at least 24/30 observed minutes and mean net discharge of at least 1 A.
    // No setting, voltage cutoff or capacity/health conclusion is implied.
    if(count<24||total/WINDOW<1)return null;
    return {mean:round(total/WINDOW),count};
  }
  const found=[];
  for(let at=first+WINDOW;at+WINDOW-1<=last;at++){
    const completedAt=(at+WINDOW-1)*MIN;
    if(now-completedAt>MAX_AGE)continue;
    const b=sampleWindow(at-WINDOW,false),a=sampleWindow(at,true);
    if(!b||!a)continue;
    const key='il:'+createHash('sha256').update(JSON.stringify([campaignId,equipmentEpoch,TYPE,at])).digest('hex').slice(0,56);
    const e={type:TYPE,key,atMs:completedAt,before:b.mean,after:a.mean,beforeNetMinutes:b.count,afterNetMinutes:a.count};
    if(validRecovery(e))found.push(e);
  }
  return found.sort((a,b)=>b.atMs-a.atMs);
}
module.exports={TYPE,MAX_AGE,validRecovery,detectRecovery};
