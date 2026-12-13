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
function setup(t,{allowance=100000000,failProvider=false,skew=0}={}){
  const dir=fs.mkdtempSync(path.join(os.tmpdir(),'host-ai-'));
  let now=T+skew, calls=0, fail=failProvider;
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

// ---- Realistic cadence -------------------------------------------------------------------------------------------
// The real vendor publishes a new report about every 5 minutes. The server polls every minute and sees that report
// 0 to 4 minutes after its own "Update:" stamp. A report must still qualify, once, and not be counted as many minutes.
const cadence=async(f,minutes,{every=5,phase=0}={})=>{
  const out=[];
  for(let m=0;m<minutes;m++){
    if(m>0)f.advance(60000);
    // phase = how many minutes the very first poll lags behind the vendor's newest report
    const stamp=Math.floor((f.now-60000*0)/60000)*60000-((m+phase)%every)*60000;   // time of the vendor's newest report
    f.poller.latest={fetchedAt:f.now,data:{PV_Watt:String(100+Math.floor((m+phase)/every)*10),Output_Load_W:'700',Batt_Volt:'24.8',AC_Volt:'230.1',Last_Update:pkt(stamp)}};
    out.push(await f.host.tick());
  }
  return out;
};

test('a 5 minute vendor cadence still gets a real answer within a few minutes',async t=>{
  const f=setup(t);
  const out=await cadence(f,12);
  assert.ok(f.calls>=1,'no consultation in 12 minutes: '+out.join(','));
  assert.ok(out.slice(0,8).some(x=>x==='routine:ok'),'first answer later than 8 minutes: '+out.join(','));
});

test('one vendor report is one minute of history, not one per poll',async t=>{
  const f=setup(t);
  await cadence(f,12);
  const rows=f.history.rowsInRange(Math.floor(T/60000)-5,Math.floor(T/60000)+13).filter(r=>r.by===HOST_ID);
  assert.deepEqual(rows.map(r=>r.sample.minute-Math.floor(T/60000)),[0,5,10]);   // stamped at the vendor's own time
});

test('a vendor that stops updating stops consultations',async t=>{
  const f=setup(t);
  await cadence(f,12);
  const before=f.calls;
  for(let i=0;i<40;i++){f.advance(60000);f.poller.latest={fetchedAt:f.now,data:{PV_Watt:'150',Output_Load_W:'700',Batt_Volt:'24.8',Last_Update:pkt(T+10*60000)}};await f.host.tick();}
  assert.equal(f.calls,before);                                     // the newest report is now 40+ minutes old
});

test('the failure reason is logged, repeated at most every ten minutes',async t=>{
  const f=setup(t);
  const lines=[];f.host.log=m=>lines.push(m);
  f.poller.latest={fetchedAt:f.now,data:{PV_Watt:'0',Output_Load_W:'700',Batt_Volt:'24.8',Last_Update:pkt(T-3600000)}};
  for(let i=0;i<25;i++){await f.host.tick();f.advance(60000);f.poller.latest={...f.poller.latest,fetchedAt:f.now};}
  assert.equal(f.calls,0);
  assert.ok(lines.length>=2&&lines.length<=4,'lines='+lines.length);
  assert.ok(lines.every(l=>/host-ai /.test(l)&&/vendor_report_is_\d+_min_old|stale|no_/.test(l)),lines.join(' | '));
});

test('a start in the middle of a minute and a first poll that lags 3 minutes still gets an answer',async t=>{
  const f=setup(t,{skew:21000});
  const out=await cadence(f,15,{phase:3});
  assert.ok(f.calls>=1,'no consultation in 15 minutes: '+out.join(','));
  assert.ok(out.indexOf('routine:ok')<=9,'answer after '+out.indexOf('routine:ok')+' minutes: '+out.join(','));
});

test('"not yet" does not use up the 30 minute slot',async t=>{
  const f=setup(t,{skew:21000});
  const out=await cadence(f,6);
  assert.ok(out.includes('routine:ok'),out.join(','));
});
