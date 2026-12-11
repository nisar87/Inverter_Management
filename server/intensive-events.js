'use strict';
// IL-05: conservative advisory opportunities from consecutive measured minute samples.
// These are material-change screening thresholds, not electrical limits or control rules.
// In particular battery-voltage decline does NOT imply state of charge, capacity or a fault.
const {createHash}=require('crypto');
const {OUTCOME_TYPES,validOutcome}=require('./intensive-outcomes');
const {TYPE:RECOVERY_TYPE,validRecovery}=require('./intensive-recovery');
const TYPES=['GRID_RETURN','GRID_LOSS','LOAD_STEP_UP','BATTERY_VOLTAGE_DECLINE','PV_DROP',RECOVERY_TYPE,...OUTCOME_TYPES];
const EVENT_AGE=5*60000;
const number=(v,lo=0,hi=150000)=>typeof v==='number'&&Number.isFinite(v)&&v>=lo&&v<=hi;
const mean=(rows,key)=>rows.every(r=>number(r[key]))?rows.reduce((n,r)=>n+r[key],0)/rows.length:null;
const round=v=>Math.round(v*1000)/1000;
function validEvent(e){
  return !!e && TYPES.includes(e.type) && typeof e.key==='string' && /^il:[a-f0-9]{56}$/.test(e.key) &&
    Number.isSafeInteger(e.atMs) && e.atMs>0 && number(e.before) && number(e.after) &&
    (e.type===RECOVERY_TYPE?validRecovery(e):
      e.beforeNetMinutes===undefined&&e.afterNetMinutes===undefined&&
      (OUTCOME_TYPES.includes(e.type)?validOutcome(e):e.expectedMinutes===undefined&&e.coveredMinutes===undefined&&e.upperKwh===undefined));
}
/** Caller supplies a freshly corroborated minute, the authenticated history and current equipment boundary.
 * Two before and two after samples must be consecutive, current generation and received near sample time.
 * The transition minute is the stable event identity; changing later evidence cannot create a second charge. */
function detectEvents({history,id,generation,now,qualifiedAt,fromMs,campaignId,equipmentEpoch}){
  const last=Math.floor(qualifiedAt/60000);
  const from=Math.max(1,Math.ceil(fromMs/60000),last-7);
  if(from>last||!history||history.reason()||!campaignId||!equipmentEpoch)return [];
  const rows=history.rowsInRange(from,last+1);
  const byMinute=new Map(rows.filter(r=>r.by===id&&r.generation===generation&&
    r.receivedAt<=now&&r.receivedAt>=r.sample.minute*60000&&r.receivedAt-r.sample.minute*60000<=120000)
    .map(r=>[r.sample.minute,r.sample]));
  const found=[];
  for(let at=from+2;at<=last-1;at++){
    const atMs=at*60000;
    if(now-atMs>EVENT_AGE||atMs>now)continue;
    const b=[byMinute.get(at-2),byMinute.get(at-1)],a=[byMinute.get(at),byMinute.get(at+1)];
    if([...b,...a].some(v=>!v))continue;
    function emit(type,before,after){
      const key='il:'+createHash('sha256').update(JSON.stringify([campaignId,equipmentEpoch,type,at])).digest('hex').slice(0,56);
      const event={key,type,atMs,before:round(before),after:round(after)};
      if(validEvent(event))found.push(event);
    }
    const gridBefore=mean(b,'acV'),gridAfter=mean(a,'acV');
    const absent=xs=>xs.every(r=>r.acV===0);
    const present=xs=>xs.every(r=>number(r.acV,80,5000));
    if(absent(b)&&present(a))emit('GRID_RETURN',gridBefore,gridAfter);
    else if(present(b)&&absent(a))emit('GRID_LOSS',gridBefore,gridAfter);
    const loadBefore=mean(b,'loadW'),loadAfter=mean(a,'loadW');
    if(loadBefore!==null&&loadAfter!==null&&loadAfter-loadBefore>=500&&loadAfter>=1.5*loadBefore && a[0].loadW-b[1].loadW>=500 && a[0].loadW>=1.5*b[1].loadW)
      emit('LOAD_STEP_UP',loadBefore,loadAfter);
    const battBefore=mean(b,'battV'),battAfter=mean(a,'battV');
    if(battBefore!==null&&battAfter!==null&&battAfter>0&&battBefore-battAfter>=Math.max(0.8,0.03*battBefore)&&
      b[1].battV-a[0].battV>=Math.max(0.8,0.03*b[1].battV)&&
      a.every(r=>number(r.dischargeA,0.1,500)))emit('BATTERY_VOLTAGE_DECLINE',battBefore,battAfter);
    const pvBefore=mean(b,'pvW'),pvAfter=mean(a,'pvW');
    if(pvBefore!==null&&pvAfter!==null&&pvBefore-pvAfter>=500&&pvAfter<=0.6*pvBefore&&b[1].pvW-a[0].pvW>=500&&a[0].pvW<=0.6*b[1].pvW)emit('PV_DROP',pvBefore,pvAfter);
  }
  return found.sort((a,b)=>TYPES.indexOf(a.type)-TYPES.indexOf(b.type)||b.atMs-a.atMs);
}
module.exports={detectEvents,validEvent,TYPES,EVENT_AGE};
