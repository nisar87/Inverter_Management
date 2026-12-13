'use strict';
// The server qualifies its own observations and asks for AI advice with NO phone telemetry or phone upload.
const test=require('node:test'), assert=require('node:assert/strict');
const fs=require('fs'),os=require('os'),path=require('path');
const {Authority}=require('../authority');
const {SharedLog}=require('../shared');
const {MinuteHistory}=require('../minute-history');
const {createIntensiveRuntime}=require('../intensive-runtime');
const {DAY}=require('../intensive-campaign');
const {HostAi,HOST_ID,fromVendor,vendorTime}=require('../host-ai');
const T=Date.UTC(2026,11,11), A='phone-master-0001', model='claude-sonnet-5-5';
const reply={schema:'consult-2',interpretation:'More observations are needed.',missingInformation:[],proposals:[],
  conditions:[],benefits:[],drawbacks:[],assumptions:[],principles:[],measurements:[],confidence:'low'};
const pkt=ms=>{const d=new Date(ms+5*3600000),M=['Jan','Feb','Mar','Apr','May','Jun','Jul','Aug','Sep','Oct','Nov','Dec'][d.getUTCMonth()];
  return `Update: ${String(d.getUTCHours()).padStart(2,'0')}:${String(d.getUTCMinutes()).padStart(2,'0')} ${d.getUTCDate()}-${M}-${String(d.getUTCFullYear()).slice(2)}`;};
function setup(t,{allowance=100000000,failProvider=false}={}){
  const dir=fs.mkdtempSync(path.join(os.tmpdir(),'host-ai-'));
  let now=T, calls=0, fail=failProvider;
  const authority=new Authority({now:()=>now,mono:()=>now});
  const a=authority.enroll(A), generation=authority.generation;
  const hostRef={};
  const phoneOk=(id,g)=>authority.advisoryAuthorityTag(id,g)!=null;
  const shared=new SharedLog({now:()=>now,mono:()=>now,generation:()=>authority.generation,intentGen:()=>authority.intent.gen,isController:phoneOk});
  const history=new MinuteHistory({file:path.join(dir,'minutes'),now:()=>now,isController:(id,g)=>phoneOk(id,g)||!!hostRef.ai?.isHost(id,g)});
  authority.heartbeat(A,generation);
  assert.ok(shared.write({deviceId:A,generation,opId:'equip-initial-0001',type:'equipment.epoch',payload:{kind:'inverter',epochId:'a'.repeat(32),reason:'initial',atMs:now}}).ok);
  const file=path.join(dir,'campaign');
  const env={INTENSIVE_LIVE_ENABLED:'1',INTENSIVE_LEDGER_FILE:file,ANTHROPIC_API_KEY:'fake-claude-for-test',
    CLAUDE_MODEL:model,CLAUDE_INPUT_USD_PER_MTOK:'2',CLAUDE_OUTPUT_USD_PER_MTOK:'10'};
  const rt=createIntensiveRuntime({env,installation:'test-installation',history,now:()=>now,openAiConfigured:false,defaultFile:file,markerFile:path.join(dir,'marker'),
    fetchImpl:async()=>{calls++;if(fail)return new Response('{}',{status:500});
      return new Response(JSON.stringify({type:'message',model,stop_reason:'end_turn',content:[{type:'text',text:JSON.stringify(reply)}],usage:{input_tokens:500,output_tokens:100}}),{status:200});}});
  const poller={latest:null};
  const host=new HostAi({authority,shared,history,intensive:rt,poller,now:()=>now});
  hostRef.ai=host;
  const reserve=rt.ownerStatus().setup.minimumReservationMicroUsd;
  const margin=1000000;
  rt.authorize({ownerAuthorized:true,firstCampaignConfirmed:true,eligibleCreditConfirmed:true,creditOnlyConfirmed:true,confirmedStandardPricing:true,
    model,inputUsdPerMTok:2,outputUsdPerMTok:10,allowanceMicroUsd:allowance==='tight'?margin+reserve+100:allowance,marginMicroUsd:margin,creditExpiresAt:T+30*DAY,returnOpenAi:false});
  // A fresh vendor reading, as the poller stores it. NO phone telemetry and NO phone history are written anywhere.
  const reading=(over={})=>{poller.latest={fetchedAt:now,data:{PV_Watt:'0',Output_Load_W:'700',Batt_Volt:'24.8',AC_Volt:'230.1',Last_Update:pkt(now),...over}};};
  t.after(()=>{rt.close();history.close();fs.rmSync(dir,{recursive:true,force:true});});
  return {host,rt,history,poller,authority,shared,reading,fail:v=>{fail=v;},advance:n=>{now+=n;},get now(){return now;},get calls(){return calls;}};
}
const step=async(f,ms=60000)=>{f.advance(ms);f.reading();return f.host.tick();};

test('vendor text becomes one honest minute sample; unknown is null and the update time sets the age',()=>{
  const at=T+60000*5;
  const {sample,status}=fromVendor({PV_Watt:'1200 W',Output_Load_W:'650',Batt_Volt:'25.1',Inv_Temp:'41.5 / 39',AC_Volt:'abc',Last_Update:pkt(at-60000)},at,300);
  assert.equal(sample.pvW,1200);assert.equal(sample.loadW,650);assert.equal(sample.battV,25.1);assert.equal(sample.acV,null);
  assert.deepEqual(sample.temps,[41.5,39]);assert.equal(status.updateAgeMin,1);
  assert.equal(vendorTime('Update: 05:00 11-Dec-26',300),T);
  assert.equal(fromVendor({},at,300).status.updateAgeMin,-1);
});

test('with only server data a consultation is made, paid for and journaled',async t=>{
  const f=setup(t);
  f.reading();
  assert.equal(f.calls,0);
  const r=await f.host.tick();                               // one server tick: row written, observation qualified, advice asked
  assert.equal(r,'routine:ok');
  assert.equal(f.calls,1);
  const s=f.rt.status();
  assert.ok(s.consumedMicroUsd>0&&s.consumedMicroUsd<f.rt.ownerStatus().setup.minimumReservationMicroUsd);
  assert.equal(s.reservedMicroUsd,0);
  const rows=f.history.rowsInRange(Math.floor(T/60000),Math.floor(T/60000)+10);
  assert.ok(rows.length>=1&&rows.every(x=>x.by===HOST_ID));
  assert.equal(f.shared.currentTelemetry()?.by??null,null);  // no phone telemetry was ever needed
});

test('the same evidence is not paid for twice and routine asks keep to the 30 minute slot',async t=>{
  const f=setup(t);f.reading();
  assert.equal(await f.host.tick(),'routine:ok');
  for(let i=0;i<10;i++)await step(f);                        // ten more minutes, same readings
  assert.equal(f.calls,1);
  f.advance(31*60000);f.reading();                            // next 30 minute slot: allowed again, but never twice inside one
  assert.equal(await f.host.tick(),'routine:ok');
  assert.equal(f.calls,2);
  await step(f);
  assert.equal(f.calls,2);
});

test('stale or missing vendor data never triggers a call',async t=>{
  const f=setup(t);
  assert.equal(await f.host.tick(),'stale_data');            // nothing polled yet
  f.reading();f.advance(3*60000);                            // the reading is now three minutes old
  assert.equal(await f.host.tick(),'stale_data');
  f.reading({Last_Update:pkt(T-3600000)});                    // vendor says its own report is an hour old
  await f.host.tick();
  assert.equal(f.calls,0);
});

test('a provider failure is not retried every minute',async t=>{
  const f=setup(t,{failProvider:true});f.reading();
  const r=await f.host.tick();
  assert.equal(r,'routine:provider_error');
  assert.equal(f.calls,1);
  for(let i=0;i<5;i++)await step(f);
  assert.equal(f.calls,1);
});

test('when the allowance cannot cover another safe request the campaign stops and no more calls are made',async t=>{
  const f=setup(t,{allowance:'tight'});f.reading();
  assert.equal(await f.host.tick(),'routine:ok');
  f.advance(31*60000);f.reading();
  const r=await f.host.tick();
  assert.match(r,/routine:insufficient_safe_reserve|campaign/);
  const calls=f.calls;
  for(let i=0;i<5;i++)await step(f,31*60000);
  assert.equal(f.calls,calls);
  assert.equal(f.rt.status().state,'complete');
});

test('the host identity is accepted only for the current controller generation',t=>{
  const f=setup(t);
  assert.equal(f.host.isHost(HOST_ID,f.authority.generation),true);
  assert.equal(f.host.isHost(HOST_ID,f.authority.generation+1),false);
  assert.equal(f.host.isHost('phone-master-0001',f.authority.generation),false);
  assert.equal(f.history.append('someone-else-0001',{streamId:f.history.streamId,generation:f.authority.generation,samples:[{minute:1,acV:null,acHz:null,outV:null,loadVA:null,loadW:1,loadPct:null,battV:24,chargeA:null,dischargeA:null,reportedSoc:null,pvV:null,pvW:0,temps:null,mode:null,faultCode:null}]}).reason,'not_controller');
});
