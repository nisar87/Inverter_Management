'use strict';
const {test}=require('node:test');
const assert=require('node:assert/strict');
const fs=require('fs'),os=require('os'),path=require('path');
const {Authority}=require('../authority');
const {SharedLog}=require('../shared');
const {MinuteHistory}=require('../minute-history');
const {BillingRegistry}=require('../billing-registry');
const {FinanceProjection,validProjection}=require('../finance-projection');
const {create}=require('../server');
const {hashPasscode}=require('../auth');
const T=Date.parse('2026-12-09T12:00:00Z'),A='phone-aaa',B='phone-bbb';
const account='a'.repeat(32),source='b'.repeat(32),selected='sel-'+'c'.repeat(32);
const sourceAt=T-86400000,selectedAt=sourceAt+1000,observedAt=T-1000;
const amount=(units,fixed=20000)=>({unitsHundredths:units,energyChargePaisa:units*10,
  fixedChargePaisa:fixed,minimumMonthlyPaisa:null,modelledBasePaisa:fixed===null?null:units*10+fixed});
const projection=()=>({usedHundredths:1000,qualifiedDays:7,low:amount(1500),typical:amount(1600),high:amount(1700)});

function fixture(t){
  let now=T-600000,mono=1000,seq=0;
  const clock=()=>now,elapsed=()=>mono;
  const dir=fs.mkdtempSync(path.join(os.tmpdir(),'finance-projection-'));
  const a=new Authority({now:clock,mono:elapsed}),m=a.enroll(A),v=a.enroll(B);
  assert.equal(m.ok,true,JSON.stringify(m));assert.equal(v.ok,true,JSON.stringify(v));
  assert.equal(a.heartbeat(A,a.generation).ok,true);
  const controller=(id,g)=>!!a.advisoryAuthorityTag(id,g);
  const shared=new SharedLog({now:clock,mono:elapsed,isController:controller,generation:()=>a.generation});
  const history=new MinuteHistory({file:path.join(dir,'history'),now:clock,isController:controller});
  const billing=new BillingRegistry({file:path.join(dir,'billing'),streamId:history.streamId,
    now:clock,isController:controller,lookupBill:(meter,date)=>shared.latestBillEvidence(meter,date)});
  t.after(()=>{billing.close();history.close();shared.close();a.close();fs.rmSync(dir,{recursive:true,force:true});});
  const write=(type,payload,id=A)=>shared.write({deviceId:id,generation:a.generation,opId:'finance-op-'+(++seq),type,payload});
  const row=(kind,meter,atMs,more={})=>write('meter.row',{kind,meter,atMs,value:0,generation:0,uncertainty:0,...more});
  const bill=(revision,readingDate='2026-11-28')=>write('bill.record',{meter:0,revision,readingDate,
    savedAt:T-86400000,provenance:'confirmed_entry',details:{readingDate,units:16000,amount:500000}});
  const change=c=>billing.write(a.controllerId,{streamId:history.streamId,generation:a.generation,
    expectedRev:billing.rev,opId:'registry-op-'+(++seq),change:c});
  assert.ok(bill(1).ok);
  const bind=change({kind:'bind',meter:0,accountEpoch:account,sourceEpoch:source,physicalAssociationConfirmed:true});
  assert.equal(bind.ok,true,JSON.stringify(bind));
  assert.ok(change({kind:'period',meter:0,accountEpoch:account,sourceEpoch:source,billingMonth:'2026-12',
    previousReading:'2026-11-28',reading:'2026-12-28',startBillRevision:1,normalMonthlyTreatmentConfirmed:true,
    a1NonTouPostpaidConfirmed:true,sanctionedLoadHundredthsKw:200,singlePhase:true,assumedClass:'PROTECTED',
    tariffVersion:'IESCO-SRO-279-I-2026'}).ok);
  now=T;mono+=600000;a.heartbeat(A,a.generation);
  assert.ok(row('source',-1,sourceAt,{periodStart:'d'.repeat(64)}).ok);
  assert.ok(row('selection',0,selectedAt,{selectionId:selected,periodStart:selected}).ok);
  assert.ok(row('bill',0,T-120000,{periodStart:'2026-11-28',value:1000}).ok);
  assert.ok(row('plan',0,T-120000,{periodStart:'2026-12-01',value:500}).ok);
  assert.ok(row('observation',0,observedAt,{selectionId:selected,generation:selectedAt,value:20000}).ok);
  const newProjection=()=>new FinanceProjection({now:clock,mono:elapsed,registry:()=>billing.read(),
    ledger:()=>shared.financeLedgerStamp(),authorityTag:(id,g)=>a.advisoryAuthorityTag(id,g)});
  const engine=newProjection();
  const request=(f=engine.fence(a.controllerId,a.generation).fence,p=projection())=>
    ({generation:a.generation,issuedAt:now,fence:f,projection:p});
  function advance(ms,beat=false){now+=ms;mono+=ms;if(beat)a.heartbeat(a.controllerId,a.generation);}
  return {a,m,v,shared,history,billing,engine,newProjection,request,row,bill,change,write,advance,
    clock,elapsed,wall(ms){now+=ms;},monotonic(ms){mono+=ms;}};
}

test('one current master publishes a strict conditional estimate, not private proof or total payable',t=>{
  const f=fixture(t),q=f.request();
  assert.ok(q.fence);
  assert.equal(q.fence.billRevision,1);assert.equal(q.fence.selectionId,selected);
  assert.ok(!JSON.stringify(q.fence).includes('d'.repeat(64)));
  assert.equal(f.engine.fence(B,f.a.generation).reason,'not_controller');
  assert.equal(f.engine.publish(B,q).reason,'not_controller');
  assert.deepEqual(f.engine.publish(A,q),{ok:true,duplicate:false});
  const s=f.engine.read().snapshot;assert.equal(s.model,'CONDITIONAL_BASE_ONLY');
  assert.equal(s.currency,'PKR');assert.deepEqual(s.projection,q.projection);
  assert.equal(f.engine.publish(A,q).duplicate,true);
  assert.deepEqual(f.engine.read().snapshot,s);
  assert.ok(!JSON.stringify(s).includes(f.a.devices.get(A).tokenHash));
  assert.ok(!JSON.stringify(s).includes('totalPayable'));
});

test('bill correction or a newer actual bill invalidates the current forecast immediately',t=>{
  const f=fixture(t),q=f.request();assert.ok(f.engine.publish(A,q).ok);
  assert.ok(f.bill(2).ok);
  assert.equal(f.engine.read().snapshot,null);
  assert.equal(f.engine.publish(A,q).reason,'evidence_changed');
  assert.equal(f.engine.fence(A,f.a.generation).fence,null);
  assert.ok(f.bill(1,'2026-12-01').ok);
  assert.equal(f.engine.fence(A,f.a.generation).fence,null);
});

test('registry changes and ledger changes invalidate an old fence; unrelated events do not',t=>{
  const f=fixture(t),q=f.request();assert.ok(f.engine.publish(A,q).ok);
  assert.ok(f.write('pref.set',{key:'rate',value:'31'}).ok);
  assert.ok(f.engine.read().snapshot);
  // An older historical correction still changes the evidence revision.
  assert.ok(f.row('correction',0,selectedAt+1000,{value:100}).ok);
  assert.equal(f.engine.read().snapshot,null);
  assert.equal(f.engine.publish(A,q).reason,'evidence_changed');
  f.advance(1);
  const next=f.request();assert.ok(f.engine.publish(A,next).ok);
  assert.ok(f.change({kind:'clear-period',meter:0,accountEpoch:account}).ok);
  assert.equal(f.engine.read().snapshot,null);
  assert.equal(f.engine.publish(A,next).reason,'evidence_changed');
});

test('ambiguous and unknown physical meter selection or another counter source withhold the stamp',t=>{
  const f=fixture(t);assert.ok(f.engine.publish(A,f.request()).ok);
  const other='sel-'+'e'.repeat(32);
  assert.ok(f.row('selection',1,selectedAt,{selectionId:other,periodStart:other}).ok);
  assert.equal(f.shared.financeLedgerStamp(),null);assert.equal(f.engine.read().snapshot,null);
  const newId='sel-'+'f'.repeat(32);
  assert.ok(f.row('selection',-1,T,{selectionId:newId,periodStart:newId}).ok);
  assert.equal(f.shared.financeLedgerStamp(),null);
  assert.ok(f.row('source',-1,T,{periodStart:'9'.repeat(64)}).ok);
  assert.equal(f.shared.financeLedgerStamp(),null);
});

test('current observation must follow current selection and new anchors cannot use a stale observation',t=>{
  const f=fixture(t);assert.ok(f.engine.publish(A,f.request()).ok);
  const next='sel-'+'e'.repeat(32);
  assert.ok(f.row('selection',0,T,{selectionId:next,periodStart:next}).ok);
  assert.equal(f.engine.read().snapshot,null);
  f.advance(1000,true);
  assert.ok(f.row('observation',0,T+1000,{selectionId:next,generation:T,value:21000}).ok);
  assert.ok(f.engine.fence(A,f.a.generation).fence);
  f.advance(1000,true);
  assert.ok(f.row('bill',0,T+2000,{periodStart:'2026-11-28',value:1100}).ok);
  assert.equal(f.engine.fence(A,f.a.generation).fence,null);
});

test('heartbeat interruption, credential rotation, restart and transfer fence old prepared work',t=>{
  const f=fixture(t),q=f.request();assert.ok(f.engine.publish(A,q).ok);
  f.advance(31000,true); // no read during the loss of heartbeat continuity
  assert.equal(f.engine.read().snapshot,null);
  assert.equal(f.engine.publish(A,q).reason,'evidence_changed');
  const after=f.request();assert.ok(f.engine.publish(A,after).ok);
  f.a.rotate(A);assert.equal(f.engine.read().snapshot,null);
  assert.equal(f.engine.publish(A,after).reason,'evidence_changed');
  const fresh=f.request();assert.ok(f.engine.publish(A,fresh).ok);
  const restarted=f.newProjection();assert.equal(restarted.read().snapshot,null);
  assert.equal(restarted.publish(A,fresh).reason,'evidence_changed');
  const nonce=f.a.beginTransfer(A,B).nonce;assert.ok(f.a.acceptTransfer(B,nonce).ok);
  f.a.heartbeat(B,f.a.generation);
  assert.equal(f.engine.read().snapshot,null);
  assert.equal(f.engine.publish(A,fresh).reason,'not_controller');
});

test('expired and withdrawn publications do not revive or extend on retry',t=>{
  const f=fixture(t),q=f.request();assert.ok(f.engine.publish(A,q).ok);
  for(let i=0;i<3;i++)f.advance(20000,true);
  assert.equal(f.engine.publish(A,q).duplicate,true);
  assert.equal(f.engine.read().snapshot.ageMs,60000);
  for(let i=0;i<3;i++)f.advance(20000,true);assert.equal(f.engine.read().snapshot,null);
  assert.equal(f.engine.publish(A,q).reason,'expired');
  const fresh=f.request();assert.ok(f.engine.publish(A,fresh).ok);
  f.advance(1);
  const withdrawal=f.request(null,null);assert.ok(f.engine.publish(A,withdrawal).ok);
  assert.equal(f.engine.read().snapshot,null);
  assert.equal(f.engine.publish(A,fresh).reason,'older');
  assert.equal(f.engine.publish(A,withdrawal).duplicate,true);
});

test('wall and monotonic rollback withhold a forecast',t=>{
  const f=fixture(t);assert.ok(f.engine.publish(A,f.request()).ok);
  f.wall(-1);assert.equal(f.engine.read().snapshot,null);
  assert.equal(f.engine.fence(A,f.a.generation).reason,'invalid_clock');
  f.wall(1);assert.ok(f.engine.publish(A,f.request()).ok); // exact retry never restores the old value
  assert.equal(f.engine.read().snapshot,null);
  f.advance(1,true);assert.ok(f.engine.publish(A,f.request()).ok);
  f.monotonic(-1);assert.equal(f.engine.read().snapshot,null);
});

test('projection schema rejects numeric strings, reversed units, fabricated total and missing base components',()=>{
  assert.ok(validProjection(projection()));
  assert.ok(validProjection({...projection(),low:amount(1500,null),typical:amount(1600,null),high:amount(1700,null)}));
  assert.equal(validProjection({...projection(),qualifiedDays:15}),false);
  assert.equal(validProjection({...projection(),usedHundredths:'1000'}),false);
  assert.equal(validProjection({...projection(),high:amount(1400)}),false);
  assert.equal(validProjection({...projection(),high:{...amount(1700),totalPayable:200000}}),false);
  assert.equal(validProjection({...projection(),high:{...amount(1700),fixedChargePaisa:null}}),false);
  assert.equal(validProjection({...projection(),high:{...amount(1700),modelledBasePaisa:1}}),false);
});

test('authenticated HTTP master fence and publication; viewers receive the same snapshot then no stale result',async t=>{
  const f=fixture(t);
  const {server}=create({apiKey:null,passcodeHash:hashPasscode('abcdef'),authority:f.a,
    history:f.history,shared:f.shared,billing:f.billing,now:f.clock});
  await new Promise(ok=>server.listen(0,'127.0.0.1',ok));
  t.after(async()=>{server.closeAllConnections();await new Promise(ok=>server.close(ok));});
  const base='http://127.0.0.1:'+server.address().port+'/api/device/finance/projection';
  async function call(token,suffix='',body){
    const headers={'Content-Type':'application/json'};if(token)headers['X-Device-Token']=token;
    const r=await fetch(base+suffix,{method:body?'POST':'GET',headers,body:body?JSON.stringify(body):undefined});
    return {code:r.status,body:await r.json()};
  }
  assert.equal((await call(null)).code,401);
  assert.equal((await call(f.v.token,'/fence')).code,403);
  const fence=(await call(f.m.token,'/fence')).body.fence;assert.ok(fence);
  const q=f.request(fence);
  assert.equal((await call(f.v.token,'',q)).code,403);
  assert.equal((await call(f.m.token,'',q)).code,200);
  const a=(await call(f.m.token)).body.snapshot,b=(await call(f.v.token)).body.snapshot;
  assert.ok(a&&b);assert.deepEqual(a.fence,b.fence);assert.deepEqual(a.projection,b.projection);
  assert.ok(f.bill(2).ok);
  assert.equal((await call(f.v.token)).body.snapshot,null);
  assert.equal((await call(f.m.token,'',q)).code,409);
});

test('intensive finance evidence uses only current fenced aggregate estimates and drops stale corrections',t=>{
  const {financeContext}=require('../intensive-finance');
  const f=fixture(t);
  const read=()=>financeContext({financeProjection:f.engine,generation:f.a.generation,now:f.clock()});
  assert.deepEqual(read(),{});
  assert.ok(f.engine.publish(A,f.request()).ok);
  const evidence=read();
  assert.equal(evidence.financeQualifiedDays,7);
  assert.equal(evidence.financeEstimatedUsedKwh,10);
  assert.equal(evidence.financeLowKwh,15);
  assert.equal(evidence.financeHighKwh,17);
  assert.equal(evidence.financeTypicalEnergyPkr,160);
  assert.equal(evidence.financeTypicalBasePkr,360);
  assert.equal(evidence.financeDaysUntilReading,19);
  assert.ok(Object.values(evidence).every(v=>typeof v==='number'));
  assert.ok(!JSON.stringify(evidence).includes(account));
  assert.deepEqual(financeContext({financeProjection:f.engine,generation:f.a.generation+1,now:f.clock()}),{});
  f.advance(1,true);
  const nullable={...projection(),low:amount(1500,null),typical:amount(1600,null),high:amount(1700,null)};
  assert.ok(f.engine.publish(A,f.request(undefined,nullable)).ok);
  assert.equal(read().financeTypicalBasePkr,undefined);
  assert.equal(read().financeTypicalEnergyPkr,160);
  assert.ok(f.bill(2).ok);
  assert.deepEqual(read(),{});
});
