'use strict';
// Bounded, advisory-only latest projection. No vendor call, no tariff,
// no command path, no raw coordinates, no learned claims from unscoped history.
// Expiry is based on receipt elapsed time as well as source weather age.
const DAY=86400000, WEATHER_FRESH=3*3600000, HOLD=120000;
const monoNow=()=>Number(process.hrtime.bigint()/1000000n);
const exact=(v,keys)=>v!==null && typeof v==='object' && !Array.isArray(v) &&
  Object.keys(v).length===keys.length && keys.every(k=>Object.prototype.hasOwnProperty.call(v,k));
const num=(v,lo,hi)=>typeof v==='number'&&Number.isFinite(v)&&v>=lo&&v<=hi;
const int=(v,lo,hi)=>Number.isSafeInteger(v)&&v>=lo&&v<=hi;
const timestamp=v=>int(v,1,4000000000000);
const nullable=(v,lo,hi)=>v===null||num(v,lo,hi);
const pakistanDate=t=>new Date(t+5*3600000).toISOString().slice(0,10);
const daysFor=t=>Array.from({length:6},(_,i)=>pakistanDate(t+(i+1)*DAY));
const fields=['date','referenceKwh','minC','maxC','rainMm','windKmh','sunshineHours','code'];
function validOutlook(o){
  if(!exact(o,['schema','issuedAt','weatherAt','days'])||o.schema!==1||
     !timestamp(o.issuedAt)||!timestamp(o.weatherAt)||o.weatherAt>o.issuedAt||
     o.issuedAt-o.weatherAt>WEATHER_FRESH||!Array.isArray(o.days)||o.days.length!==6)return false;
  const dates=daysFor(o.issuedAt);
  return o.days.every((d,i)=>exact(d,fields)&&d.date===dates[i]&&
    nullable(d.referenceKwh,0,1500)&&nullable(d.minC,-80,65)&&nullable(d.maxC,-80,65)&&
    (d.minC===null||d.maxC===null||d.minC<=d.maxC)&&nullable(d.rainMm,0,2000)&&
    nullable(d.windKmh,0,500)&&nullable(d.sunshineHours,0,24)&&
    (d.code===null||int(d.code,0,99)));
}
function copy(o){return JSON.parse(JSON.stringify(o));}
class SolarOutlook{
  constructor({isController,now=Date.now,mono=monoNow}){
    Object.assign(this,{isController,now,mono});this.current=null;this.lastMono=null;this.lastPublication=null;
  }
  publish(by,p){
    if(!exact(p,['generation','issuedAt','outlook'])||!int(p.generation,1,Number.MAX_SAFE_INTEGER)||!timestamp(p.issuedAt)||
       (p.outlook!==null&&(!validOutlook(p.outlook)||p.outlook.issuedAt!==p.issuedAt)))return {ok:false,reason:'invalid'};
    if(!this.isController(by,p.generation))return {ok:false,reason:'not_controller'};
    const now=this.now(),m=this.mono();
    if(!timestamp(now)||!int(m,0,Number.MAX_SAFE_INTEGER)||
        (this.lastMono!==null&&m<this.lastMono)){this.current=null;return {ok:false,reason:'invalid_clock'};}
    this.lastMono=m;
    if(p.issuedAt>now||now-p.issuedAt>HOLD)return {ok:false,reason:'outlook_expired'};
    const last=this.lastPublication;
    if(last&&last.by===by&&last.generation===p.generation){
      if(p.issuedAt<last.issuedAt)return {ok:false,reason:'outlook_older'};
      if(p.issuedAt===last.issuedAt){
        return JSON.stringify(p.outlook)===last.content?{ok:true}:{ok:false,reason:'outlook_conflict'};
      }
    }
    if(p.outlook===null){
      this.lastPublication={by,generation:p.generation,issuedAt:p.issuedAt,content:'null'};
      this.current=null;return {ok:true};
    }
    const o=p.outlook;
    // No future or expired data; forecasts issued on another local day cannot
    // become tomorrow's forecast merely by re-publication.
    if(o.issuedAt>now||now-o.issuedAt>HOLD||now-o.weatherAt>WEATHER_FRESH||
      pakistanDate(now)!==pakistanDate(o.issuedAt))return {ok:false,reason:'outlook_expired'};
    const previous=this.current;
    if(previous&&previous.by===by&&previous.generation===p.generation&&
       (o.weatherAt<previous.outlook.weatherAt||o.issuedAt<previous.outlook.issuedAt))
       return {ok:false,reason:'outlook_older'};
    this.lastPublication={by,generation:p.generation,issuedAt:p.issuedAt,content:JSON.stringify(o)};
    this.current={by,generation:p.generation,outlook:copy(o),receivedAt:now,receivedMono:m};
    return {ok:true};
  }
  read(){
    const p=this.current;
    if(!p)return {ok:true,snapshot:null};
    const now=this.now(),m=this.mono(),age=m-p.receivedMono;
    // Drop invalid records rather than reviving them after a wall/mono rollback.
    if(!timestamp(now)||!int(m,0,Number.MAX_SAFE_INTEGER)||m<this.lastMono||!int(age,0,HOLD-1)||
       !this.isController(p.by,p.generation)||now<p.receivedAt||
       now-p.outlook.weatherAt>WEATHER_FRESH||
       pakistanDate(now)!==pakistanDate(p.outlook.issuedAt)){
      this.current=null;return {ok:true,snapshot:null};
    }
    this.lastMono=m;
    const weatherAgeMs=Math.max(now-p.outlook.weatherAt,p.receivedAt-p.outlook.weatherAt+age);
    if(weatherAgeMs>WEATHER_FRESH){this.current=null;return {ok:true,snapshot:null};}
    return {ok:true,snapshot:{by:p.by,generation:p.generation,receivedAt:p.receivedAt,
      ageMs:age,weatherAgeMs,outlook:copy(p.outlook)}};
  }
}
module.exports={SolarOutlook,validOutlook};
