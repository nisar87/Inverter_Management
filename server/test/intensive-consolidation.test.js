'use strict';
const test=require('node:test'),assert=require('node:assert/strict');
const {buildConsolidation,validConsolidation}=require('../intensive-consolidation');
const {buildReview}=require('../intensive-review');
const {sanitizeConsultation}=require('../ai-advisor');
const {phoneEvidence}=require('../intensive-evidence');
const DAY=86400000,MIN=60000,T=1800000000000;
function fixture(){
  const campaign={startedAt:T,installation:'private-site',reports:new Map(),dailyReviews:new Map()};
  const history={reason:()=>null,rowsInRange:(lo,hi)=>Array.from({length:720},(_,i)=>({receivedAt:T+25*DAY,
    sample:{minute:lo+i,loadW:1000,pvW:500,battV:24.8,chargeA:null,dischargeA:10}}))};
  for(const day of [1,5,7,16,21]){
    const r=buildReview({campaign,history,day,now:T+25*DAY});
    assert.ok(r);campaign.dailyReviews.set(day,r);
  }
  return campaign;
}
test('phase summaries preserve coverage and null missing samples; do not imply complete history',()=>{
  const c=fixture(),v=buildConsolidation(c,21);
  assert.ok(validConsolidation(v));assert.equal(v.length,5);
  assert.deepEqual(v.map(p=>p.archivedDays),[2,1,0,1,1]);
  assert.deepEqual(v.map(p=>p.qualifiedDays),[2,1,0,1,1]);
  assert.equal(v[0].pairedMinutes,1440);assert.equal(v[0].expectedMinutes,2880);
  assert.equal(v[0].loadSampleKwh,24);assert.equal(v[0].pvSampleKwh,12);
  assert.equal(v[0].chargeSampleAh,null);assert.equal(v[0].dischargeSampleAh,240);
  assert.equal(v[2].loadSampleKwh,null);assert.equal(v[2].expectedMinutes,0);
  assert.equal(v[4].completedDays,1);
  assert.ok(!JSON.stringify(v).includes(c.installation));
  assert.equal(buildConsolidation(c,19),null);
  assert.equal(buildConsolidation(c,25),null);
  c.dailyReviews.set(7,{...c.dailyReviews.get(7),day:6});
  assert.equal(buildConsolidation(c,21),null);
});
test('strict bounded sanitizer rejects inconsistent counts and private fields',()=>{
  const v=buildConsolidation(fixture(),20);
  const request={schema:'consult-2',trigger:'CAMPAIGN_DISCOVERY',evidence:{observedMinutes:1,
    observedLoadMeanW:700,observedPvMeanW:100,consolidation:v}};
  assert.deepEqual(sanitizeConsultation(request,true).evidence.consolidation,v);
  assert.equal(sanitizeConsultation(request,false),null);
  for(const patch of [{pairedMinutes:99999},{archivedDays:6},{phase:5},{chargeSampleAh:0},{privateId:'do-not-send'}]){
    const bad=[{...v[0],...patch},...v.slice(1)];
    assert.equal(sanitizeConsultation({...request,evidence:{...request.evidence,consolidation:bad}},true),null);
  }
  assert.deepEqual(phoneEvidence({consolidation:v,consolidationFake:1,planningNightHours:5}),{planningNightHours:5});
});
