'use strict';
const test=require('node:test'),assert=require('node:assert/strict');
const {createVendorReadBreaker}=require('../breaker-readback');
const mk=(l,now=1_000_000)=>createVendorReadBreaker({getLatest:()=>l,now:()=>now});
test('grid volts present means closed, absent means open, source is never cloud',async()=>{
  const a=await mk({fetchedAt:990_000,data:{AC_Volt:'241.9 V'}})();assert.equal(a.closed,true);assert.equal(a.ageMs,10_000);assert.notEqual(a.source,'cloud');
  assert.equal((await mk({fetchedAt:990_000,data:{AC_Volt:'0 V'}})()).closed,false);
});
test('stale, missing or unreadable readings are errors, never a guess',async()=>{
  await assert.rejects(mk({fetchedAt:1,data:{AC_Volt:'240'}})());
  await assert.rejects(mk(null)());
  await assert.rejects(mk({fetchedAt:999_000,data:{}})());
  await assert.rejects(mk({fetchedAt:2_000_000,data:{AC_Volt:'240'}})());
});
