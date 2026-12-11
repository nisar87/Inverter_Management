'use strict';
const test=require('node:test');
const assert=require('node:assert/strict');
const fs=require('fs'),os=require('os'),path=require('path');
const {MinuteHistory}=require('../minute-history');
const {Authority}=require('../authority');
const {create}=require('../server');
const {hashPasscode}=require('../auth');
const T=Date.UTC(2026,11,9), M=T/60000,A='phone-master-0001',B='phone-viewer-0002';
const sample=(minute,pvW=0)=>({minute,acV:null,acHz:null,outV:null,loadVA:null,loadW:700,loadPct:null,
  battV:24.8,chargeA:0,dischargeA:null,reportedSoc:null,pvV:null,pvW,temps:null,mode:null,faultCode:null});
function fixture(t,opts={}){
  const dir=fs.mkdtempSync(path.join(os.tmpdir(),'minute-test-'));
  const file=path.join(dir,'history.jsonl');let gen=1,master=A;
  const settings={file,now:()=>T,isController:(id,g)=>id===master&&g===gen,...opts};
  let h=new MinuteHistory(settings);
  t.after(()=>{h.close();fs.rmSync(dir,{recursive:true,force:true});});
  return {get h(){return h;},file,restart(){h.close();h=new MinuteHistory(settings);return h;},
    transfer(){master=B;gen++;},write(rows,id=A,g=gen,streamId=h.streamId){return h.append(id,{streamId,generation:g,samples:rows});}};
}
test('immutable typed batches distinguish zero from null and reject partial acceptance',t=>{
  const f=fixture(t);
  assert.equal(f.write([sample(M-2),sample(M-1)]).accepted,2);
  assert.equal(f.write([sample(M-2)]).duplicates,1);
  assert.equal(f.write([sample(M-2,12),sample(M)]).reason,'minute_conflict');
  assert.equal(f.h.read().rev,2);
  assert.equal(f.write([{...sample(M),secret:'not allowed'}]).reason,'invalid');
  assert.equal(f.write([{...sample(M),pvW:'0'}]).reason,'invalid');
  assert.equal(f.write([sample(M+1)]).reason,'invalid');
  assert.equal(f.write([sample(M-121*1440)]).reason,'history_too_old');
  assert.equal(f.write([sample(M)],B).reason,'not_controller');
  const row=f.h.read().rows[0];assert.equal(row.sample.pvW,0);assert.equal(row.sample.dischargeA,null);
});
test('restart, transfer, late backfill and stable revision cursor preserve original provenance',t=>{
  const f=fixture(t);const stream=f.h.streamId;
  assert.equal(f.write([sample(M-1)]).accepted,1);
  const page=f.h.read({limit:1});assert.equal(page.upTo,1);
  f.restart();assert.equal(f.h.streamId,stream);
  f.transfer();assert.equal(f.write([sample(M)],A,1).reason,'not_controller');
  assert.equal(f.write([sample(M-2),sample(M-1)],B,2).accepted,1);
  const after=f.h.read({streamId:stream,after:1});
  assert.equal(after.rows[0].sample.minute,M-2);assert.equal(after.rows[0].by,B);assert.equal(after.rows[0].generation,2);
  assert.equal(f.h.read().rows[0].by,A);
  assert.equal(f.h.read({after:1}).reason,'invalid');
  assert.equal(f.h.read({streamId:'a'.repeat(32),after:1}).reason,'history_stream_changed');
  assert.equal(f.h.read({streamId:stream,after:3}).reason,'history_cursor_invalid');
});
test('torn tail recovers; malformed complete line refuses reads and writes',t=>{
  const f=fixture(t);f.write([sample(M-1)]);
  f.h.close();fs.appendFileSync(f.file,'{"type":"minute-batch-v1"');
  f.restart();assert.equal(f.h.read().rev,1);assert.equal(f.write([sample(M)]).accepted,1);
  f.h.close();fs.appendFileSync(f.file,'{"type":"bogus"}\n');
  f.restart();assert.equal(f.h.read().reason,'history_corrupt');assert.equal(f.write([sample(M)]).reason,'history_corrupt');
});
test('capacity and duplicate retry retain accepted records without silent eviction',t=>{
  const f=fixture(t,{maxRows:1});f.write([sample(M-1)]);
  assert.equal(f.write([sample(M)]).reason,'history_full');
  assert.equal(f.write([sample(M-1)]).duplicates,1);
  f.restart();assert.equal(f.h.read().rev,1);
});
test('real HTTP route authenticates every read and accepts batches only from current healthy master',async t=>{
  const dir=fs.mkdtempSync(path.join(os.tmpdir(),'minute-http-'));
  const a=new Authority({now:()=>T,mono:()=>T});
  const ma=a.enroll(A),vb=a.enroll(B);
  a.heartbeat(A,a.generation);
  const h=new MinuteHistory({file:path.join(dir,'history.jsonl'),now:()=>T,
    isController:(id,g)=>id===a.controllerId&&g===a.generation&&a.status().controllerHealthy});
  const {server}=create({apiKey:null,passcodeHash:hashPasscode('abcdef'),authority:a,history:h});
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
  t.after(async()=>{server.closeAllConnections();await new Promise(resolve=>server.close(resolve));h.close();a.close();fs.rmSync(dir,{recursive:true,force:true});});
  const base='http://127.0.0.1:'+server.address().port;
  async function call(route,token,body){
    const headers={'Content-Type':'application/json'};if(token)headers['X-Device-Token']=token;
    const r=await fetch(base+route,{method:body?'POST':'GET',headers,body:body?JSON.stringify(body):undefined});
    return {code:r.status,body:await r.json()};
  }
  assert.equal((await call('/api/device/history',null)).code,401);
  const p=await call('/api/device/history',vb.token);assert.equal(p.code,200);
  const body={streamId:p.body.streamId,generation:a.generation,samples:[sample(M-1)]};
  assert.equal((await call('/api/device/history/batch',vb.token,body)).code,403);
  assert.equal((await call('/api/device/history/batch',ma.token,body)).body.accepted,1);
  assert.equal((await call('/api/device/history?after=0&limit=1',vb.token)).body.rows[0].sample.pvW,0);
  const nonce=a.beginTransfer(A,B).nonce;a.acceptTransfer(B,nonce);a.heartbeat(B,a.generation);
  assert.equal((await call('/api/device/history/batch',ma.token,body)).code,403);
  assert.equal((await call('/api/device/history?after=1',vb.token)).code,400);
  assert.equal((await call('/api/device/history?after=0&after=1',vb.token)).code,400);
  a.revoke(A);assert.equal((await call('/api/device/history',ma.token)).code,401);
});


test('chronological evidence lookup survives backfill, restart and sparse coverage without changing revision order',t=>{
  const f=fixture(t);
  assert.ok(f.write([sample(M-1),sample(M)]).ok);
  for(let i=300;i>0;i-=60){
    const oldest=M-i-2;
    assert.ok(f.write(Array.from({length:60},(_,j)=>sample(oldest+j))).ok);
  }
  const want=[M-1,M];
  const check=()=>{
    assert.deepEqual(f.h.rowsInRange(M-1,M+1).map(r=>r.sample.minute),want);
    assert.equal(f.h.rowsInRange(M-302,M+1).length,302);
    assert.equal(f.h.rowsInRange(M-1441,M+1).length,0);
    assert.deepEqual(f.h.read({limit:2}).rows.map(r=>r.sample.minute),want);
  };
  check();f.restart();check();
});
