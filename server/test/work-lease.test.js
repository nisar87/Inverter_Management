'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const { Authority, WORK_LEASE_MS, COLLECTOR_QUIET_MS } = require('../authority');
const A='phone-A-0001', B='phone-B-0002';
function boot(){
  const clock={t:1000000, wall:Date.UTC(2026,11,9)};
  const a=new Authority({now:()=>clock.wall,mono:()=>clock.t});
  const first=a.enroll(A);a.enroll(B);a.heartbeat(A,a.generation);
  return {a,clock,first};
}
const lease=(a,id=A)=>a.workLease(id,a.generation);
test('work lease requires current healthy master and is independent of manual intent',()=>{
  const {a,clock}=boot();
  assert.equal(lease(a,B).reason,'not_controller');
  assert.equal(a.workLease(A,a.generation-1).reason,'not_controller');
  assert.equal(lease(a).validMs,WORK_LEASE_MS);
  assert.equal(lease(a).vendorWaitMs,COLLECTOR_QUIET_MS);
  clock.t+=COLLECTOR_QUIET_MS;
  assert.equal(lease(a).reason,'authority_unhealthy');
  a.heartbeat(A,a.generation);
  a.submitIntent({deviceId:B,opId:'op-manual-01',mode:'KEEP_OFF',expectedGen:0});
  assert.equal(lease(a).vendorWaitMs,0);
});
test('transfer fences old collector and new master gets full quiet period',()=>{
  const {a,clock}=boot();lease(a);
  clock.t+=COLLECTOR_QUIET_MS;a.heartbeat(A,a.generation);
  assert.equal(lease(a).vendorWaitMs,0);
  const old=a.generation;
  const nonce=a.beginTransfer(A,B).nonce;
  a.heartbeat(A,a.generation);
  assert.equal(lease(a).reason,'authority_unhealthy');
  assert.ok(a.acceptTransfer(B,nonce).ok);a.heartbeat(B,a.generation);
  assert.equal(a.workLease(A,old).reason,'not_controller');
  assert.equal(lease(a,B).vendorWaitMs,COLLECTOR_QUIET_MS);
  clock.t+=COLLECTOR_QUIET_MS-1;a.heartbeat(B,a.generation);
  assert.equal(lease(a,B).vendorWaitMs,1);
  clock.t++;assert.equal(lease(a,B).vendorWaitMs,0);
});
test('wall jumps cannot shorten quiet period; rotation imposes new quiet period',()=>{
  const {a,clock,first}=boot();lease(a);
  clock.wall+=86400000;assert.equal(lease(a).vendorWaitMs,COLLECTOR_QUIET_MS);
  clock.t+=COLLECTOR_QUIET_MS;a.heartbeat(A,a.generation);assert.equal(lease(a).vendorWaitMs,0);
  const replacement=a.rotate(A);
  assert.equal(a.authenticate(first.token),null);assert.equal(a.authenticate(replacement.token),A);
  assert.equal(lease(a).vendorWaitMs,COLLECTOR_QUIET_MS);
  clock.t--;a.heartbeat(A,a.generation);assert.equal(lease(a).reason,'clock_rollback');
});
test('revoke and new enrollment cannot inherit previous collector permission',()=>{
  const {a}=boot();lease(a);a.revoke(A);
  assert.equal(lease(a).reason,'not_controller');
  assert.ok(a.takeover(B,{acknowledged:true}).ok);a.heartbeat(B,a.generation);
  assert.equal(lease(a,B).vendorWaitMs,COLLECTOR_QUIET_MS);
});
