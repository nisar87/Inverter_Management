'use strict';
const test=require('node:test');
const assert=require('node:assert/strict');
const {SharedLog}=require('../shared');
const T=Date.UTC(2026,11,9), A='phone-master';
function boot(){
  const clock={wall:T,mono:1000};let healthy=true,gen=1;
  const s=new SharedLog({now:()=>clock.wall,mono:()=>clock.mono,generation:()=>gen,
    isController:(id,g)=>healthy && id===A && g===gen});
  return {s,clock,unhealthy:()=>{healthy=false},transfer:()=>{gen++}};
}
test('live wire rejects malformed fields without replacing prior evidence',()=>{
  const {s}=boot();
  const good={atMs:T,status:{pvWatt:0,acKnown:false,oPvW:0,missing:[],alertMissing:['AC_Volt'],oTemps:[40]},breaker:{fresh:true,readAtMs:T,closed:false}};
  assert.ok(s.putTelemetry(A,1,good).ok);
  for(const status of [{pvWatt:'0'},{acKnown:'false'},{oSoc:101},{oTemps:['40']},{apiKey:'synthetic-secret'},{alertMissing:['a','a']}])
    assert.equal(s.putTelemetry(A,1,{atMs:T,status}).reason,'invalid');
  assert.equal(s.putTelemetry(A,1,{atMs:T,breaker:{fresh:true,readAtMs:T,closed:'false'}}).reason,'invalid');
  assert.equal(s.currentTelemetry().status.pvWatt,0);
});
test('receipt age is monotonic across wall changes and unavailable on authority loss',()=>{
  const {s,clock,unhealthy}=boot();assert.ok(s.putTelemetry(A,1,{atMs:T,pvW:0}).ok);
  clock.wall-=1000000;clock.mono+=5000;assert.equal(s.currentTelemetry().ageMs,5000);
  clock.mono=999;assert.equal(s.currentTelemetry(),null);
  clock.mono=6000;unhealthy();assert.equal(s.currentTelemetry(),null);
});
test('old generation and future-skewed host live view fail closed',()=>{
  const {s,transfer}=boot();assert.ok(s.putTelemetry(A,1,{atMs:T+3600000,pvW:0}).ok);
  assert.equal(s.masterIsCollecting(),false);transfer();assert.equal(s.currentTelemetry(),null);
});
