'use strict';
const test=require('node:test'),assert=require('node:assert/strict');
const {TYPE,detectRecovery,MAX_AGE}=require('../intensive-recovery');
const {validEvent}=require('../intensive-events');
const {sanitizeConsultation}=require('../ai-advisor');
const MIN=60000,M=30000000,T=M*MIN,A='phone-a';
function fixture(){
  const rows=Array.from({length:60},(_,i)=>({by:A,generation:1,receivedAt:T+i*MIN,
    sample:{minute:M+i,acV:i<30?0:230,chargeA:0,dischargeA:i<30?12:4}}));
  const history={reason:()=>null,rowsInRange:(lo,hi)=>rows.filter(r=>r.sample.minute>=lo&&r.sample.minute<hi)};
  return {rows,history,id:A,generation:1,now:T+59*MIN,qualifiedAt:T+59*MIN,fromMs:T,campaignId:'c',equipmentEpoch:'epoch'};
}
test('only a complete sustained measured outage and continued net discharge after return create a follow-up',()=>{
  const f=fixture(),e=detectRecovery(f)[0];
  assert.equal(e.type,TYPE);assert.equal(e.atMs,T+59*MIN);assert.equal(e.before,12);assert.equal(e.after,4);
  assert.equal(e.beforeNetMinutes,30);assert.equal(e.afterNetMinutes,30);assert.equal(validEvent(e),true);
  f.rows.push({...f.rows[59],receivedAt:T+60*MIN,sample:{...f.rows[59].sample,minute:M+60}});
  assert.equal(detectRecovery({...f,now:T+60*MIN,qualifiedAt:T+60*MIN})[0].key,e.key);
  assert.equal(detectRecovery({...f,fromMs:T+MIN}).length,0);
  assert.equal(detectRecovery({...f,generation:2}).length,0);
  assert.equal(detectRecovery({...f,now:f.now+MAX_AGE+1,qualifiedAt:f.now+MAX_AGE}).length,0);
  assert.equal(detectRecovery({...f,now:f.now+121000}).length,0);
});
test('normal charging, transient return, indeterminate grid, missing current, late and duplicate samples cannot qualify',()=>{
  for(const patch of [
    f=>f.rows.slice(30).forEach(r=>r.sample.chargeA=8),
    f=>f.rows[40].sample.acV=0,
    f=>f.rows[10].sample.acV=null,
    f=>f.rows[45].sample.chargeA=null,
    f=>f.rows[45].sample.dischargeA=null,
    f=>f.rows[2].receivedAt+=121000,
    f=>f.rows.push({...f.rows[10]}),
    f=>f.rows.splice(40,1),
    f=>f.rows[15].generation=2,
    f=>f.rows.slice(30,37).forEach(r=>r.sample.dischargeA=0),
    f=>f.rows[59].sample.chargeA=500
  ]){
    const f=fixture();patch(f);assert.equal(detectRecovery(f).length,0);
  }
});
test('event schema enforces complete-window counts and rejects fabricated or irrelevant fields',()=>{
  const e=detectRecovery(fixture())[0];
  const evidence={eventType:e.type,eventBefore:e.before,eventAfter:e.after,eventBeforeNetMinutes:30,eventAfterNetMinutes:30,observedMinutes:30};
  const req={schema:'consult-2',trigger:'CAMPAIGN_EVENT',evidence};
  assert.equal(sanitizeConsultation(req,true).evidence.eventAfterNetMinutes,30);
  assert.equal(sanitizeConsultation({...req,evidence:{...evidence,eventAfterNetMinutes:23}},true),null);
  assert.equal(sanitizeConsultation({...req,evidence:{...evidence,eventAfter:0}},true),null);
  assert.equal(sanitizeConsultation(req,false),null);
  assert.equal(validEvent({...e,upperKwh:1}),false);
});
