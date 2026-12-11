'use strict';
const test=require('node:test'),assert=require('node:assert/strict');
const fs=require('fs'),os=require('os'),path=require('path');
const {BillingRegistry}=require('../billing-registry');
const {SharedLog}=require('../shared');
const {MinuteHistory}=require('../minute-history');
const {Authority}=require('../authority');
const {create}=require('../server'),{hashPasscode}=require('../auth');
const T=Date.UTC(2026,11,9,8),A='phone-master-0001',B='phone-viewer-0002';
const stream='a'.repeat(32),account='b'.repeat(32),source='c'.repeat(32),other='d'.repeat(32);
const bind=(meter=0,accountEpoch=account,sourceEpoch=source)=>({kind:'bind',meter,accountEpoch,sourceEpoch,physicalAssociationConfirmed:true});
const period=(accountEpoch=account)=>({kind:'period',meter:0,accountEpoch,sourceEpoch:source,billingMonth:'2026-12',
  previousReading:'2026-11-28',reading:'2026-12-28',startBillRevision:1,normalMonthlyTreatmentConfirmed:true,
  a1NonTouPostpaidConfirmed:true,sanctionedLoadHundredthsKw:null,singlePhase:null,assumedClass:'PROTECTED',tariffVersion:'IESCO-SRO-279-I-2026'});
const priorMonth={kind:'month',meter:0,accountEpoch:account,sourceEpoch:source,billingMonth:'2026-11',
  previousReading:'2026-10-28',reading:'2026-11-28',startBillRevision:1,billRevision:1,normalMonthlyTreatmentConfirmed:true};
function fixture(t){
  const dir=fs.mkdtempSync(path.join(os.tmpdir(),'billing-evidence-')),file=path.join(dir,'billing.jsonl');
  const bills=new Map([['0|2026-11-28',{revision:1,units:17000}],['0|2026-10-28',{revision:1,units:18000}]]);
  let gen=1,master=A,now=T,i=0;
  const options={file,streamId:stream,now:()=>now,isController:(id,g)=>id===master&&g===gen,lookupBill:(m,d)=>bills.get(m+'|'+d)};
  let reg=new BillingRegistry(options);
  t.after(()=>{reg.close();fs.rmSync(dir,{recursive:true,force:true});});
  const request=(change,expectedRev=reg.rev,generation=gen)=>({streamId:stream,generation,expectedRev,opId:'billing-op-'+(++i),change});
  return {get reg(){return reg},file,bills,request,write(c,id=master){return reg.write(id,request(c))},
    restart(overrides={}){reg.close();reg=new BillingRegistry({...options,...overrides});return reg;},
    transfer(){master=B;gen++},advance(n){now+=n}};
}
test('binding is explicit, opaque, unique and never reuses old account history',t=>{
  const f=fixture(t);
  assert.equal(f.write({...bind(),physicalAssociationConfirmed:false}).reason,'invalid');
  assert.equal(f.write({...bind(),consumerId:'synthetic'}).reason,'invalid');
  assert.equal(f.write(bind(),B).reason,'not_controller');
  assert.ok(f.write(bind()).ok);
  assert.equal(f.write(bind(1)).reason,'account_epoch_used');
  assert.equal(f.write(bind(1,other,'e'.repeat(32))).reason,'source_epoch_mismatch');
  assert.ok(f.write(bind(1,other)).ok);
  assert.ok(f.write(period()).ok);assert.ok(f.write(priorMonth).ok);
  // CP1-07: a bound slot is never silently re-bound; a replacement names the exact binding it ends.
  assert.equal(f.write(bind(0,'f'.repeat(32))).reason,'slot_bound');
  const replace=(predecessorEpoch)=>({kind:'replace',meter:0,accountEpoch:'f'.repeat(32),predecessorEpoch,sourceEpoch:source,
    accountDigest:'9'.repeat(64),physicalAssociationConfirmed:true});
  assert.equal(f.write(replace(other)).reason,'predecessor_mismatch');
  assert.ok(f.write(replace(account)).ok);
  const m=f.reg.read().meters[0];assert.equal(m.period,null);assert.deepEqual(m.months,[]);
  assert.equal(m.binding.accountDigest,'9'.repeat(64));
  assert.equal(f.write(period()).reason,'account_changed');
  assert.equal(f.write(bind()).reason,'account_epoch_used');
});
test('confirmed window and explicit billed month refer to exact current bills; revisions invalidate evidence',t=>{
  const f=fixture(t);f.write(bind());
  assert.equal(f.write({...period(),normalMonthlyTreatmentConfirmed:false}).reason,'invalid');
  assert.equal(f.write({...period(),reading:'2026-12-27',startBillRevision:2}).reason,'bill_reference_changed');
  assert.equal(f.write({...period(),reading:'2026-12-32'}).reason,'invalid');
  assert.equal(f.write({...period(),assumedClass:null}).reason,'invalid');
  assert.ok(f.write(period()).ok);assert.ok(f.write(priorMonth).ok);
  assert.equal(f.reg.read().meters[0].period.usable,true);
  assert.equal(f.reg.read().meters[0].months[0].units,17000);
  f.bills.set('0|2026-11-28',{revision:2,units:0});
  assert.equal(f.reg.read().meters[0].period.usable,false);
  assert.equal(f.reg.read().meters[0].months[0].units,null);
  assert.ok(f.write({...period(),startBillRevision:2}).ok);
  assert.ok(f.write({...priorMonth,billRevision:2}).ok);
  assert.equal(f.reg.read().meters[0].months[0].units,0);
  assert.equal(f.write({...priorMonth,billingMonth:'2026-10',billRevision:2}).reason,'month_conflict');
});
test('CAS and exact retries survive restart and transfer, old controller cannot write',t=>{
  const f=fixture(t),req=f.request(bind());
  assert.deepEqual(f.reg.write(A,req),{ok:true,rev:1,duplicate:false});
  assert.equal(f.reg.write(A,req).duplicate,true);
  assert.equal(f.reg.write(A,{...req,change:bind(1,other)}).reason,'op_conflict');
  assert.equal(f.reg.write(A,f.request(bind(1,other),0)).reason,'billing_revision_changed');
  f.restart();assert.equal(f.reg.read().rev,1);assert.equal(f.reg.write(A,req).duplicate,true);
  f.transfer();assert.equal(f.reg.write(A,req).reason,'not_controller');
  assert.equal(f.reg.write(B,{...req,generation:2}).reason,'op_conflict');
  assert.ok(f.write(period()).ok);
  f.advance(25*86400000);assert.equal(f.reg.read().meters[0].period.usable,false);
});
test('wall clock rollback refuses both new confirmations and live evidence',t=>{
  const f=fixture(t);assert.ok(f.write(bind()).ok);assert.ok(f.write(period()).ok);
  f.advance(-1);assert.equal(f.reg.read().reason,'invalid_clock');
  assert.equal(f.write({kind:'clear-period',meter:0,accountEpoch:account}).reason,'invalid_clock');
  f.restart();assert.equal(f.reg.read().reason,'invalid_clock');
});
test('an expired period cannot revive on a read-time clock rollback',t=>{
  const f=fixture(t);f.write(bind());f.write(period());
  f.advance(25*86400000);
  assert.equal(f.reg.read().meters[0].period.usable,false);
  f.advance(-10*86400000);
  assert.equal(f.reg.read().reason,'invalid_clock');
});
test('journal is tied to one stream and refuses corrupt durable records',t=>{
  const f=fixture(t);f.write(bind());
  assert.equal(f.restart({streamId:'9'.repeat(32)}).read().reason,'billing_stream_changed');
  f.restart();f.reg.close();
  fs.appendFileSync(f.file,'{"type":"bad"}\n');
  assert.equal(f.restart().read().reason,'billing_corrupt');
});
test('shared bill index retains highest revision across replay and compaction',t=>{
  const dir=fs.mkdtempSync(path.join(os.tmpdir(),'billing-shared-')),file=path.join(dir,'shared.jsonl');
  let s=new SharedLog({file,now:()=>T,isController:()=>true,generation:()=>1});
  t.after(()=>{s.close();fs.rmSync(dir,{recursive:true,force:true});});
  function add(revision,units){
    return s.write({type:'bill.record',deviceId:A,opId:'bill-op-'+revision,generation:1,payload:{
      meter:0,revision,readingDate:'2026-11-28',savedAt:T,provenance:'confirmed_entry',
      details:{readingDate:'2026-11-28',units,amount:500000}}});
  }
  assert.equal(add(2,0).reason,'bill_predecessor_mismatch','a revision must follow its exact predecessor');
  assert.ok(add(1,100).ok);assert.ok(add(2,0).ok);
  assert.equal(add(4,1).reason,'bill_predecessor_mismatch');assert.ok(add(2,0).duplicate,'an exact retry is idempotent');
  assert.deepEqual(s.latestBillEvidence(0,'2026-11-28'),{revision:2,units:0});
  for(const value of ['31','32'])assert.ok(s.write({type:'pref.set',deviceId:A,generation:1,
    opId:'pref-rate-'+value,payload:{key:'rate',value}}).ok);
  assert.ok(s.compact());
  assert.deepEqual(s.latestBillEvidence(0,'2026-11-28'),{revision:2,units:0});
  s.close();s=new SharedLog({file,now:()=>T,isController:()=>true,generation:()=>1});
  assert.deepEqual(s.latestBillEvidence(0,'2026-11-28'),{revision:2,units:0});
});
test('real HTTP viewer can read evidence but only healthy master may confirm it',async t=>{
  const dir=fs.mkdtempSync(path.join(os.tmpdir(),'billing-http-'));
  const a=new Authority({now:()=>T,mono:()=>T}),m=a.enroll(A),v=a.enroll(B);a.heartbeat(A,a.generation);
  const controller=(id,g)=>id===a.controllerId&&g===a.generation&&a.status().controllerHealthy&&a.status().state==='active';
  const shared=new SharedLog({now:()=>T,isController:controller,generation:()=>a.generation});
  const history=new MinuteHistory({file:path.join(dir,'history.jsonl'),now:()=>T,isController:controller});
  const billing=new BillingRegistry({file:path.join(dir,'billing.jsonl'),streamId:history.streamId,now:()=>T,
    isController:controller,lookupBill:(m,d)=>shared.latestBillEvidence(m,d)});
  const {server}=create({apiKey:null,passcodeHash:hashPasscode('abcdef'),authority:a,history,shared,billing,now:()=>T});
  await new Promise(ok=>server.listen(0,'127.0.0.1',ok));
  t.after(async()=>{server.closeAllConnections();await new Promise(ok=>server.close(ok));billing.close();history.close();shared.close();a.close();fs.rmSync(dir,{recursive:true,force:true});});
  const url='http://127.0.0.1:'+server.address().port+'/api/device/finance/evidence';
  async function call(token,body){
    const headers={'Content-Type':'application/json'};if(token)headers['X-Device-Token']=token;
    const r=await fetch(url,{method:body?'POST':'GET',headers,body:body?JSON.stringify(body):undefined});
    return {code:r.status,body:await r.json()};
  }
  assert.equal((await call(null)).code,401);
  const p={streamId:history.streamId,generation:a.generation,expectedRev:0,opId:'binding-http-01',change:bind()};
  assert.equal((await call(v.token,p)).code,403);
  assert.equal((await call(m.token,p)).code,200);
  assert.equal((await call(v.token)).body.meters[0].binding.accountEpoch,account);
  const nonce=a.beginTransfer(A,B).nonce;a.acceptTransfer(B,nonce);a.heartbeat(B,a.generation);
  assert.equal((await call(m.token,p)).code,403);
  assert.equal((await call(v.token)).body.rev,1);
});

test('CP1-07: the account digest lets any controller match the bound account; it is unique across slots and attached once',t=>{
  const f=fixture(t),d1='1'.repeat(64),d2='2'.repeat(64);
  assert.ok(f.write({...bind(),accountDigest:d1}).ok);
  assert.equal(f.write({...bind(1,other),accountDigest:d1}).reason,'account_bound_elsewhere','the same account never occupies both meters');
  assert.equal(f.write({...bind(1,other),accountDigest:'x'}).reason,'invalid');
  assert.ok(f.write(bind(1,other)).ok,'an older client may still bind without a digest');
  const identify=(accountDigest,accountEpoch=other)=>({kind:'identify',meter:1,accountEpoch,accountDigest});
  assert.equal(f.write(identify(d1)).reason,'account_bound_elsewhere');
  assert.equal(f.write(identify(d2,account)).reason,'account_changed');
  assert.ok(f.write(identify(d2)).ok);
  assert.equal(f.write(identify(d2)).reason,'already_identified');
  assert.equal(f.write(identify('3'.repeat(64))).reason,'account_conflict');
  f.transfer();
  const r=f.reg.read();assert.equal(r.meters[0].binding.accountDigest,d1);assert.equal(r.meters[1].binding.accountDigest,d2);
  assert.equal(f.restart().read().meters[1].binding.accountDigest,d2,'survives a restart');
});
