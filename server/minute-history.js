'use strict';
// One installation's immutable, typed minute evidence. This is separate from
// the small shared event journal: backfill does not increase its cursor or
// compact away meter decisions. No credentials or vendor requests here.
const fs=require('fs');
const path=require('path');
const crypto=require('crypto');
const {acquireLock,loadAndRepair,appendDurable}=require('./journal');
const DAY=86400000, MAX_BACKFILL_MS=120*DAY, MAX_BATCH=60, MAX_PAGE=120;
const MAX_ROWS=200000, MAX_BYTES=96*1024*1024;
const ID=/^[A-Za-z0-9_-]{8,64}$/;
const STREAM=/^[a-f0-9]{32}$/;
const obj=v=>v!==null && typeof v==='object' && !Array.isArray(v);
const exact=(v,keys)=>obj(v) && Object.keys(v).length===keys.length && keys.every(k=>Object.prototype.hasOwnProperty.call(v,k));
const integer=(v,lo,hi)=>Number.isSafeInteger(v)&&v>=lo&&v<=hi;
const number=(v,lo,hi)=>typeof v==='number'&&Number.isFinite(v)&&v>=lo&&v<=hi;
const stamp=v=>integer(v,1,4000000000000);
const cleanText=v=>v===null || (typeof v==='string'&&v.length<=100&&!/[\u0000-\u001f\u007f]/.test(v));
const ranges={
  acV:[0,5000],acHz:[0,200],outV:[0,5000],loadVA:[0,150000],loadW:[0,150000],loadPct:[0,100],
  battV:[0.000001,500],chargeA:[0,500],dischargeA:[0,500],reportedSoc:[0,100],pvV:[0,5000],pvW:[0,150000]
};
const fields=['minute',...Object.keys(ranges),'temps','mode','faultCode'];
function validSample(s){
  return exact(s,fields)&&integer(s.minute,1,66666666)&&
    Object.entries(ranges).every(([k,r])=>s[k]===null||number(s[k],...r))&&
    (s.temps===null||(Array.isArray(s.temps)&&s.temps.length>=1&&s.temps.length<=8&&s.temps.every(t=>number(t,-40,125))))&&
    cleanText(s.mode)&&cleanText(s.faultCode)&&
    (Object.keys(ranges).some(k=>s[k]!==null)||s.temps!==null);
}
const normalize=s=>Object.fromEntries(fields.map(k=>[k,s[k]]));
const canonical=s=>JSON.stringify(normalize(s));
const digest=v=>crypto.createHash('sha256').update(JSON.stringify(v)).digest('hex');

class MinuteHistory {
  constructor({file, now=Date.now, isController, maxRows=MAX_ROWS,maxBytes=MAX_BYTES}){
    if(typeof file!=='string'||!file||typeof isController!=='function'||
       !integer(maxRows,1,MAX_ROWS)||!integer(maxBytes,1024,MAX_BYTES))throw Error('Invalid history configuration');
    Object.assign(this,{file,now,isController,maxRows,maxBytes});
    this.rows=[];this.byMinute=new Map();this.rowByMinute=new Map();this.streamId=null;this.corrupt=false;this.fault=false;this.bytes=0;
    this.lock=acquireLock(file);
    try{
      if(fs.existsSync(file)&&fs.statSync(file).size>maxBytes){this.corrupt=true;return;}
      const loaded=loadAndRepair(file);
      if(loaded.corrupt){this.corrupt=true;return;}
      if(!loaded.events.length){
        const id=crypto.randomBytes(16).toString('hex');
        appendDurable(file,{type:'history-header-v1',streamId:id});
        // Persist the initial directory entry too.
        const fd=fs.openSync(path.dirname(file),'r');try{fs.fsyncSync(fd);}finally{fs.closeSync(fd);}
        this.streamId=id;
      }else{
        const h=loaded.events[0];
        if(!exact(h,['type','streamId'])||h.type!=='history-header-v1'||typeof h.streamId!=='string'||!STREAM.test(h.streamId)){
          this.corrupt=true;return;
        }
        this.streamId=h.streamId;
        for(const e of loaded.events.slice(1)){
          if(!this.replay(e)){this.corrupt=true;return;}
        }
      }
      this.bytes=fs.statSync(file).size;
      if(this.bytes>maxBytes||this.rows.length>maxRows)this.corrupt=true;
    }catch(_){this.fault=true;}
  }
  close(){if(this.lock){this.lock.release();this.lock=null;}}
  reason(){return !this.lock?'history_closed':this.corrupt?'history_corrupt':this.fault?'history_fault':null;}
  replay(e){
    if(!exact(e,['type','firstRev','by','generation','receivedAt','samples','digest'])||
       e.type!=='minute-batch-v1'||e.firstRev!==this.rows.length+1||
       typeof e.by!=='string'||!ID.test(e.by)||!integer(e.generation,1,Number.MAX_SAFE_INTEGER)||
       !stamp(e.receivedAt)||!Array.isArray(e.samples)||e.samples.length<1||e.samples.length>MAX_BATCH||
       this.rows.length+e.samples.length>this.maxRows)return false;
    const content={type:e.type,firstRev:e.firstRev,by:e.by,generation:e.generation,receivedAt:e.receivedAt,samples:e.samples};
    if(e.digest!==digest(content))return false;
    let previous=0;
    for(const s of e.samples){
      if(!validSample(s)||s.minute<=previous||this.byMinute.has(s.minute)||
         s.minute>Math.floor(e.receivedAt/60000))return false;
      previous=s.minute;
    }
    for(const s of e.samples){
      const sample=normalize(s);
      const row={rev:this.rows.length+1,by:e.by,generation:e.generation,receivedAt:e.receivedAt,sample};
      this.rows.push(row);this.byMinute.set(sample.minute,canonical(sample));this.rowByMinute.set(sample.minute,row);
    }
    return true;
  }
  append(deviceId,p){
    const reason=this.reason();if(reason)return {ok:false,reason};
    if(!exact(p,['streamId','generation','samples'])||typeof p.streamId!=='string'||
       !STREAM.test(p.streamId)||!integer(p.generation,1,Number.MAX_SAFE_INTEGER)||
       !Array.isArray(p.samples)||p.samples.length<1||p.samples.length>MAX_BATCH)return {ok:false,reason:'invalid'};
    if(!this.isController(deviceId,p.generation))return {ok:false,reason:'not_controller'};
    if(p.streamId!==this.streamId)return {ok:false,reason:'history_stream_changed'};
    const receivedAt=this.now();
    if(!stamp(receivedAt))return {ok:false,reason:'invalid_clock'};
    const fresh=[];let previous=0,duplicates=0;
    // Validate the WHOLE batch before the durable append. No partial acceptance.
    for(const s of p.samples){
      if(!validSample(s)||s.minute<=previous||s.minute>Math.floor(receivedAt/60000))return {ok:false,reason:'invalid'};
      previous=s.minute;
      const old=this.byMinute.get(s.minute);
      if(old!==undefined){
        if(old!==canonical(s))return {ok:false,reason:'minute_conflict',minute:s.minute};
        duplicates++;continue;
      }
      if(s.minute<Math.floor((receivedAt-MAX_BACKFILL_MS)/60000))return {ok:false,reason:'history_too_old'};
      fresh.push(normalize(s));
    }
    if(!fresh.length)return {ok:true,streamId:this.streamId,accepted:0,duplicates,rev:this.rows.length};
    const content={type:'minute-batch-v1',firstRev:this.rows.length+1,by:deviceId,generation:p.generation,receivedAt,samples:fresh};
    const e={...content,digest:digest(content)};
    const size=Buffer.byteLength(JSON.stringify(e)+'\n');
    if(this.rows.length+fresh.length>this.maxRows||this.bytes+size>this.maxBytes)
      return {ok:false,reason:'history_full'};
    try{appendDurable(this.file,e);}
    catch(_){this.fault=true;return {ok:false,reason:'history_fault'};}
    if(!this.replay(e)){this.fault=true;return {ok:false,reason:'history_fault'};}
    this.bytes+=size;
    return {ok:true,streamId:this.streamId,accepted:fresh.length,duplicates,rev:this.rows.length};
  }
  /** Internal chronological evidence lookup, independent of upload/receipt order.
   * At most a day of minute keys is visited, including after journal replay.
   * A late history upload must never hide today's live row or fabricate coverage. */
  rowsInRange(from,to){
    if(this.reason()||!integer(from,1,66666667)||!integer(to,from,66666667)||to-from>1440)return [];
    const result=[];
    for(let minute=from;minute<to;minute++){
      const row=this.rowByMinute.get(minute);if(row)result.push(row);
    }
    return result;
  }
  read({streamId=null,after=0,limit=MAX_PAGE}={}){
    const reason=this.reason();if(reason)return {ok:false,reason};
    if(!integer(after,0,Number.MAX_SAFE_INTEGER)||!integer(limit,1,MAX_PAGE)||
       (streamId!==null&&(typeof streamId!=='string'||!STREAM.test(streamId)))||
       (after>0&&streamId===null))return {ok:false,reason:'invalid'};
    if(streamId!==null&&streamId!==this.streamId)return {ok:false,reason:'history_stream_changed'};
    if(after>this.rows.length)return {ok:false,reason:'history_cursor_invalid'};
    const rows=this.rows.slice(after,after+limit);
    const upTo=after+rows.length;
    return {ok:true,schema:1,streamId:this.streamId,rev:this.rows.length,upTo,more:upTo<this.rows.length,rows};
  }
}
module.exports={MinuteHistory,validSample,MAX_BATCH,MAX_PAGE,MAX_ROWS};
