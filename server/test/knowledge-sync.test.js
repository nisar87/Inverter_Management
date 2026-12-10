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
