'use strict';
const test=require('node:test'),assert=require('node:assert/strict');
const {detectEvents}=require('../intensive-events');
const M=30000000,T=M*60000, A='phone-a';
function detect(samples,patch={}){
  const rows=samples.map((s,i)=>({by:A,generation:1,receivedAt:T+i*60000,sample:{minute:M+i,acV:null,loadW:null,pvW:null,battV:null,dischargeA:null,...s}}));
  const history={reason:()=>null,rowsInRange:(lo,hi)=>rows.filter(r=>r.sample.minute>=lo&&r.sample.minute<hi)};
  return detectEvents({history,id:A,generation:1,now:T+(samples.length-1)*60000,
    qualifiedAt:T+(samples.length-1)*60000,fromMs:T,campaignId:'campaign',equipmentEpoch:'epoch',...patch});
}
test('null and one-minute transients are not grid events; consecutive zero is measured absence',()=>{
  assert.equal(detect([{acV:null},{acV:null},{acV:230},{acV:230}]).length,0);
  assert.equal(detect([{acV:0},{acV:0},{acV:230},{acV:0}]).length,0);
  assert.equal(detect([{acV:230},{acV:230},{acV:0},{acV:0}])[0].type,'GRID_LOSS');
  assert.equal(detect([{acV:0},{acV:0},{acV:230},{acV:230}],{generation:2}).length,0);
});
test('material load, PV and discharge-voltage changes remain descriptive; event keys are stable',()=>{
  const before={loadW:500,pvW:2000,battV:25,dischargeA:0};
  const after={loadW:1200,pvW:700,battV:23.8,dischargeA:10};
  const rows=[before,before,after,after];
  const events=detect(rows);
  assert.deepEqual(events.map(e=>e.type),['LOAD_STEP_UP','BATTERY_VOLTAGE_DECLINE','PV_DROP']);
  assert.deepEqual(detect([...rows,after]).map(e=>e.key),events.map(e=>e.key));
  assert.equal(detect(rows,{fromMs:T+60000}).length,0);
  assert.ok(!detect([before,before,{...after,dischargeA:null},{...after,dischargeA:null}]).some(e=>e.type==='BATTERY_VOLTAGE_DECLINE'));
});
