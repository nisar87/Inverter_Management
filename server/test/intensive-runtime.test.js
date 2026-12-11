'use strict';
const test=require('node:test'), assert=require('node:assert/strict');
const fs=require('fs'),os=require('os'),path=require('path');
const {Authority}=require('../authority');
const {SharedLog}=require('../shared');
const {MinuteHistory}=require('../minute-history');
const {AiBudget}=require('../ai-budget');
const {AiAdvisor}=require('../ai-advisor');
const {create}=require('../server');
const {hashPasscode}=require('../auth');
const {createIntensiveRuntime,qualifyObservation}=require('../intensive-runtime');
const {DAY}=require('../intensive-campaign');
const T=Date.UTC(2026,11,11), A='phone-master-0001', B='phone-viewer-0002';
const model='claude-sonnet-5-5';
const sample={schema:'consult-2',interpretation:'More observations are needed.',missingInformation:[],proposals:[],
  conditions:[],benefits:[],drawbacks:[],assumptions:[],principles:[],measurements:[],confidence:'low'};
const req={schema:'consult-2',trigger:'UNFAMILIAR',evidence:{nightHighKwh:3,usableKwh:5,uncertaintyPct:10}};
function setup(t){
  const dir=fs.mkdtempSync(path.join(os.tmpdir(),'intensive-runtime-'));
  let now=T, claudeCalls=0, normalCalls=0;
  const authority=new Authority({now:()=>now,mono:()=>now});
  const a=authority.enroll(A), b=authority.enroll(B), generation=authority.generation;
  const isController=(id,g)=>authority.advisoryAuthorityTag(id,g)!=null;
  const shared=new SharedLog({now:()=>now,mono:()=>now,generation:()=>authority.generation,intentGen:()=>authority.intent.gen,isController});
  const history=new MinuteHistory({file:path.join(dir,'minutes'),now:()=>now,isController});
  authority.heartbeat(A,generation);
  assert.ok(shared.write({deviceId:A,generation,opId:'equip-initial-0001',type:'equipment.epoch',payload:{kind:'inverter',epochId:'a'.repeat(32),reason:'initial',atMs:now}}).ok);
  const file=path.join(dir,'campaign');
  const env={INTENSIVE_LIVE_ENABLED:'1',INTENSIVE_LEDGER_FILE:file,ANTHROPIC_API_KEY:'fake-claude-for-test',
    CLAUDE_MODEL:model,CLAUDE_INPUT_USD_PER_MTOK:'2',CLAUDE_OUTPUT_USD_PER_MTOK:'10'};
  const make=(over={})=>createIntensiveRuntime({env:{...env,...over},installation:'test-installation',history,now:()=>now,openAiConfigured:true,
    fetchImpl:async (url,options)=>{
      assert.equal(url,'https://api.anthropic.com/v1/messages');claudeCalls++;
      assert.ok(!JSON.stringify(JSON.parse(options.body)).includes('fake-claude-for-test'));
      return new Response(JSON.stringify({type:'message',model,stop_reason:'end_turn',
        content:[{type:'text',text:JSON.stringify(sample)}],usage:{input_tokens:500,output_tokens:100}}),{status:200});
    },defaultFile:file,markerFile:path.join(dir,'marker')});
  let rt=make();
  const budget=new AiBudget({now:()=>now,capMicroUsd:1000000});
  const advisor=new AiAdvisor({enabled:true,budget,prices:{inputUsdPerMTok:1,outputUsdPerMTok:4},
    provider:{complete:async()=>{normalCalls++;return{text:JSON.stringify(sample),usage:{inputTokens:500,outputTokens:100}};}}});
  const ai={budget,advisor};
  const auth={ownerAuthorized:true,firstCampaignConfirmed:true,eligibleCreditConfirmed:true,creditOnlyConfirmed:true,confirmedStandardPricing:true,
    model,inputUsdPerMTok:2,outputUsdPerMTok:10,allowanceMicroUsd:100000000,marginMicroUsd:1000000,creditExpiresAt:T+30*DAY,returnOpenAi:false};
  const context={authority,shared,history,id:A,credential:a.token,generation};
  function record({status={},reading={},minute=Math.floor(now/60000),historyWrite=true}={}){
    authority.heartbeat(A,generation);
    assert.ok(shared.putTelemetry(A,generation,{atMs:now,status:{oPvW:0,oLoadW:700,oBattV:24.8,
      fetchedAt:now,updateAgeMin:0,lastUpdate:'00:00 11-Dec-26',...status}}).ok);
    if(historyWrite)assert.ok(history.append(A,{streamId:history.streamId,generation,samples:[{minute,acV:null,acHz:null,outV:null,
      loadVA:null,loadW:700,loadPct:null,battV:24.8,chargeA:null,dischargeA:null,reportedSoc:null,pvV:null,pvW:0,temps:null,mode:null,faultCode:null,...reading}]}).ok);
  }
  t.after(()=>{rt?.close();history.close();fs.rmSync(dir,{recursive:true,force:true});});
  return {get rt(){return rt;},marker:path.join(dir,'marker'),ai,authority,shared,history,context,auth,env,file,a,b,record,
    advance:n=>{now+=n;},get calls(){return [claudeCalls,normalCalls];},
    restart:(over={})=>{rt.close();rt=make(over);return rt;}};
}
test('restored credentials alone and incorrect model/credit confirmations cannot authorize',t=>{
  const f=setup(t);
  assert.equal(f.rt.status().state,'not_authorized');
  assert.throws(()=>f.rt.authorize({...f.auth,creditOnlyConfirmed:false}));
  assert.throws(()=>f.rt.authorize({...f.auth,outputUsdPerMTok:9}));
  f.record();assert.equal(f.rt.observe(f.context),false);
  assert.equal(f.rt.status().startedAt,null);
  f.restart({INTENSIVE_LIVE_ENABLED:''});
  assert.equal(f.rt.status().state,'reconciliation_required');
  assert.deepEqual(f.calls,[0,0]);
});
test('qualification requires fresh matching measured history and healthy current authority',async t=>{
  const f=setup(t);f.rt.authorize(f.auth);
  f.record({historyWrite:false});assert.equal(f.rt.observe(f.context),false);
  assert.equal((await f.rt.consult(req,f.context)).status,'no_qualified_observation');
  f.record({status:{updateAgeMin:100}});assert.equal(f.rt.observe(f.context),false);
  f.record({status:{oPvW:5},historyWrite:false});assert.equal(f.rt.observe(f.context),false);
  f.record();assert.equal(f.rt.observe(f.context),true);
  assert.equal(f.rt.status().state,'active');
  const r=await f.rt.consult(req,f.context);assert.equal(r.status,'ok');assert.equal(r.consultation.provider,'anthropic');
  assert.deepEqual(f.calls,[1,0]);
  f.advance(180000);assert.equal(qualifyObservation({...f.context,now:T+180000}),null);
  assert.equal((await f.rt.consult(req,f.context)).status,'not_controller');
});
test('local witness detects removed/rolled-back ledger; credential binding prevents account substitution',t=>{
  const f=setup(t);f.rt.authorize(f.auth);const old=fs.readFileSync(f.file);
  f.record();assert.equal(f.rt.observe(f.context),true);
  f.restart({ANTHROPIC_API_KEY:'different-fake-credential'});
  assert.equal(f.rt.status().state,'reconciliation_required');
  f.restart();assert.equal(f.rt.status().state,'active');
  fs.writeFileSync(f.file,old);f.restart();
  assert.equal(f.rt.status().state,'reconciliation_required');
  assert.equal(f.rt.normalAllowed(),false);
  assert.throws(()=>f.rt.authorize(f.auth));
});
test('owner session, device authority and transition are enforced by the actual HTTP handler',async t=>{
  const f=setup(t);
  const {server}=create({apiKey:null,passcodeHash:hashPasscode('abcdef'),ai:f.ai,authority:f.authority,shared:f.shared,history:f.history,intensive:f.rt});
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
  t.after(()=>{server.closeAllConnections();server.close();});
  const base='http://127.0.0.1:'+server.address().port;
  const call=async (route,body,headers={})=>{
    const r=await fetch(base+route,{method:body===undefined?'GET':'POST',headers:{'Content-Type':'application/json',...headers},
      ...(body===undefined?{}:{body:JSON.stringify(body)})});
    return {code:r.status,body:await r.json()};
  };
  const authDevice={'X-Device-Token':f.a.token},viewer={'X-Device-Token':f.b.token};
  assert.equal((await call('/api/ai/intensive/authorize',f.auth,authDevice)).code,401);
  assert.equal((await call('/api/device/ai/consult',req,viewer)).code,403);
  const login=await call('/api/login',{passcode:'abcdef'});
  assert.equal(login.code,200);
  const owner={Authorization:'Bearer '+login.body.token};
  assert.equal((await call('/api/ai/intensive/status',undefined,viewer)).code,401);
  const setupStatus=await call('/api/ai/intensive/status',undefined,owner);
  assert.equal(setupStatus.code,200);assert.equal(setupStatus.body.setup.canAuthorize,true);
  assert.equal(setupStatus.body.setup.providerCreditVerified,false);assert.equal(setupStatus.body.setup.model,model);
  assert.ok(setupStatus.body.setup.minimumReservationMicroUsd>0);
  assert.equal(JSON.stringify(setupStatus.body).includes('fake-claude-for-test'),false);
  assert.equal((await call('/api/ai/intensive/authorize',{...f.auth,allowanceMicroUsd:1000,marginMicroUsd:0},owner)).code,409);
  assert.equal((await call('/api/ai/intensive/authorize',{...f.auth,returnOpenAi:true},owner)).code,200);
  const before=await call('/api/device/ai/status',undefined,viewer);
  assert.equal(before.body.intensive.state,'awaiting_observation');
  f.record();
  const result=await call('/api/device/ai/consult',req,authDevice);assert.equal(result.code,200);
  assert.equal(result.body.consultation.provider,'anthropic');
  assert.deepEqual(f.calls,[1,0]);
  assert.equal((await call('/api/device/ai/question',{question:'How much energy?'},viewer)).code,409);
  assert.deepEqual(f.calls,[1,0]);
  assert.equal((await call('/api/ai/intensive/stop',{},owner)).code,200);
  const after=await call('/api/device/ai/status',undefined,viewer);
  assert.equal(after.body.intensive.provider,'openai');
  assert.equal((await call('/api/device/ai/consult',{...req,providerMode:'intensive',campaignId:before.body.intensive.campaignId},authDevice)).body.status,'campaign_changed');
  assert.deepEqual(f.calls,[1,0]);
  assert.equal((await call('/api/device/ai/consult',req,authDevice)).code,200);
  assert.deepEqual(f.calls,[1,1]);
  assert.equal((await call('/api/ai/intensive/authorize',f.auth,owner)).code,409);
});
test('completion without separate OpenAI approval remains local only',async t=>{
  const f=setup(t);f.rt.authorize(f.auth);f.record();f.rt.observe(f.context);f.rt.stop();
  assert.equal(f.rt.status().state,'complete');
  assert.equal(f.rt.status().provider,'local');
  assert.equal(f.rt.normalAllowed(),false);
  assert.equal((await f.rt.consult(req,f.context)).status,'complete');
  assert.deepEqual(f.calls,[0,0]);
});

test('deleting both financial files while the process is running cannot recreate spending state',async t=>{
  const f=setup(t);f.rt.authorize(f.auth);f.record();f.rt.observe(f.context);
  fs.unlinkSync(f.file);fs.unlinkSync(f.file+'.witness');
  assert.equal(f.rt.status().state,'reconciliation_required');
  assert.equal((await f.rt.consult(req,f.context)).status,'reconciliation_required');
  assert.deepEqual(f.calls,[0,0]);
  assert.equal(fs.existsSync(f.file),false);
});

test('OpenAI return requires already configured normal provider as well as separate explicit consent',t=>{
  const f=setup(t);f.rt.close();
  const rt=createIntensiveRuntime({env:f.env,installation:'test-installation',history:f.history,now:()=>T,
    defaultFile:f.file,fetchImpl:async()=>{throw Error('must never dispatch');}});
  t.after(()=>rt.close());
  assert.throws(()=>rt.authorize({...f.auth,returnOpenAi:true}));
  rt.authorize(f.auth);
  assert.equal(rt.status().normalAllowed,false);
});

test('campaign discovery uses measured history; normal sanitization never accepts campaign discovery', async t=>{
  const f=setup(t);f.rt.authorize(f.auth);f.record();f.rt.observe(f.context);
  const campaignId=f.rt.status().campaignId;
  const discovery={schema:'consult-2',providerMode:'intensive',campaignId,trigger:'CAMPAIGN_DISCOVERY',
    evidence:{observedLoadMeanW:99999,observedMinutes:30}};
  const result=await f.rt.consult(discovery,f.context);
  assert.equal(result.status,'ok');
  assert.equal(result.consultation.evidence.observedLoadMeanW,700);
  assert.equal(result.consultation.evidence.observedMinutes,1);
  assert.equal(result.consultation.evidence.observedPvMeanW,0);
  assert.equal(result.consultation.evidence.observedBatteryMinV,24.8);
  assert.equal((await f.ai.advisor.consult(discovery)).status,'invalid_request');
  assert.deepEqual(f.calls,[1,0]);
});
test('provider mode and campaign identity prevent stale requests spending the wrong allowance',async t=>{
  const f=setup(t);f.rt.authorize(f.auth);f.record();f.rt.observe(f.context);
  assert.equal((await f.rt.consult({...req,providerMode:'normal'},f.context)).status,'campaign_changed');
  assert.equal((await f.rt.consult({...req,providerMode:'intensive',campaignId:'old-campaign'},f.context)).status,'campaign_changed');
  assert.deepEqual(f.calls,[0,0]);
});


test('daily reviews preserve partial coverage, survive restart and never authorize paid analysis on sparse data',async t=>{
  const f=setup(t);f.rt.authorize(f.auth);f.record();f.rt.observe(f.context);
  f.advance(DAY);f.record();f.rt.observe(f.context);
  const saved=f.rt.reviews();assert.equal(saved.status,'ok');assert.equal(saved.reviews.length,1);
  const r=saved.reviews[0].review;
  assert.equal(r.day,1);assert.equal(r.expectedMinutes,1440);assert.equal(r.pairedMinutes,1);
  assert.equal(r.loadSampleKwh,0.012);assert.equal(r.pvSampleKwh,0);
  assert.equal(r.chargeSampleAh,null);assert.equal(saved.reviews[0].analysis,null);
  const body={schema:'consult-2',trigger:'CAMPAIGN_DAILY_REVIEW',providerMode:'intensive',
    campaignId:f.rt.status().campaignId,reviewDay:1,evidence:{reviewPairedMinutes:1440}};
  assert.equal((await f.rt.consult(body,f.context)).status,'insufficient_coverage');
  assert.deepEqual(f.calls,[0,0]);
  f.restart();assert.deepEqual(f.rt.reviews(),saved);
});

test('completed qualified day gets one separately reserved review and its server evidence survives restart',async t=>{
  const f=setup(t);f.rt.authorize(f.auth);f.record();f.rt.observe(f.context);
  f.advance(DAY);f.record();
  const template=f.history.rows[0].sample;
  for(let i=1;i<=720;i+=60){
    const samples=Array.from({length:60},(_,j)=>({...template,minute:T/60000+i+j}));
    assert.ok(f.history.append(A,{streamId:f.history.streamId,generation:f.context.generation,samples}).ok);
  }
  f.rt.observe(f.context);
  const body={schema:'consult-2',trigger:'CAMPAIGN_DAILY_REVIEW',providerMode:'intensive',
    campaignId:f.rt.status().campaignId,reviewDay:1,evidence:{reviewLoadSampleKwh:999}};
  const answer=await f.rt.consult(body,f.context);
  assert.equal(answer.status,'ok');assert.equal(answer.consultation.reviewDay,1);
  assert.equal(answer.consultation.evidence.reviewPairedMinutes,721);
  assert.equal(answer.consultation.evidence.reviewLoadSampleKwh,8.412);
  assert.deepEqual(f.calls,[1,0]);
  assert.equal((await f.rt.consult(body,f.context)).status,'cached');
  f.restart();assert.equal(f.rt.reviews().reviews[0].analysis.interpretation,sample.interpretation);
  assert.deepEqual(f.calls,[1,0]);
});


test('measured event uses a separate opportunity, cannot be fabricated and remains deduplicated after restart',async t=>{
  const f=setup(t);f.rt.authorize(f.auth);
  f.record({reading:{acV:0}});f.rt.observe(f.context);
  const id=f.rt.status().campaignId;
  const routine=await f.rt.consult(req,f.context);assert.equal(routine.status,'ok');
  const forged={schema:'consult-2',trigger:'CAMPAIGN_EVENT',providerMode:'intensive',campaignId:id,eventKey:'il:'+'a'.repeat(56),evidence:{eventType:'GRID_RETURN',eventBefore:0,eventAfter:230}};
  f.advance(60000);f.record({reading:{acV:0}});f.rt.observe(f.context);
  assert.equal((await f.rt.consult(forged,f.context)).status,'event_not_qualified');
  f.advance(60000);f.record({reading:{acV:230}});f.rt.observe(f.context);
  assert.equal(f.rt.eventOpportunity(f.context),null); // only one after sample
  f.advance(60000);f.record({reading:{acV:232}});f.rt.observe(f.context);
  const event=f.rt.eventOpportunity(f.context);assert.equal(event.type,'GRID_RETURN');
  assert.equal(event.before,0);assert.equal(event.after,231);
  assert.equal(f.rt.eventOpportunity({...f.context,id:B,credential:f.b.token}),null);
  const r=await f.rt.consult({...forged,eventKey:event.key,evidence:{eventType:'PV_DROP',eventBefore:999, eventAfter:0}},f.context);
  assert.equal(r.status,'ok');assert.equal(r.key,event.key);assert.equal(r.consultation.eventType,'GRID_RETURN');
  assert.equal(r.consultation.evidence.eventAfter,231);assert.deepEqual(f.calls,[2,0]);
  f.restart();f.rt.observe(f.context);
  assert.equal(f.rt.eventOpportunity(f.context),null);
  assert.equal((await f.rt.consult({...forged,eventKey:event.key},f.context)).status,'event_not_qualified');
  assert.deepEqual(f.calls,[2,0]);
});


test('read-only receipt pages recover after interruption, completion and restart without spending',async t=>{
  const f=setup(t);f.rt.authorize(f.auth);f.record();f.rt.observe(f.context);
  const campaignId=f.rt.status().campaignId;
  const first=await f.rt.consult(req,f.context);
  assert.equal(first.status,'ok');
  const early=f.rt.receiptPage({campaignId});assert.equal(early.total,1);assert.equal(early.upTo,0);assert.equal(early.more,true);
  f.advance(30*60000);f.record();f.rt.observe(f.context);
  const second=await f.rt.consult({...req,evidence:{...req.evidence,nightHighKwh:4}},f.context);
  assert.equal(second.status,'ok');assert.notEqual(second.key,first.key);
  f.advance(180000);f.rt.stop();
  const page=f.rt.receiptPage({campaignId,limit:1});
  assert.equal(page.status,'ok');assert.equal(page.upTo,1);assert.equal(page.receipts[0].key,first.key);
  assert.equal(page.more,true);assert.equal(page.total,2);
  f.restart();
  const tail=f.rt.receiptPage({campaignId,after:1,limit:1});
  assert.equal(tail.upTo,2);assert.equal(tail.more,false);assert.deepEqual(tail.receipts[0].consultation,second.consultation);
  assert.deepEqual(f.rt.receiptPage({campaignId,limit:1}),page);
  assert.equal(f.rt.receiptPage({campaignId,after:3}).status,'receipt_cursor_invalid');
  assert.equal(f.rt.receiptPage({campaignId:'wrong'}).status,'campaign_changed');
  assert.equal(f.rt.receiptPage({campaignId,limit:9}).status,'invalid_request');
  assert.deepEqual(f.calls,[2,0]);
  const {server}=create({apiKey:null,passcodeHash:hashPasscode('abcdef'),ai:f.ai,authority:f.authority,shared:f.shared,history:f.history,intensive:f.rt});
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
  t.after(()=>{server.closeAllConnections();server.close();});
  const url='http://127.0.0.1:'+server.address().port+'/api/device/ai/intensive/receipts?campaignId='+campaignId;
  assert.equal((await fetch(url)).status,401);
  const viewer=await fetch(url,{headers:{'X-Device-Token':f.b.token}});
  assert.equal(viewer.status,200);assert.equal((await viewer.json()).receipts.length,2);
  assert.equal((await fetch(url+'&after=0&after=1',{headers:{'X-Device-Token':f.a.token}})).status,400);
  assert.deepEqual(f.calls,[2,0]);
});


test('completion report includes partial-day coverage, reconciled spending and immutable evidence across restart',async t=>{
  const f=setup(t);f.rt.authorize({...f.auth,returnOpenAi:true});f.record();f.rt.observe(f.context);
  assert.equal(f.rt.summary().status,'not_complete');
  const reply=await f.rt.consult(req,f.context);assert.equal(reply.status,'ok');
  f.advance(120000);f.record();f.rt.observe(f.context);
  f.advance(60000);f.rt.stop();
  const final=f.rt.summary();assert.equal(final.status,'ok');
  const r=final.report;
  assert.equal(r.elapsedMs,180000);assert.equal(r.daysCompleted,0);
  assert.equal(r.coverage.expectedMinutes,3);assert.equal(r.coverage.pairedMinutes,2);
  assert.equal(r.coverage.loadSampleKwh,0.023);
  assert.equal(r.coverage.pvSampleKwh,0);assert.equal(r.coverage.chargeSampleAh,null);
  assert.equal(r.financial.reconciledMicroUsd,2000);assert.equal(r.financial.recordedResponses,1);
  assert.equal(r.financial.estimatedMicroUsd,0);assert.equal(r.financial.outstandingMicroUsd,0);
  assert.equal(r.financial.reportedTokens.inputTokens,500);
  assert.equal(f.rt.status().normalAllowed,true);
  f.advance(DAY);f.restart();assert.deepEqual(f.rt.summary(),final);
  assert.deepEqual(f.calls,[1,0]);
});

test('campaign stopped before first observation has a truthful empty report',t=>{
  const f=setup(t);f.rt.authorize(f.auth);f.rt.stop();
  const r=f.rt.summary().report;
  assert.equal(r.from,null);assert.equal(r.to,null);assert.equal(r.coverage.expectedMinutes,0);
  assert.equal(r.coverage.loadSampleKwh,null);assert.equal(r.financial.attempts,0);
  assert.deepEqual(f.calls,[0,0]);
});


test('campaign evidence contains bounded observed context, never phone-fabricated missing fields',async t=>{
  const f=setup(t);f.rt.authorize(f.auth);f.record({reading:{acV:0,dischargeA:12}});f.rt.observe(f.context);
  f.advance(60000);f.record({reading:{acV:0,dischargeA:12}});
  f.advance(120000);f.record({reading:{acV:230,chargeA:20}});
  const campaignId=f.rt.status().campaignId;
  const r=await f.rt.consult({schema:'consult-2',trigger:'CAMPAIGN_DISCOVERY',providerMode:'intensive',campaignId,
    evidence:{contextChargeSampleAh:999,contextGridPresentMinutes:300,contextGridAbsentDischargeSampleAh:999,
      observedLoadMeanW:99999,reviewDay:9,eventBefore:123,planningForecastLowKwh:4.5,privateAddress:'not-sent'}},f.context);
  assert.equal(r.status,'ok');const e=r.consultation.evidence;
  assert.equal(e.contextWindowMinutes,4);assert.equal(e.contextLoadMinutes,3);
  assert.equal(e.contextGridPresentMinutes,1);assert.equal(e.contextGridAbsentMinutes,2);
  assert.equal(e.contextLongestGridAbsentRunMinutes,2);assert.equal(e.contextGridIndeterminateMinutes,0);
  assert.equal(e.contextChargeMinutes,1);assert.equal(e.contextChargeSampleAh,0.333);
  assert.equal(e.contextGridAbsentDischargeSampleAh,0.4);assert.equal(e.contextLoadSampleKwh,0.035);
  assert.equal(e.contextPvBelowLoadMinutes,3);assert.equal(e.planningForecastLowKwh,4.5);
  assert.equal(e.observedLoadMeanW,700);assert.equal(e.reviewDay,undefined);assert.equal(e.eventBefore,undefined);
  assert.equal(e.privateAddress,undefined);
});


test('prospectively recorded demand overrun receives at most one event consultation',async t=>{
  const f=setup(t);f.rt.authorize(f.auth);f.record();f.rt.observe(f.context);
  f.advance(60000);f.record();f.rt.observe(f.context);
  const from=T+120000,to=from+60*60000;
  const row={installation:'test-installation',kind:'NIGHT_PLAN',episodeKey:'test-installation|NIGHT_PLAN|'+from/60000,
    startedAt:from,endedAt:to,createdAt:T+60000,authority:'controller@'+f.context.generation,
    decisionStatus:'SIMULATED',outcomeStatus:'PENDING',outcome:null,equipment:JSON.stringify({inverter:'a'.repeat(32)}),
    situation:JSON.stringify({atMs:T+60000,nightHighKwh:1,harvestLowKwh:null})};
  assert.ok(f.shared.write({deviceId:f.context.id,generation:f.context.generation,opId:'night-plan-prospective-1',
    type:'knowledge.row',payload:{table:'experience_episode',key:row.episodeKey,updatedAt:row.createdAt,row}}).ok);
  for(let i=0;i<=60;i++){
    f.advance(60000);f.record({status:{oLoadW:2000},reading:{loadW:2000}});f.rt.observe(f.context);
  }
  const ev=f.rt.eventOpportunity(f.context);assert.equal(ev.type,'NIGHT_DEMAND_OVERRUN');
  const body={schema:'consult-2',trigger:'CAMPAIGN_EVENT',providerMode:'intensive',campaignId:f.rt.status().campaignId,eventKey:ev.key,
    evidence:{eventBefore:99,eventCoveredMinutes:1,eventUpperKwh:0}};
  const result=await f.rt.consult(body,f.context);
  assert.equal(result.status,'ok');assert.equal(result.consultation.eventType,ev.type);
  assert.equal(result.consultation.evidence.eventBefore,1);assert.equal(result.consultation.evidence.eventAfter,2);
  assert.equal(result.consultation.evidence.eventCoveredMinutes,60);
  f.advance(5*60000);f.record({status:{oLoadW:2000},reading:{loadW:2000}});f.rt.observe(f.context);
  assert.equal(f.rt.eventOpportunity(f.context),null);
  assert.equal((await f.rt.consult(body,f.context)).status,'event_not_qualified');
  assert.deepEqual(f.calls,[1,0]);
});


test('post-return continued net discharge is a distinct qualified consultation and remains deduplicated on restart',async t=>{
  const f=setup(t);f.rt.authorize(f.auth);
  for(let i=0;i<60;i++){
    if(i)f.advance(60000);
    f.record({reading:{acV:i<30?0:230,chargeA:0,dischargeA:i<30?12:4}});
    f.rt.observe(f.context);
    if(i===58)assert.equal(f.rt.eventOpportunity(f.context),null);
  }
  const ev=f.rt.eventOpportunity(f.context);assert.equal(ev.type,'GRID_RETURN_CONTINUED_DISCHARGE');
  const body={schema:'consult-2',trigger:'CAMPAIGN_EVENT',providerMode:'intensive',campaignId:f.rt.status().campaignId,eventKey:ev.key,
    evidence:{eventBefore:999,eventAfter:999,eventBeforeNetMinutes:1,eventAfterNetMinutes:1}};
  const reply=await f.rt.consult(body,f.context);
  assert.equal(reply.status,'ok');assert.equal(reply.key,ev.key);
  const evidence=reply.consultation.evidence;
  assert.equal(evidence.eventBefore,12);assert.equal(evidence.eventAfter,4);
  assert.equal(evidence.eventBeforeNetMinutes,30);assert.equal(evidence.eventAfterNetMinutes,30);
  f.advance(5*60000);f.record({reading:{acV:230,chargeA:0,dischargeA:4}});
  f.restart();f.rt.observe(f.context);
  assert.equal(f.rt.eventOpportunity(f.context),null);
  assert.equal((await f.rt.consult(body,f.context)).status,'event_not_qualified');
  assert.deepEqual(f.calls,[1,0]);
});


test('sparse 25-day clock-driven campaign exercises all phases, durable reports and normal provider handoff',async t=>{
  const f=setup(t);f.rt.authorize({...f.auth,returnOpenAi:true});
  const id=f.rt.status().campaignId;
  const body={schema:'consult-2',trigger:'CAMPAIGN_DISCOVERY',providerMode:'intensive',campaignId:id,evidence:{}};
  const phases=['household_discovery','battery_and_charging','energy_and_finance','advanced_decisions','knowledge_consolidation'];
  const keys=new Set();
  for(let i=0;i<5;i++){
    if(i){
      f.advance(5*DAY);
      f.restart();
      assert.equal((await f.rt.consult(body,f.context)).status,'not_controller');
    }
    f.record();f.rt.observe(f.context);
    const s=f.rt.status();
    assert.equal(s.day,i*5+1);assert.equal(s.phase,phases[i]);
    assert.equal(s.provider,'anthropic');assert.equal(s.normalAllowed,false);
    const response=await f.rt.consult(body,f.context);
    assert.equal(response.status,'ok');assert.equal(response.consultation.phase,phases[i]);
    if(i<4)assert.equal(response.consultation.evidence.consolidation,undefined);
    else{
      const summary=response.consultation.evidence.consolidation;
      assert.equal(summary.length,4);
      assert.ok(summary.every(p=>p.completedDays===5&&p.archivedDays===5&&p.qualifiedDays===0&&p.pairedMinutes===1));
      assert.ok(summary.every(p=>p.expectedMinutes===7200));
      assert.ok(JSON.stringify(summary).length<4000);
    }
    keys.add(response.key);
    assert.equal((await f.rt.consult(body,f.context)).status,'cached');
    assert.deepEqual(f.calls,[i+1,0]);
  }
  assert.equal(keys.size,5);
  f.advance(5*DAY);
  const end=f.rt.status();
  assert.equal(end.state,'complete');assert.equal(end.daysCompleted,25);
  assert.equal(end.completionReason,'duration_complete');assert.equal(end.provider,'openai');
  assert.equal(end.observedSlots,5);assert.equal(end.possibleSlots,1200);
  assert.equal(end.consumedMicroUsd,10000);assert.equal(end.reservedMicroUsd,0);
  const snapshot=f.rt.summary();assert.equal(snapshot.status,'ok');
  assert.equal(snapshot.report.coverage.expectedMinutes,36000);
  assert.equal(snapshot.report.coverage.pairedMinutes,5);
  assert.equal(snapshot.report.dailyReviews,25);assert.equal(snapshot.report.dailyAnalyses,0);
  assert.equal(snapshot.report.financial.recordedResponses,5);
  assert.equal(f.rt.reviews().reviews.length,25);
  assert.equal(f.rt.reviews().reviews.filter(x=>x.review.pairedMinutes===0).length,20);
  f.restart();
  assert.deepEqual(f.rt.summary(),snapshot);
  const {server}=create({apiKey:null,passcodeHash:hashPasscode('abcdef'),ai:f.ai,authority:f.authority,shared:f.shared,history:f.history,intensive:f.rt});
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
  t.after(()=>{server.closeAllConnections();server.close();});
  f.record();
  const post=async payload=>{
    const r=await fetch('http://127.0.0.1:'+server.address().port+'/api/device/ai/consult',{method:'POST',
      headers:{'Content-Type':'application/json','X-Device-Token':f.a.token},body:JSON.stringify(payload)});
    return {code:r.status,body:await r.json()};
  };
  assert.equal((await post(body)).body.status,'campaign_changed');
  assert.deepEqual(f.calls,[5,0]);
  const normal=await post({...req,providerMode:'normal'});assert.equal(normal.code,200);
  assert.deepEqual(f.calls,[5,1]);
  assert.throws(()=>f.rt.authorize(f.auth));
});

test('daily and completion reviews exclude foreign or unbound synchronized knowledge',async t=>{
  const f=setup(t);f.rt.authorize(f.auth);f.record();f.rt.observe(f.context);
  const reply=await f.rt.consult(req,f.context);assert.equal(reply.status,'ok');
  const id=f.rt.status().campaignId,own='test-installation';
  function row(table,key,data){
    // Simulate legacy upserts already present on the shared server before the new scope checks.
    f.shared.upserts.set('knowledge.row|'+table+'|'+key,{rev:1,c:JSON.stringify({table,key,updatedAt:T+1,row:data})});
  }
  for(const [i,installation] of [own,'foreign-installation',undefined].entries()){
    row('experience_episode','night-'+i,{installation,kind:'NIGHT_PLAN',endedAt:T+1,outcomeStatus:'OBSERVED',
      outcome:JSON.stringify({demandWithinBand:false,reserveComparable:true})});
    row('knowledge_item','revision-'+i,{installation,origin:'AI',status:'OBSERVED',createdAt:T+1,updatedAt:T+1,
      provenance:JSON.stringify({campaignId:id,receipt:reply.key,provider:'anthropic'})});
  }
  const canonical=own+'|il-receipt|'+id+'|'+reply.key;
  row('ai_consultation','foreign-receipt',{installation:'foreign-installation',requestKey:canonical,validation:'ACCEPTED_AS_HYPOTHESIS'});
  row('ai_consultation','wrong-prefix',{installation:own,requestKey:'another|il-receipt|'+id+'|'+reply.key,validation:'ACCEPTED_AS_HYPOTHESIS'});
  f.advance(DAY);f.record();f.rt.observe(f.context);
  const r=f.rt.reviews().reviews[0].review;
  assert.equal(r.plansJudged,1);assert.equal(r.demandAboveBand,1);assert.equal(r.knowledgeNew,1);assert.equal(r.knowledgeReviewed,1);
  f.rt.stop();const k=f.rt.summary().report.knowledge;
  assert.equal(k.revisions,1);assert.equal(k.byStatus.OBSERVED,1);assert.equal(k.adjudicatedReceipts,0);
  assert.equal(k.recoveredOnly,0);assert.deepEqual(f.calls,[1,0]);
});

test('finance context cannot be forged by a consultation body and stays advisory',async t=>{
  const f=setup(t);f.rt.authorize(f.auth);f.record();f.rt.observe(f.context);
  const id=f.rt.status().campaignId;
  const body={schema:'consult-2',trigger:'CAMPAIGN_DISCOVERY',providerMode:'intensive',campaignId:id,
    evidence:{financeHighKwh:999,financeTypicalBasePkr:1}};
  const first=await f.rt.consult(body,f.context);
  assert.equal(first.status,'ok');
  assert.equal(first.consultation.evidence.financeHighKwh,undefined);
  f.advance(30*60000);f.record();f.rt.observe(f.context);
  const amount=(units)=>({unitsHundredths:units,energyChargePaisa:units*10,
    fixedChargePaisa:null,minimumMonthlyPaisa:null,modelledBasePaisa:null});
  const context={...f.context,financeProjection:{read:()=>({ok:true,snapshot:{schema:1,model:'CONDITIONAL_BASE_ONLY',
    currency:'PKR',generation:f.context.generation,issuedAt:T+30*60000,ageMs:0,
    fence:{reading:'2026-12-28',accountEpoch:'not-for-provider'},
    projection:{qualifiedDays:7,usedHundredths:1000,low:amount(1500),typical:amount(1600),high:amount(1700)}}})}};
  const second=await f.rt.consult(body,context);
  assert.equal(second.status,'ok');
  const e=second.consultation.evidence;
  assert.equal(e.financeHighKwh,17);assert.equal(e.financeTypicalBasePkr,undefined);
  assert.equal(e.financeTypicalEnergyPkr,160);
  assert.ok(!JSON.stringify(e).includes('not-for-provider'));
  assert.deepEqual(f.calls,[2,0]);
});

test('bound battery identity excludes other installations and refuses ambiguous local profiles',async t=>{
  const f=setup(t);f.rt.authorize(f.auth);f.record();f.rt.observe(f.context);
  const {equipmentTag}=require('../intensive-runtime');
  const key=()=>equipmentTag(f.shared,'test-installation');
  const original=key();
  function profile(epoch,installation,at,retiredAt=null){
    f.shared.upserts.set('knowledge.row|equipment_profile|'+epoch,
      {rev:1,c:JSON.stringify({row:{epochId:epoch,installation,kind:'battery',startedAt:at,retiredAt}})});
  }
  profile('foreign','other',T+DAY);profile('unbound',undefined,T+DAY);
  assert.equal(key(),original);
  const answer=await f.rt.consult(req,f.context);assert.equal(answer.status,'ok');
  profile('own-bank','test-installation',T);
  assert.notEqual(key(),original);
  profile('ambiguous','test-installation',T);
  assert.equal(key(),null);
  f.advance(30*60000);f.record();f.rt.observe(f.context);
  assert.equal((await f.rt.consult(req,f.context)).status,'unknown_equipment');
  assert.equal(f.rt.eventOpportunity(f.context),null);assert.deepEqual(f.calls,[1,0]);
  profile('ambiguous','test-installation',T,T+30*60000);
  assert.notEqual(key(),null);
  assert.equal((await f.rt.consult(req,f.context)).status,'ok');
  assert.deepEqual(f.calls,[2,0]);
});

test('terminal campaign with an interrupted unknown charge never starts the normal provider',async t=>{
  const f=setup(t);f.rt.authorize({...f.auth,returnOpenAi:true});f.record();f.rt.observe(f.context);
  const r=f.rt.campaign.reserve('interrupted-fixture',4000000);assert.ok(r.ok);
  f.restart();f.rt.stop();
  const s=f.rt.status();
  assert.equal(s.state,'complete');assert.equal(s.uncertain,1);assert.equal(s.reservedMicroUsd,4000000);
  assert.equal(s.finalReportReady,true);assert.equal(s.normalAllowed,false);assert.equal(s.provider,'local');
  assert.equal(s.transitionBlockReason,'unreconciled_spending');
  assert.equal(f.rt.summary().report.financial.outstandingMicroUsd,4000000);
  f.restart();assert.equal(f.rt.status().transitionBlockReason,'unreconciled_spending');
  const {server}=create({apiKey:null,passcodeHash:hashPasscode('abcdef'),ai:f.ai,authority:f.authority,shared:f.shared,history:f.history,intensive:f.rt});
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
  t.after(()=>{server.closeAllConnections();server.close();});
  const response=await fetch('http://127.0.0.1:'+server.address().port+'/api/device/ai/consult',{
    method:'POST',headers:{'Content-Type':'application/json','X-Device-Token':f.a.token},
    body:JSON.stringify({...req,providerMode:'normal'})});
  assert.equal(response.status,409);
  assert.deepEqual(f.calls,[0,0]);
});


test('late arriving qualified day refreshes insufficient review once before paid dispatch, including after restart',async t=>{
  const f=setup(t);f.rt.authorize(f.auth);f.record();f.rt.observe(f.context);
  f.advance(DAY);f.record();f.rt.observe(f.context);
  const initial=f.rt.reviews().reviews[0].review;
  assert.equal(initial.pairedMinutes,1);assert.equal(f.rt.status().reviewOpportunityDay,0);
  const body={schema:'consult-2',trigger:'CAMPAIGN_DAILY_REVIEW',providerMode:'intensive',
    campaignId:f.rt.status().campaignId,reviewDay:1,evidence:{}};
  assert.equal((await f.rt.consult(body,f.context)).status,'insufficient_coverage');
  assert.deepEqual(f.calls,[0,0]);
  f.advance(60000);f.restart();f.record();
  const template=f.history.rows[0].sample;
  for(let i=1;i<=720;i+=60){
    const samples=Array.from({length:60},(_,j)=>({...template,minute:T/60000+i+j}));
    assert.ok(f.history.append(A,{streamId:f.history.streamId,generation:f.context.generation,samples}).ok);
  }
  f.rt.observe(f.context);
  assert.equal(f.rt.status().reviewOpportunityDay,1);
  const updated=f.rt.reviews().reviews[0].review;
  assert.equal(updated.pairedMinutes,721);assert.ok(updated.asOf>initial.asOf);
  const events=fs.readFileSync(f.file,'utf8').trim().split('\n').map(JSON.parse);
  assert.equal(events.filter(e=>e.t==='review').length,1);
  assert.equal(events.filter(e=>e.t==='review_refresh').length,1);
  f.restart();f.rt.observe(f.context);
  assert.deepEqual(f.rt.reviews().reviews[0].review,updated);
  const answer=await f.rt.consult(body,f.context);
  assert.equal(answer.status,'ok');assert.equal(answer.consultation.evidence.reviewPairedMinutes,721);
  assert.equal(f.rt.status().reviewOpportunityDay,0);
  f.advance(60000);f.record();
  assert.ok(f.history.append(A,{streamId:f.history.streamId,generation:f.context.generation,samples:[{...template,minute:T/60000+721}]}).ok);
  f.rt.observe(f.context);
  assert.deepEqual(f.rt.reviews().reviews[0].review,updated);
  assert.equal((await f.rt.consult(body,f.context)).status,'cached');assert.deepEqual(f.calls,[1,0]);
});
test('unqualified day is not retroactively promoted after the two-hour grace period',async t=>{
  const f=setup(t);f.rt.authorize(f.auth);f.record();f.rt.observe(f.context);
  f.advance(DAY);f.record();f.rt.observe(f.context);
  const original=f.rt.reviews().reviews[0].review;
  f.advance(2*3600000+60000);f.record();f.rt.observe(f.context);
  const template=f.history.rows[0].sample;
  for(let i=1;i<=720;i+=60){
    const samples=Array.from({length:60},(_,j)=>({...template,minute:T/60000+i+j}));
    assert.ok(f.history.append(A,{streamId:f.history.streamId,generation:f.context.generation,samples}).ok);
  }
  assert.equal(f.rt.status().reviewOpportunityDay,0);
  assert.deepEqual(f.rt.reviews().reviews[0].review,original);
  f.rt.stop();
  const final=f.rt.summary();assert.equal(final.status,'ok');assert.equal(final.report.dailyReviews,1);
  f.restart();assert.deepEqual(f.rt.summary(),final);
  assert.deepEqual(f.calls,[0,0]);
});

test('deleting both the ledger and its witness after an authorisation cannot open a second campaign',t=>{
  const f=setup(t);
  f.rt.authorize(f.auth);
  assert.notEqual(f.rt.status().state,'not_authorized');
  assert.ok(fs.existsSync(f.marker));
  const rt=f.restart();
  rt.close();
  fs.rmSync(f.file,{force:true});fs.rmSync(f.file+'.witness',{force:true});
  const again=f.restart();
  assert.notEqual(again.status().state,'not_authorized');
  assert.throws(()=>again.authorize(f.auth));
});
