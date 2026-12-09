'use strict';
const test=require('node:test');
const assert=require('node:assert/strict');
const {Authority}=require('../authority');
const {SharedLog}=require('../shared');
const A='phone-A-0001',B='phone-B-0002',T=Date.UTC(2026,11,9);
function boot(){
  let clock={wall:T,mono:10000};
  const a=new Authority({now:()=>clock.wall,mono:()=>clock.mono});
  a.enroll(A);a.enroll(B);a.heartbeat(A,a.generation);
  const options={now:()=>clock.wall,mono:()=>clock.mono,generation:()=>a.generation,intentGen:()=>a.intent.gen,
      isController:(id,gen)=>id===a.controllerId&&gen===a.generation&&a.status().controllerHealthy};
  const s=new SharedLog(options);
  function w(id,type,payload,opId){return s.write({deviceId:id,generation:a.generation,opId,type,payload});}
  assert.ok(w(B,'request.submit',{requestId:'r1',kind:'grid',target:'grid',value:'ON'},'submit-1').ok);
  assert.ok(w(A,'request.authorize',{requestId:'r1'},'authorize-1').ok);
  const g=w(A,'request.execute',{requestId:'r1'},'execute-1').grant;
  return {a,s,clock,options,p:{requestId:'r1',grantId:g.id,generation:g.controllerGeneration,intentGen:g.intentGen,value:'ON'}};
}
test('dispatch fence checks exact request/target and consumes once',()=>{
  const {s,p}=boot();
  assert.equal(s.consumeDispatch(B,p).allowed,false);
  assert.equal(s.consumeDispatch(A,{...p,value:'OFF'}).allowed,false);
  assert.equal(s.consumeDispatch(A,{...p,grantId:'other'}).allowed,false);
  assert.equal(s.consumeDispatch(A,{...p,unexpected:1}).allowed,false);
  assert.equal(s.consumeDispatch(A,p).allowed,true);
  assert.equal(s.consumeDispatch(A,p).allowed,false);
});
test('remote instruction and generation changes deny a previously issued dispatch',()=>{
  const {a,s,p}=boot();
  a.submitIntent({deviceId:B,opId:'intent-001',mode:'KEEP_OFF',expectedGen:0});
  assert.equal(s.consumeDispatch(A,p).reason,'instruction_changed');
  const t=boot();
  const nonce=t.a.beginTransfer(A,B).nonce;t.a.acceptTransfer(B,nonce);t.a.heartbeat(B,t.a.generation);
  assert.equal(t.s.consumeDispatch(A,t.p).reason,'not_controller');
});
test('monotonic grant expiry is not extended by wall clock rollback or late response',()=>{
  const {a,s,p,clock}=boot();
  clock.wall-=1000;clock.mono+=10000;a.heartbeat(A,a.generation);
  assert.equal(s.consumeDispatch(A,p).reason,'grant_expired');
});
test('process restart does not reconstruct dispatch permission from an executing row',()=>{
  const {s,p,options}=boot();
  const restarted=new SharedLog(options);
  // Replaying an already accepted execute into memory cannot create a volatile permission.
  for(const e of s.events)restarted._apply(e);
  assert.equal(restarted.requests.get('r1').state,'EXECUTING');
  assert.equal(restarted.consumeDispatch(A,p).allowed,false);
});
