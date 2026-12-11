'use strict';
// LAI-11: knowledge rows replicate through the shared log: controller only, newest copy wins, bounded, repeat is idempotent.
const test = require('node:test');
const assert = require('node:assert/strict');
const { SharedLog } = require('../shared');
const A = 'phone-master-0001', B = 'phone-viewer-0002';
function log() { return new SharedLog({ file: null, generation: () => 1, intentGen: () => 1, isController: (id, g) => id === A && g === 1 }); }
const row = (updatedAt, extra = {}) => ({ table: 'experience_episode', key: 'inst|NIGHT_PLAN|1', updatedAt, row: { episodeKey: 'inst|NIGHT_PLAN|1', outcomeStatus: 'PENDING', ...extra } });

test('only the controller writes knowledge; a newer copy replaces an older one, never the reverse', () => {
  const l = log();
  assert.equal(l.write({ deviceId: B, generation: 1, opId: 'k-b-000001', type: 'knowledge.row', payload: row(1) }).ok, false);
  assert.ok(l.write({ deviceId: A, generation: 1, opId: 'k-a-000001', type: 'knowledge.row', payload: row(1) }).ok);
  assert.ok(l.write({ deviceId: A, generation: 1, opId: 'k-a-000001', type: 'knowledge.row', payload: row(1) }).ok);                    // repeated delivery
  assert.ok(l.write({ deviceId: A, generation: 1, opId: 'k-a-000002', type: 'knowledge.row', payload: row(5, { outcomeStatus: 'OBSERVED' }) }).ok);
  assert.equal(l.write({ deviceId: A, generation: 1, opId: 'k-a-000003', type: 'knowledge.row', payload: row(3) }).reason, 'stale_revision');
  assert.equal(l.write({ deviceId: A, generation: 1, opId: 'k-a-000004', type: 'knowledge.row', payload: { ...row(9), table: 'telemetry' } }).ok, false);
  assert.equal(l.write({ deviceId: A, generation: 1, opId: 'k-a-000005', type: 'knowledge.row', payload: { ...row(9), row: { big: 'x'.repeat(30_000) } } }).ok, false);
});


test('equal-time different knowledge copies are conflicts; terminal outcomes cannot regress',()=>{
  const l=log();
  const put=(op,p)=>l.write({deviceId:A,generation:1,opId:op,type:'knowledge.row',payload:p});
  assert.ok(put('knowledge-v2-01',row(5,{outcomeStatus:'OBSERVED'})).ok);
  assert.equal(put('knowledge-v2-02',row(5,{outcomeStatus:'VERIFIED'})).reason,'knowledge_revision_conflict');
  assert.equal(put('knowledge-v2-03',row(6,{outcomeStatus:'PENDING'})).reason,'knowledge_revision_regression');
  assert.ok(put('knowledge-v2-04',row(7,{outcomeStatus:'VERIFIED'})).ok);
  assert.equal(put('knowledge-v2-05',row(6)).reason,'stale_revision');
});


test('newer timestamps cannot replace another installation or rewrite a principle revision',()=>{
  const l=log();
  const put=(op,p)=>l.write({deviceId:A,generation:1,opId:op,type:'knowledge.row',payload:p});
  const original={table:'knowledge_item',key:'night-plan-hypothesis@1',updatedAt:5,row:{
    installation:'site-a',knowledgeKey:'night-plan-hypothesis',revision:1,scope:'EQUIPMENT',equipmentEpoch:'battery-a',
    topic:'night',statement:'Learned margin',parameters:'{"demandMarginFactor":1.2,"extraReservePct":3}',
    applicability:'{}',origin:'AI',createdAt:1,updatedAt:5,status:'SIMULATION_TESTED',
    provenance:'{"provider":"anthropic","receipt":"fixture","statusNote":"initial"}',support:0,contradict:0,current:1}};
  assert.ok(put('immutable-01',original).ok);
  function update(n,patch){return {...original,updatedAt:n,row:{...original.row,updatedAt:n,...patch}};}
  assert.equal(put('immutable-02',update(6,{installation:'site-b'})).reason,'knowledge_identity_conflict');
  assert.equal(put('immutable-03',update(7,{parameters:'{"demandMarginFactor":1.6,"extraReservePct":3}'})).reason,'knowledge_identity_conflict');
  assert.equal(put('immutable-04',update(8,{provenance:'{"provider":"openai","receipt":"fixture"}'})).reason,'knowledge_identity_conflict');
  assert.equal(put('immutable-05',update(4,{equipmentEpoch:'battery-b'})).reason,'knowledge_identity_conflict');
  const accepted=update(9,{support:1,status:'OBSERVED',provenance:'{"receipt":"fixture","provider":"anthropic","statusNote":"observed"}'});
  assert.ok(put('immutable-06',accepted).ok);
  assert.equal(JSON.parse(l.upserts.get('knowledge.row|knowledge_item|'+original.key).c).row.support,1);
  const legacy=row(1,{installation:'standalone'});
  assert.ok(put('immutable-07',legacy).ok);
  assert.equal(put('immutable-08',row(2,{installation:'site-a'})).reason,'knowledge_identity_conflict');
  assert.equal(JSON.parse(l.upserts.get('knowledge.row|experience_episode|'+legacy.key).c).row.installation,'standalone');
});
