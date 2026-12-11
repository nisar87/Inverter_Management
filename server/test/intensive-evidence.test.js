'use strict';
const test=require('node:test'),assert=require('node:assert/strict');
const {contextEvidence,equipmentBoundary,currentBattery,phoneEvidence}=require('../intensive-evidence');
const M=30000000,T=M*60000;
function fixture(samples,opts={}){
  const rows=samples.map(([offset,patch,meta={}])=>({by:'controller',generation:1,receivedAt:T+offset*60000,
    sample:{minute:M+offset,loadW:null,pvW:null,battV:null,chargeA:null,dischargeA:null,acV:null,...patch},...meta}));
  const shared={equipment:new Map([['inverter',{atMs:T}]]),upserts:new Map()};
  const history={reason:()=>null,rowsInRange:(lo,hi)=>rows.filter(r=>r.sample.minute>=lo&&r.sample.minute<hi)};
  const context={history,shared,id:'controller',generation:1,installation:'house',startedAt:T,qualifiedAt:T+5*60000,now:T+5*60000,...opts};
  return {context,shared};
}
test('missing minutes and missing values never become measured zeros; old writer and later receipts excluded',()=>{
  const f=fixture([[0,{loadW:1200,acV:0,dischargeA:10}],[1,{loadW:1200,acV:0}],
    [3,{pvW:0,acV:0}],[4,{acV:45,battV:24.6}],[5,{acV:230,chargeA:0}],
    [2,{loadW:99999},{generation:2}],[2,{loadW:99999},{receivedAt:T+6*60000}]]);
  const e=contextEvidence(f.context);
  assert.equal(e.contextWindowMinutes,6);assert.equal(e.contextLoadMinutes,2);assert.equal(e.contextLoadSampleKwh,0.04);
  assert.equal(e.contextPvMinutes,1);assert.equal(e.contextPvSampleKwh,0);assert.equal(e.contextCoincidentMinutes,0);
  assert.equal(e.contextGridAbsentMinutes,3);assert.equal(e.contextGridIndeterminateMinutes,1);
  assert.equal(e.contextLongestGridAbsentRunMinutes,2);assert.equal(e.contextGridPresentChargeSampleAh,0);
  assert.equal(e.contextGridAbsentDischargeSampleAh,0.167);
  const noCharge=contextEvidence(fixture([[5,{loadW:1}]]).context);
  assert.equal(noCharge.contextChargeMinutes,0);assert.equal(noCharge.contextChargeSampleAh,undefined);
});
test('battery replacement clamps context and malformed equipment metadata fails closed',()=>{
  const f=fixture([[0,{loadW:10000,acV:0}],[5,{loadW:100,battV:24.6}]]);
  f.shared.upserts.set('knowledge.row|equipment_profile|new',{c:JSON.stringify({row:{kind:'battery',installation:'house',epochId:'new',retiredAt:null,startedAt:T+4*60000}})});
  assert.equal(equipmentBoundary(f.shared,'house'),T+4*60000);
  const e=contextEvidence(f.context);assert.equal(e.contextWindowMinutes,2);assert.equal(e.contextLoadMinutes,1);
  assert.equal(e.contextLoadP90W,100);assert.equal(e.contextGridMinutes,0);
  f.shared.upserts.set('knowledge.row|equipment_profile|new',{c:'{"row":{"kind":"battery","installation":"house"}}'});
  assert.equal(contextEvidence(f.context),null);
});
test('server owns all observed, event and review evidence namespaces',()=>{
  assert.deepEqual(phoneEvidence({contextChargeSampleAh:2,observedMinutes:1,eventType:'GRID_RETURN',reviewDay:1,planningForecastLowKwh:2}),{planningForecastLowKwh:2});
});

test('finance projection namespace is also server-owned',()=>{
  assert.deepEqual(phoneEvidence({financeHighKwh:1,financeTypicalBasePkr:0,planningNightHours:4}),{planningNightHours:4});
});

test('foreign, unbound and retired batteries cannot alter the bound equipment window',()=>{
  const f=fixture([[0,{loadW:1000}],[5,{loadW:200}]]);
  const put=(epoch,installation,startedAt,retiredAt=null)=>f.shared.upserts.set('knowledge.row|equipment_profile|'+epoch,
    {c:JSON.stringify({row:{epochId:epoch,installation,kind:'battery',startedAt,retiredAt}})});
  put('foreign','other',T+5*60000);
  put('unbound',undefined,T+5*60000);
  put('retired','house',T+4*60000,T+5*60000);
  assert.equal(equipmentBoundary(f.shared,'house'),T);
  assert.equal(contextEvidence(f.context).contextLoadMinutes,2);
  put('current','house',T+4*60000);
  assert.equal(currentBattery(f.shared,'house').profile.epochId,'current');
  assert.equal(equipmentBoundary(f.shared,'house'),T+4*60000);
  assert.equal(contextEvidence(f.context).contextLoadMinutes,1);
  put('ambiguous','house',T+5*60000);
  assert.equal(currentBattery(f.shared,'house').ok,false);
  assert.equal(contextEvidence(f.context),null);
});
