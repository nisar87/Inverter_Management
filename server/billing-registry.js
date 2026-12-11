'use strict';
// Explicit owner-reviewed billing evidence, NOT the tariff engine and NOT a
// meter selection or switching command. One private journal per installation.
// Account/source epochs are random opaque identifiers; no bill identifiers,
// names, photos, credentials or tariff amounts are accepted here.
const fs=require('fs'),path=require('path'),crypto=require('crypto');
const {acquireLock,loadAndRepair,appendDurable}=require('./journal');
const MAX_EVENTS=4096, MAX_BYTES=8*1024*1024, DAY=86400000;
const epoch=v=>typeof v==='string'&&/^[a-f0-9]{32}$/.test(v);
const op=v=>typeof v==='string'&&/^[A-Za-z0-9_-]{8,64}$/.test(v);
const integer=(v,a,b)=>Number.isSafeInteger(v)&&v>=a&&v<=b;
const meter=v=>integer(v,0,1);
const time=v=>integer(v,1e12,4e12);
const exact=(v,keys)=>v!==null&&typeof v==='object'&&!Array.isArray(v)&&
  Object.keys(v).length===keys.length&&keys.every(k=>Object.hasOwn(v,k));
const canon=v=>JSON.stringify(v,(k,x)=>x&&typeof x==='object'&&!Array.isArray(x)?
  Object.fromEntries(Object.keys(x).sort().map(key=>[key,x[key]])):x);
const digest=v=>crypto.createHash('sha256').update(canon(v)).digest('hex');
const clone=v=>JSON.parse(JSON.stringify(v));
const date=v=>{
  if(typeof v!=='string'||!/^20\d\d-\d\d-\d\d$|^2100-\d\d-\d\d$/.test(v))return false;
  const n=Date.parse(v+'T00:00:00Z');
  return Number.isFinite(n)&&new Date(n).toISOString().slice(0,10)===v;
};
const digest64=v=>typeof v==='string'&&/^[a-f0-9]{64}$/.test(v);
const month=v=>typeof v==='string'&&/^(20\d\d|2100)-(0[1-9]|1[0-2])$/.test(v);
const localDate=t=>new Date(t+5*3600000).toISOString().slice(0,10);
const lengthOK=(a,b)=>date(a)&&date(b)&&
  [28,29,30,31].includes((Date.parse(b)-Date.parse(a))/DAY);
const rev=v=>integer(v,1,100000);
const tariff=v=>typeof v==='string'&&/^[A-Za-z0-9_.-]{1,64}$/.test(v);
function shape(c){
  if(!c||!meter(c.meter)||!epoch(c.accountEpoch))return false;
  switch(c.kind){
    // accountDigest (CP1-07): an opaque salted digest of the account's printed identifiers, so any later controller can tell whether a
    // bill belongs to the bound account without the identifiers or another phone's private table. Optional only for older journals.
    case 'bind':return (exact(c,['kind','meter','accountEpoch','sourceEpoch','physicalAssociationConfirmed'])||
        exact(c,['kind','meter','accountEpoch','sourceEpoch','physicalAssociationConfirmed','accountDigest'])&&digest64(c.accountDigest))&&
      epoch(c.sourceEpoch)&&c.physicalAssociationConfirmed===true;
    // Attaches the digest to a binding recorded before digests existed; only the phone that holds the identity can produce it.
    case 'identify':return exact(c,['kind','meter','accountEpoch','accountDigest'])&&digest64(c.accountDigest);
    // An explicit account or meter replacement: the exact predecessor binding ends and a new account epoch begins. Never inferred.
    case 'replace':return exact(c,['kind','meter','accountEpoch','predecessorEpoch','sourceEpoch','accountDigest','physicalAssociationConfirmed'])&&
      epoch(c.predecessorEpoch)&&epoch(c.sourceEpoch)&&digest64(c.accountDigest)&&c.physicalAssociationConfirmed===true;
    case 'unbind':case 'clear-period':return exact(c,['kind','meter','accountEpoch']);
    case 'period':return exact(c,['kind','meter','accountEpoch','sourceEpoch','billingMonth',
      'previousReading','reading','startBillRevision','normalMonthlyTreatmentConfirmed',
      'a1NonTouPostpaidConfirmed','sanctionedLoadHundredthsKw','singlePhase','assumedClass','tariffVersion'])&&
      epoch(c.sourceEpoch)&&month(c.billingMonth)&&lengthOK(c.previousReading,c.reading)&&rev(c.startBillRevision)&&
      c.normalMonthlyTreatmentConfirmed===true&&c.a1NonTouPostpaidConfirmed===true&&
      (c.sanctionedLoadHundredthsKw===null||integer(c.sanctionedLoadHundredthsKw,1,499))&&
      (c.singlePhase===null||typeof c.singlePhase==='boolean')&&
      ['LIFELINE','PROTECTED','UNPROTECTED'].includes(c.assumedClass)&&tariff(c.tariffVersion);
    case 'month':return exact(c,['kind','meter','accountEpoch','sourceEpoch','billingMonth',
      'previousReading','reading','startBillRevision','billRevision','normalMonthlyTreatmentConfirmed'])&&
      epoch(c.sourceEpoch)&&month(c.billingMonth)&&lengthOK(c.previousReading,c.reading)&&
      rev(c.startBillRevision)&&rev(c.billRevision)&&c.normalMonthlyTreatmentConfirmed===true;
    default:return false;
  }
}
class BillingRegistry{
  constructor({file,streamId,isController,lookupBill,now=Date.now,maxEvents=MAX_EVENTS}){
    if(typeof file!=='string'||!file||!epoch(streamId)||typeof isController!=='function'||
      typeof lookupBill!=='function'||!integer(maxEvents,1,MAX_EVENTS))throw Error('Invalid billing registry configuration');
    Object.assign(this,{file,streamId,isController,lookupBill,now,maxEvents});
    this.rev=0;this.bytes=0;this.lastAt=0;this.wallHighWater=0;this.slots=[null,null];this.used=new Set();this.ops=new Map();
    this.fault=null;this.lock=acquireLock(file);
    try{
      if(fs.existsSync(file)&&fs.statSync(file).size>MAX_BYTES){this.fault='billing_corrupt';return;}
      const l=loadAndRepair(file);
      if(l.corrupt){this.fault='billing_corrupt';return;}
      if(!l.events.length){
        appendDurable(file,{type:'billing-registry-v1',streamId});
        const fd=fs.openSync(path.dirname(file),'r');try{fs.fsyncSync(fd);}finally{fs.closeSync(fd);}
      }else{
        const h=l.events[0];
        if(!exact(h,['type','streamId'])||h.type!=='billing-registry-v1'||h.streamId!==streamId){
          this.fault='billing_stream_changed';return;
        }
        for(const e of l.events.slice(1)){
          if(!this.replay(e)){this.fault='billing_corrupt';return;}
        }
      }
      this.bytes=fs.statSync(file).size;
      if(this.bytes>MAX_BYTES||this.rev>maxEvents)this.fault='billing_corrupt';
    }catch(_){this.fault='billing_fault';}
  }
  close(){if(this.lock){this.lock.release();this.lock=null;}}
  reason(){return this.lock?this.fault:'billing_closed';}
  transition(c,at,live=false){
    const s=this.slots[c.meter];
    const other=this.slots[1-c.meter];
    if(c.kind==='bind'||c.kind==='replace'){
      // Replacement/reassociation is an explicit new epoch, never a silent
      // migration of old bills or an alias for the other physical meter.
      if(this.used.has(c.accountEpoch))return 'account_epoch_used';
      if(other&&other.binding.sourceEpoch!==c.sourceEpoch)return 'source_epoch_mismatch';
      // CP1-07 (new writes only; older journals replay as recorded): a bound slot is never re-bound, the same account never
      // occupies both slots, and a replacement names the exact binding it ends.
      if(live&&c.kind==='bind'&&s)return 'slot_bound';
      if(c.kind==='replace'&&(!s||s.binding.accountEpoch!==c.predecessorEpoch))return 'predecessor_mismatch';
      if(live&&c.accountDigest&&other&&other.binding.accountDigest===c.accountDigest)return 'account_bound_elsewhere';
      return null;
    }
    if(c.kind==='identify'){
      if(!s||s.binding.accountEpoch!==c.accountEpoch)return 'account_changed';
      if(s.binding.accountDigest)return s.binding.accountDigest===c.accountDigest?'already_identified':'account_conflict';
      if(other&&other.binding.accountDigest===c.accountDigest)return 'account_bound_elsewhere';
      return null;
    }
    if(!s||s.binding.accountEpoch!==c.accountEpoch)return 'account_changed';
    if(c.kind==='unbind'||c.kind==='clear-period')return null;
    if(s.binding.sourceEpoch!==c.sourceEpoch)return 'source_epoch_mismatch';
    const today=localDate(at);
    if(c.kind==='period'){
      if(c.previousReading>today||c.reading<=today)return 'period_not_current';
    }else{
      if(c.reading>today||c.billingMonth>today.slice(0,7))return 'month_not_complete';
      // One reading can attest only one explicit billing month within an
      // account. Corrections to a month require the same actual reading date.
      const prior=s.months.get(c.billingMonth);
      if(prior&&prior.change.reading!==c.reading)return 'month_conflict';
      for(const [m,v] of s.months)if(m!==c.billingMonth&&v.change.reading===c.reading)return 'month_conflict';
    }
    return null;
  }
  /** FINAL-05: the account epoch bound to [meter] now, or null. */
  accountOf(meter){const s=this.slots[meter];return s?s.binding.accountEpoch:null;}
  bill(c,reading,revision){
    const b=this.lookupBill(c.meter,reading,c.accountEpoch);
    return b&&b.revision===revision&&integer(b.units,0,10000000)?b:null;
  }
  references(c){
    if(c.kind!=='period'&&c.kind!=='month')return true;
    if(!this.bill(c,c.previousReading,c.startBillRevision))return false;
    return c.kind==='period'||!!this.bill(c,c.reading,c.billRevision);
  }
  replay(e){
    if(!exact(e,['type','rev','by','generation','at','opId','change','digest'])||e.type!=='billing-change-v1'||
      e.rev!==this.rev+1||!op(e.by)||!integer(e.generation,1,Number.MAX_SAFE_INTEGER)||!time(e.at)||e.at<this.lastAt||
      !op(e.opId)||this.ops.has(e.opId)||!shape(e.change)||this.transition(e.change,e.at))return false;
    const {digest:hash,...content}=e;
    if(hash!==digest(content)||e.rev>this.maxEvents)return false;
    const c=clone(e.change);
    if(c.kind==='bind'||c.kind==='replace'){
      this.used.add(c.accountEpoch);
      this.slots[c.meter]={binding:{accountEpoch:c.accountEpoch,sourceEpoch:c.sourceEpoch,confirmedAt:e.at,rev:e.rev,
        ...(c.accountDigest?{accountDigest:c.accountDigest}:{})},period:null,months:new Map()};
    }else if(c.kind==='identify'){
      this.slots[c.meter].binding={...this.slots[c.meter].binding,accountDigest:c.accountDigest};
    }else if(c.kind==='unbind')this.slots[c.meter]=null;
    else if(c.kind==='clear-period')this.slots[c.meter].period=null;
    else if(c.kind==='period')this.slots[c.meter].period={change:c,confirmedAt:e.at,rev:e.rev};
    else this.slots[c.meter].months.set(c.billingMonth,{change:c,confirmedAt:e.at,rev:e.rev});
    this.rev=e.rev;this.lastAt=e.at;this.wallHighWater=Math.max(this.wallHighWater,e.at);
    this.ops.set(e.opId,{rev:e.rev,by:e.by,generation:e.generation,change:canon(c)});
    return true;
  }
  checkedNow(){
    const t=this.now();
    if(!time(t)||t<this.wallHighWater)return null;
    this.wallHighWater=t;return t;
  }
  write(by,p){
    const reason=this.reason();if(reason)return {ok:false,reason};
    if(!exact(p,['streamId','generation','expectedRev','opId','change'])||!epoch(p.streamId)||
      !integer(p.generation,1,Number.MAX_SAFE_INTEGER)||!integer(p.expectedRev,0,this.maxEvents)||
      !op(p.opId)||!shape(p.change))return {ok:false,reason:'invalid'};
    if(!this.isController(by,p.generation))return {ok:false,reason:'not_controller'};
    if(p.streamId!==this.streamId)return {ok:false,reason:'billing_stream_changed'};
    const prior=this.ops.get(p.opId);
    if(prior)return prior.by===by&&prior.generation===p.generation&&prior.rev===p.expectedRev+1&&
      prior.change===canon(p.change)?{ok:true,rev:prior.rev,duplicate:true}:{ok:false,reason:'op_conflict'};
    if(p.expectedRev!==this.rev)return {ok:false,reason:'billing_revision_changed'};
    const at=this.checkedNow();if(at===null)return {ok:false,reason:'invalid_clock'};
    const bad=this.transition(p.change,at,true);if(bad)return {ok:false,reason:bad};
    if(!this.references(p.change))return {ok:false,reason:'bill_reference_changed'};
    const content={type:'billing-change-v1',rev:this.rev+1,by,generation:p.generation,at,opId:p.opId,change:clone(p.change)};
    const e={...content,digest:digest(content)};
    const size=Buffer.byteLength(JSON.stringify(e)+'\n');
    if(this.rev>=this.maxEvents||this.bytes+size>MAX_BYTES)return {ok:false,reason:'billing_full'};
    try{appendDurable(this.file,e);}
    catch(_){this.fault='billing_fault';return {ok:false,reason:this.fault};}
    if(!this.replay(e)){this.fault='billing_fault';return {ok:false,reason:this.fault};}
    this.bytes+=size;
    return {ok:true,rev:this.rev,duplicate:false};
  }
  read(){
    const reason=this.reason();if(reason)return {ok:false,reason};
    const now=this.checkedNow();if(now===null)return {ok:false,reason:'invalid_clock'};
    const today=localDate(now);
    return {ok:true,schema:1,streamId:this.streamId,rev:this.rev,meters:this.slots.map((s,m)=>{
      if(!s)return {meter:m,binding:null,period:null,months:[]};
      // A corrected bill or expired window cannot remain live merely because
      // the stored attestation was accepted earlier. No inferred replacement.
      const p=s.period;
      const period=p?{...p,usable:p.change.previousReading<=today&&today<p.change.reading&&this.references(p.change)}:null;
      const months=[...s.months.values()].sort((a,b)=>b.change.billingMonth.localeCompare(a.change.billingMonth)).slice(0,36)
        .map(v=>({...v,units:this.references(v.change)?this.bill(v.change,v.change.reading,v.change.billRevision).units:null}));
      return clone({meter:m,binding:s.binding,period,months});
    })};
  }
}
module.exports={BillingRegistry,shape};
