'use strict';
const test=require('node:test'),assert=require('node:assert');
const {LoadLog,heavyEpisodes,report}=require('../load-events');
const M=60000,T0=1_800_000_000_000;
const mk=(loads)=>loads.map((l,i)=>({t:T0+i*M,load:l,pv:0}));
test('finds start, length and peak of heavy periods',()=>{
  const e=heavyEpisodes(mk([500,2000,2500,1800,400,400,400,400,400,400,400,3000,3100,300]),1500);
  assert.equal(e.length,2);assert.equal(e[0].minutes,3);assert.equal(e[0].peakW,2500);assert.equal(e[0].start,T0+M);
  assert.equal(e[1].minutes,2);
});
test('a one-minute spike is ignored, a short dip does not split a period',()=>{
  assert.equal(heavyEpisodes(mk([500,2000,500,500,500,500,500,500,500]),1500).length,0);
  assert.equal(heavyEpisodes(mk([2000,2000,900,2000,2000]),1500).length,1);
});
test('report keeps peaks when thinning and reads bounds safely',()=>{
  const log=new LoadLog({now:()=>T0+2000*M});
  for(let i=0;i<1000;i++)log.add(T0+i*M,i===800?4000:600,100);
  const r=report(log,{hours:'junk',thresholdW:'x'});
  assert.equal(r.hours,24);assert.equal(r.thresholdW,1500);assert.ok(r.points.length<=300);
  assert.equal(Math.max(...r.points.map(p=>p.load)),4000);
  assert.equal(r.hourly.length,24);
});
test('ignores bad samples and backwards time',()=>{
  const log=new LoadLog({now:()=>T0+10*M});
  log.add(T0,NaN,1);log.add(T0,100,1);log.add(T0-5,100,1);log.add(T0+M,-3,1);
  assert.equal(log.points.length,1);
});
test('30 and 60 minute slots give average, peak and kWh',()=>{
  const {buckets}=require('../load-events');
  const b=buckets(mk(Array.from({length:60},(_,i)=>i<30?1000:2000)),60);
  const total=b.reduce((a,x)=>a+x.kwh,0);
  assert.ok(Math.abs(total-1.5)<0.05);
  assert.equal(Math.max(...b.map(x=>x.peakW)),2000);
  assert.ok(buckets(mk([1000,1000]),30).length>=1);
});
test('series keeps every vendor field, averaged into slots, and ignores junk',()=>{
  const {series,pickRow}=require('../load-events');
  const row=pickRow({AC_Volt:'241.9 V',Output_Load_W:'272 W',Evil:'9',PV_Watt:'bad'});
  assert.deepEqual(row,{AC_Volt:241.9,Output_Load_W:272});
  const log=new LoadLog({now:()=>T0+10*M});
  for(let i=0;i<10;i++)log.add(T0+i*M,100+i,0,{Output_Load_W:String(100+i),Batt_Volt:'27.0 V'});
  const s=series(log.between(T0,T0+9*M),5);
  assert.ok(s.length<=5&&s.length>=1);assert.equal(s[0].Batt_Volt,27);
});
