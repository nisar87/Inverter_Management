'use strict';
const test=require('node:test');
const assert=require('node:assert/strict');
const {SolarOutlook}=require('../solar-outlook');
const {Authority}=require('../authority');
const {create}=require('../server');
const {hashPasscode}=require('../auth');
const T=Date.UTC(2026,11,9,8),A='phone-master-0001',B='phone-viewer-0002';
function sample(at=T){
  return {schema:1,issuedAt:at,weatherAt:at-60000,days:Array.from({length:6},(_,i)=>({
    date:new Date(at+5*3600000+(i+1)*86400000).toISOString().slice(0,10),
    referenceKwh:i?4.2:0,minC:8,maxC:23,rainMm:null,windKmh:7,sunshineHours:6,code:0
  }))};
}
function fixture(){
  let clock={wall:T,mono:1000},generation=1,owner=A,healthy=true;
  const s=new SolarOutlook({now:()=>clock.wall,mono:()=>clock.mono,
    isController:(id,g)=>healthy&&id===owner&&g===generation});
  return {s,clock,transfer(){generation++;owner=B;},unhealthy(){healthy=false;},
    put(o,id=A,g=generation){return s.publish(id,{generation:g,issuedAt:o?.issuedAt??clock.wall,outlook:o});}};
}
test('only current healthy master publishes; exact six days, no control fields or learned claims',()=>{
  const f=fixture(),o=sample();
  assert.equal(f.put(o,B).reason,'not_controller');
  assert.equal(f.put({...o,latitude:33}).reason,'invalid');
  assert.equal(f.put({...o,days:o.days.slice(1)}).reason,'invalid');
  assert.equal(f.put({...o,days:o.days.map(d=>({...d,harvestKwh:10}))}).reason,'invalid');
  assert.equal(f.put({...o,days:o.days.map(d=>({...d,referenceKwh:'0'}))}).reason,'invalid');
  assert.equal(f.put({...o,days:o.days.map(d=>({...d,minC:30,maxC:20}))}).reason,'invalid');
  assert.ok(f.put(o).ok);
  assert.equal(f.s.read().snapshot.outlook.days[0].referenceKwh,0);
  assert.equal(f.s.read().snapshot.outlook.days[0].rainMm,null);
  f.unhealthy();assert.equal(f.s.read().snapshot,null);
});
test('expiry, rollback, withdrawal and authority transfer cannot revive the old outlook',()=>{
  const f=fixture();assert.ok(f.put(sample()).ok);
  f.clock.wall+=119999;f.clock.mono+=119999;assert.ok(f.s.read().snapshot);
  f.clock.mono++;assert.equal(f.s.read().snapshot,null);
  assert.ok(f.put(sample(f.clock.wall)).ok);f.clock.wall--;assert.equal(f.s.read().snapshot,null);
  f.clock.wall+=2;
  assert.ok(f.put(sample(f.clock.wall)).ok);f.clock.wall++;assert.ok(f.put(null).ok);assert.equal(f.s.read().snapshot,null);
  assert.equal(f.put(sample(f.clock.wall-1)).reason,'outlook_older');
  f.clock.wall++;assert.ok(f.put(sample(f.clock.wall)).ok);f.transfer();assert.equal(f.s.read().snapshot,null);
  assert.equal(f.put(sample(f.clock.wall),A,1).reason,'not_controller');
  assert.ok(f.put(sample(f.clock.wall),B,2).ok);
});
test('stale weather, future issuance, older forecast and calendar rollover fail closed',()=>{
  const f=fixture(),o=sample();assert.ok(f.put(o).ok);
  assert.equal(f.put({...o,weatherAt:T-3*3600000-1}).reason,'invalid');
  assert.equal(f.put(sample(T+1)).reason,'outlook_expired');
  assert.equal(f.put(sample(T-1)).reason,'outlook_older');
  const g=fixture();g.clock.wall=Date.UTC(2026,11,9,18,59,59);
  assert.ok(g.put(sample(g.clock.wall)).ok);
  g.clock.wall+=1000;g.clock.mono+=1000;assert.equal(g.s.read().snapshot,null);
});
test('real HTTP viewer receives master outlook but cannot publish or withdraw it',async t=>{
  const a=new Authority({now:()=>T,mono:()=>T});
  const m=a.enroll(A),v=a.enroll(B);a.heartbeat(A,a.generation);
  const {server}=create({apiKey:null,passcodeHash:hashPasscode('abcdef'),authority:a,now:()=>T});
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
  t.after(async()=>{server.closeAllConnections();await new Promise(resolve=>server.close(resolve));a.close();});
  const base='http://127.0.0.1:'+server.address().port+'/api/device/product/solar';
  async function call(token,body){
    const headers={'Content-Type':'application/json'};if(token)headers['X-Device-Token']=token;
    const r=await fetch(base,{method:body===undefined?'GET':'POST',headers,body:body===undefined?undefined:JSON.stringify(body)});
    return {code:r.status,body:await r.json()};
  }
  assert.equal((await call(null)).code,401);
  const p={generation:a.generation,issuedAt:T,outlook:sample()};
  assert.equal((await call(v.token,p)).code,403);
  assert.equal((await call(m.token,p)).code,200);
  assert.deepEqual((await call(v.token)).body.snapshot.outlook,p.outlook);
  assert.equal((await call(v.token,{...p,outlook:null})).code,403);
  const nonce=a.beginTransfer(A,B).nonce;a.acceptTransfer(B,nonce);a.heartbeat(B,a.generation);
  assert.equal((await call(v.token)).body.snapshot,null);
  assert.equal((await call(m.token,p)).code,403);
});
