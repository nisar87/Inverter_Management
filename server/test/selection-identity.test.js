'use strict';
const test=require('node:test');
const assert=require('node:assert/strict');
const {SharedLog}=require('../shared');
const T=Date.UTC(2026,11,9),a='sel-'+'a'.repeat(32),b='sel-'+'b'.repeat(32),c='sel-'+'c'.repeat(32);
function boot(){
  const s=new SharedLog({now:()=>T+100000,generation:()=>1,isController:()=>true});
  let i=0;const put=payload=>s.write({deviceId:'phone-master',generation:1,opId:'op-'+(++i),type:'meter.row',payload});
  const selection=(meter,atMs,selectionId)=>({meter,atMs,selectionId,kind:'selection',value:0,generation:0,periodStart:selectionId});
  const observation=(meter,atMs,generation,selectionId)=>({meter,atMs,generation,selectionId,kind:'observation',value:1000});
  return {s,put,selection,observation};
}
test('portable selection identity is immutable and A-B-A has three distinct intervals',()=>{
  const {put,selection,observation}=boot();
  assert.ok(put(selection(0,T,a)).ok);assert.ok(put(selection(1,T+1000,b)).ok);assert.ok(put(selection(0,T+2000,c)).ok);
  assert.equal(put(selection(1,T,a)).reason,'fact_conflict');
  assert.ok(put(observation(0,T+500,T,a)).ok);
  assert.ok(put(observation(0,T+2500,T+2000,c)).ok);
});
test('observation must refer to the exact existing selection and meter',()=>{
  const {put,selection,observation}=boot();
  assert.equal(put(observation(0,T+1000,T,a)).reason,'selection_missing');
  assert.ok(put(selection(0,T,a)).ok);
  assert.equal(put(observation(1,T+1000,T,a)).reason,'selection_mismatch');
  assert.equal(put(observation(0,T+1000,T+1,a)).reason,'selection_mismatch');
  assert.equal(put(observation(0,T-1,T,a)).reason,'invalid');
  assert.ok(put(observation(0,T+1000,T,a)).ok);
});
test('same timestamp distinct confirmations remain distinct for review',()=>{
  const {s,put,selection,observation}=boot();
  assert.ok(put(selection(0,T,a)).ok);assert.ok(put(selection(1,T,b)).ok);
  assert.ok(put(observation(0,T+1000,T,a)).ok);
  assert.ok(put(observation(1,T+1000,T,b)).ok);
  assert.equal(s.read(0).events.filter(e=>e.payload.kind==='selection').length,2);
});
