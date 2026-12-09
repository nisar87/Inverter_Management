'use strict';
// Live, conditional BASE-charge estimate from the current master, NOT a tariff
// engine, total payable, or permission to switch a physical meter. No new
// vendor calls, identifiers, private proof, free text or account registration.
const crypto=require('crypto');
const MAX_AGE=180000,HOLD=120000,MAX_UNITS=10000000,MAX_PAISA=100000000000;
const monoNow=()=>Number(process.hrtime.bigint()/1000000n);
const int=(v,a,b)=>Number.isSafeInteger(v)&&v>=a&&v<=b;
const stamp=v=>int(v,1e12,4e12);
const exact=(v,keys)=>v!==null&&typeof v==='object'&&!Array.isArray(v)&&
  Object.keys(v).length===keys.length&&keys.every(k=>Object.hasOwn(v,k));
const epoch=v=>typeof v==='string'&&/^[0-9a-f]{32}$/.test(v);
const selectionId=v=>typeof v==='string'&&/^sel-[0-9a-f]{32}$/.test(v);
const day=t=>new Date(t+5*3600000).toISOString().slice(0,10);
const copy=v=>JSON.parse(JSON.stringify(v));
const canon=v=>JSON.stringify(v,(k,x)=>x&&typeof x==='object'&&!Array.isArray(x)?
  Object.fromEntries(Object.keys(x).sort().map(key=>[key,x[key]])):x);
const date=v=>typeof v==='string'&&/^(20\d\d|2100)-\d\d-\d\d$/.test(v)&&
  Number.isFinite(Date.parse(v))&&new Date(Date.parse(v)).toISOString().slice(0,10)===v;

// Server-side check of the shared ledger, independent of local phone state.
// Latest by physical time, never arrival order. A tie, legacy current record,
// unknown selection, mismatching observation or multiple counter sources is
// deliberately unavailable. Revision stamp includes historical corrections.
function ledgerStamp(events,colRev){
  const latest=(old,p)=>!old||p.atMs>old.row.atMs?{row:p,tie:false}:
    p.atMs===old.row.atMs?{row:old.row,tie:true}:old;
  let sel=null,obs=null,source=null,fingerprint=null,legacySel=0,legacyObs=0;
  const bills=[null,null],anchors=[{},{}];
  for(const e of events){
    const p=e.payload;
    if(e.type==='meter.select')legacySel=Math.max(legacySel,e.at);
    if(e.type==='meter.observation')legacyObs=Math.max(legacyObs,p.atMs);
    if(e.type==='meter.row'){
      if(p.kind==='selection')sel=latest(sel,p);
      if(p.kind==='observation')obs=latest(obs,p);
      if(p.kind==='source'){
        if(p.meter!==-1||p.value!==0||typeof p.periodStart!=='string'||!/^[0-9a-f]{64}$/.test(p.periodStart)||
           (fingerprint!==null&&fingerprint!==p.periodStart))return null;
        fingerprint=p.periodStart;source=latest(source,p);
      }
      if((p.kind==='bill'||p.kind==='plan')&&int(p.meter,0,1))
        anchors[p.meter][p.kind]=latest(anchors[p.meter][p.kind],p);
    }
    if(e.type==='bill.record'){
      if(!int(p.meter,0,1)||!date(p.readingDate))return null;
      const old=bills[p.meter];
      if(!old||p.readingDate>old.readingDate||(p.readingDate===old.readingDate&&p.revision>old.revision))bills[p.meter]=p;
    }
  }
  if(!sel||!obs||!source||sel.tie||obs.tie||source.tie)return null;
  const s=sel.row,o=obs.row,src=source.row;
  if(!int(s.meter,0,1)||!selectionId(s.selectionId)||s.periodStart!==s.selectionId||
     s.generation!==0||s.value!==0||o.meter!==s.meter||o.selectionId!==s.selectionId||
     o.generation!==s.atMs||o.atMs<Math.max(s.atMs,src.atMs)||
     legacySel>=s.atMs||legacyObs>=o.atMs)return null;
  const bill=bills[s.meter],a=anchors[s.meter].bill,b=anchors[s.meter].plan;
  if(!bill||!a||!b||a.tie||b.tie||a.row.uncertainty!==0||b.row.uncertainty!==0||
     a.row.periodStart!==bill.readingDate||!date(b.row.periodStart))return null;
  const result={meter:s.meter,selectionId:s.selectionId,selectedAt:s.atMs,observedAt:o.atMs,
    sourceAt:src.atMs,billReading:bill.readingDate,billRevision:bill.revision,billSavedAt:bill.savedAt,
    billingAnchorAt:a.row.atMs,calendarAnchorAt:b.row.atMs,calendarStart:b.row.periodStart,
    meterRev:colRev.meter,selectionRev:colRev.meterSel,billRev:colRev.bill};
  if(!['selectedAt','observedAt','sourceAt','billSavedAt','billingAnchorAt','calendarAnchorAt'].every(k=>stamp(result[k]))||
     !['meterRev','selectionRev','billRev','billRevision'].every(k=>int(result[k],1,Number.MAX_SAFE_INTEGER)))return null;
  return Object.freeze(result);
}

function currentFence(registry,ledger,now){
  if(!registry?.ok||!epoch(registry.streamId)||!int(registry.rev,1,4096)||!ledger||
     !stamp(now)||!int(ledger.meter,0,1)||now-ledger.observedAt<0||now-ledger.observedAt>MAX_AGE)return null;
  const item=registry.meters[ledger.meter],b=item?.binding,p=item?.period,c=p?.change;
  if(!b||!p?.usable||!c||c.meter!==ledger.meter||c.accountEpoch!==b.accountEpoch||
     c.sourceEpoch!==b.sourceEpoch||c.previousReading!==ledger.billReading||c.startBillRevision!==ledger.billRevision||
     day(now)<c.previousReading||day(now)>=c.reading||ledger.calendarStart!==day(now).slice(0,7)+'-01')return null;
  const earliest=Math.max(b.confirmedAt,ledger.sourceAt,ledger.billSavedAt);
  if(ledger.billingAnchorAt<earliest||ledger.calendarAnchorAt<earliest||
     Math.max(ledger.billingAnchorAt,ledger.calendarAnchorAt,ledger.billSavedAt)>ledger.observedAt)return null;
  // No source hash or private local account proof is returned to callers.
  return {...ledger,streamId:registry.streamId,registryRev:registry.rev,accountEpoch:b.accountEpoch,
    sourceEpoch:b.sourceEpoch,bindingRev:b.rev,periodRev:p.rev,reading:c.reading,billingMonth:c.billingMonth,
    tariffVersion:c.tariffVersion,assumedClass:c.assumedClass};
}

const nullableMoney=v=>v===null||int(v,0,MAX_PAISA);
function validScenario(s){
  if(!exact(s,['unitsHundredths','energyChargePaisa','fixedChargePaisa','minimumMonthlyPaisa','modelledBasePaisa'])||
     !int(s.unitsHundredths,0,MAX_UNITS)||!int(s.energyChargePaisa,0,MAX_PAISA)||
     ![s.fixedChargePaisa,s.minimumMonthlyPaisa,s.modelledBasePaisa].every(nullableMoney))return false;
  // Structural consistency only. The tariff engine remains the sole source of
  // rates, fixed-charge rules and category qualification.
  if(s.unitsHundredths===0&&s.energyChargePaisa!==0)return false;
  return s.fixedChargePaisa===null?s.modelledBasePaisa===null:
    s.modelledBasePaisa===Math.max(s.energyChargePaisa+s.fixedChargePaisa,s.minimumMonthlyPaisa??0);
}
function validProjection(p){
  if(!exact(p,['usedHundredths','qualifiedDays','low','typical','high'])||
     !int(p.usedHundredths,0,MAX_UNITS)||!int(p.qualifiedDays,7,14)||
     ![p.low,p.typical,p.high].every(validScenario))return false;
  const a=[p.low,p.typical,p.high];
  return p.usedHundredths<=a[0].unitsHundredths&&a[0].unitsHundredths<=a[1].unitsHundredths&&
    a[1].unitsHundredths<=a[2].unitsHundredths&&
    a.every(s=>s.minimumMonthlyPaisa===a[0].minimumMonthlyPaisa)&&
    a.every((s,i)=>i===0||s.energyChargePaisa>=a[i-1].energyChargePaisa)&&
    a.every((s,i)=>i===0||s.modelledBasePaisa===null||a[i-1].modelledBasePaisa===null||
      s.modelledBasePaisa>=a[i-1].modelledBasePaisa);
}

class FinanceProjection{
  constructor({registry,ledger,authorityTag,now=Date.now,mono=monoNow}){
    Object.assign(this,{registry,ledger,authorityTag,now,mono});
    this.current=null;this.last=null;this.wallHigh=0;this.monoHigh=0;this.scopeTag=null;this.scopeId=null;
  }
  clock(){
    const now=this.now(),m=this.mono();
    if(!stamp(now)||!int(m,0,Number.MAX_SAFE_INTEGER)||now<this.wallHigh||m<this.monoHigh){
      this.current=null;return null;
    }
    this.wallHigh=now;this.monoHigh=m;return {now,m};
  }
  scopedFence(tag,now){
    if(this.scopeTag!==tag){
      this.scopeTag=tag;this.scopeId=crypto.randomBytes(16).toString('hex');
      this.current=null;this.last=null;
    }
    const f=currentFence(this.registry(),this.ledger(),now);
    return f?{...f,authorityEpoch:this.scopeId}:null;
  }
  fence(by,generation){
    const tag=this.authorityTag(by,generation);if(!tag)return {ok:false,reason:'not_controller'};
    const t=this.clock();if(!t)return {ok:false,reason:'invalid_clock'};
    return {ok:true,generation,fence:this.scopedFence(tag,t.now)};
  }
  publish(by,p){
    if(!exact(p,['generation','issuedAt','fence','projection'])||!int(p.generation,1,Number.MAX_SAFE_INTEGER)||
       !stamp(p.issuedAt)||(p.projection===null?p.fence!==null:(!p.fence||!validProjection(p.projection))))
      return {ok:false,reason:'invalid'};
    const tag=this.authorityTag(by,p.generation);if(!tag)return {ok:false,reason:'not_controller'};
    const t=this.clock();if(!t)return {ok:false,reason:'invalid_clock'};
    if(p.issuedAt>t.now||t.now-p.issuedAt>=HOLD)return {ok:false,reason:'expired'};
    const f=this.scopedFence(tag,t.now);
    if(p.projection!==null&&(!f||canon(p.fence)!==canon(f)||p.issuedAt<f.observedAt))
      return {ok:false,reason:'evidence_changed'};
    const content=canon(p);
    const last=this.last;
    if(last&&last.by===by&&last.generation===p.generation&&last.tag===tag){
      if(p.issuedAt<last.issuedAt)return {ok:false,reason:'older'};
      if(p.issuedAt===last.issuedAt)return last.content===content?{ok:true,duplicate:true}:{ok:false,reason:'conflict'};
    }
    if(p.projection!==null){
      this.current={by,generation:p.generation,tag,issuedAt:p.issuedAt,receivedAt:t.now,receivedMono:t.m,
        fence:copy(f),projection:copy(p.projection)};
    }else this.current=null;
    this.last={by,generation:p.generation,tag,issuedAt:p.issuedAt,content};
    return {ok:true,duplicate:false};
  }
  read(){
    const t=this.clock(),p=this.current;
    if(!t||!p)return {ok:true,snapshot:null};
    if(this.authorityTag(p.by,p.generation)!==p.tag){this.current=null;return {ok:true,snapshot:null};}
    const f=this.scopedFence(p.tag,t.now);
    const age=Math.max(t.now-p.issuedAt,p.receivedAt-p.issuedAt+t.m-p.receivedMono);
    if(!f||canon(f)!==canon(p.fence)||!int(age,0,HOLD-1)||
       age+p.issuedAt-p.fence.observedAt>MAX_AGE){
      this.current=null;return {ok:true,snapshot:null};
    }
    return {ok:true,snapshot:{schema:1,generation:p.generation,issuedAt:p.issuedAt,ageMs:age,
      model:'CONDITIONAL_BASE_ONLY',currency:'PKR',fence:copy(p.fence),projection:copy(p.projection)}};
  }
}
module.exports={FinanceProjection,ledgerStamp,currentFence,validProjection};
