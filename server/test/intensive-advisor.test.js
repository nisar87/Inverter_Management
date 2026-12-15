'use strict';
const test = require('node:test'), assert = require('node:assert/strict');
const fs = require('node:fs'), os = require('node:os'), path = require('node:path');
const { IntensiveCampaign, SLOT, DAY } = require('../intensive-campaign');
const { IntensiveAdvisor, fingerprint } = require('../intensive-advisor');
const { createClaudePricing } = require('../ai-claude-pricing');
const { sanitizeConsultation } = require('../ai-advisor');
const model = 'claude-sonnet-5-5';
const pricing = createClaudePricing({model,confirmedInputUsdPerMTok:2,confirmedOutputUsdPerMTok:10,confirmedStandardPricing:true});
const sample = {schema:'consult-2',interpretation:'Demand measurements are uncertain.',missingInformation:['Temperature'],
  proposals:[{principle:'NIGHT_DEMAND',values:{demandMarginFactor:1.2,extraReservePct:3},appliesWhen:'Similar nights'}],
  conditions:[],benefits:[],drawbacks:[],assumptions:[],principles:[],measurements:[],confidence:'low'};
const request = {schema:'consult-2',trigger:'UNFAMILIAR',evidence:{nightHighKwh:3.4,usableKwh:5.7,uncertaintyPct:9,privateKey:'not-sent',
  alternatives:[{strategy:'GRID_ON',feasible:true},{strategy:'SOLAR_BATTERY_THEN_GRID',feasible:true}]}};
const tokens = {inputTokens:500,outputTokens:300,cacheCreationInputTokens:0,cacheReadInputTokens:0};
const reply = (patch={}) => ({text:JSON.stringify(sample),provider:'anthropic',model,reportedUsage:tokens,...patch});
function fixture(t, complete = async () => reply()) {
  const dir=fs.mkdtempSync(path.join(os.tmpdir(),'il-advisor-')), file=path.join(dir,'ledger');
  let now=Date.UTC(2026,11,11), calls=0, current=true, epoch='battery-A';
  const make=()=>new IntensiveCampaign({file,installation:'house',now:()=>now});
  let campaign=make();
  const provider={complete:async req=>{calls++;return complete(req);}};
  let advisor=new IntensiveAdvisor({campaign,provider,pricing});
  t.after(()=>{campaign.close();fs.rmSync(dir,{recursive:true,force:true});});
  campaign.authorize({ownerAuthorized:true,firstCampaignConfirmed:true,eligibleCreditConfirmed:true,allowanceMicroUsd:100000000,marginMicroUsd:1000000,creditExpiresAt:now+30*DAY});
  const observe=()=>campaign.observe({atMs:now,real:true,qualified:true,authoritative:true});
  const consult=(req=request)=>advisor.consult(req,{current:()=>current,equipmentEpoch:epoch});
  return {get campaign(){return campaign;},get calls(){return calls;},observe,consult,
    advance:n=>{now+=n;},changeAuthority:()=>{current=false;},restoreAuthority:()=>{current=true;},changeEquipment:()=>{epoch='battery-B';},
    restart:()=>{campaign.close();campaign=make();advisor=new IntensiveAdvisor({campaign,provider,pricing});}};
}
test('verified model-specific prices, conservative reservation, no price or model defaults',()=>{
  assert.throws(()=>createClaudePricing({model:'unreviewed'}));
  assert.throws(()=>createClaudePricing({model,confirmedInputUsdPerMTok:1,confirmedOutputUsdPerMTok:10,confirmedStandardPricing:true}));
  assert.throws(()=>createClaudePricing({model,confirmedInputUsdPerMTok:2,confirmedOutputUsdPerMTok:10}));
  assert.equal(pricing.reserve(1800),4018000);
  assert.equal(pricing.actual(reply(),1800).microUsd,4000);
  assert.equal(pricing.actual(reply({model:'other'}),1800),null);
  assert.equal(pricing.actual(reply({reportedUsage:{...tokens,outputTokens:-1}}),1800),null);
  const cache=pricing.actual(reply({reportedUsage:{...tokens,cacheCreationInputTokens:20,cacheReadInputTokens:10}}),1800);
  assert.equal(cache.microUsd,4081);assert.equal(cache.anomalous,true);assert.equal(cache.estimated,true);
});
test('fingerprint ignores order, strips private fields, distinguishes equipment and material evidence',()=>{
  const a=sanitizeConsultation(request);
  const b=sanitizeConsultation({...request,evidence:{...request.evidence,privateKey:'different',alternatives:[...request.evidence.alternatives].reverse()}});
  assert.equal(fingerprint(a,'a'),fingerprint(b,'a'));
  assert.notEqual(fingerprint(a,'a'),fingerprint(b,'b'));
  assert.notEqual(fingerprint(a,'a'),fingerprint(sanitizeConsultation({...request,evidence:{...request.evidence,nightHighKwh:4}}),'a'));
});
test('only qualified current authority can dispatch; phase focus and allowlisted evidence preserve existing consultation shape',async t=>{
  const f=fixture(t,async req=>{
    assert.match(req.system,/Campaign priority: Prioritize observed household demand/);
    assert.ok(!req.user.includes('privateKey'));assert.ok(!req.user.includes('battery-A'));assert.ok(!req.user.includes('house'));
    assert.equal(req.schema.properties.schema.enum[0],'consult-2');
    return reply();
  });
  assert.equal((await f.consult()).status,'awaiting_observation');assert.equal(f.calls,0);
  f.observe();f.changeAuthority();assert.equal((await f.consult()).status,'not_controller');assert.equal(f.calls,0);
  f.restoreAuthority();
  const r=await f.consult();assert.equal(r.status,'ok');assert.equal(r.consultation.provider,'anthropic');
  assert.equal(r.consultation.model,model);assert.equal(r.consultation.costMicroUsd,4000);
  assert.deepEqual(r.consultation.response,sample);assert.equal(f.campaign.status().consumedMicroUsd,4000);
  f.advance(SLOT);f.restart();f.observe();assert.equal((await f.consult()).status,'cached');assert.equal(f.calls,1);
  f.changeEquipment();assert.equal((await f.consult()).status,'ok');assert.equal(f.calls,2);
});
test('concurrent different evidence cannot cause two reservations or provider calls',async t=>{
  let release;const f=fixture(t,()=>new Promise(resolve=>{release=()=>resolve(reply());}));f.observe();
  const pending=f.consult();
  assert.equal(f.campaign.status().reservedMicroUsd,pricing.reserve(4096));
  assert.equal((await f.consult({...request,evidence:{...request.evidence,nightHighKwh:4}})).status,'in_flight');
  assert.equal(f.calls,1);release();assert.equal((await pending).status,'ok');
});
test('authority lost during consultation preserves paid response but never returns it as usable or cached',async t=>{
  let release;const f=fixture(t,()=>new Promise(resolve=>{release=()=>resolve(reply());}));f.observe();
  const pending=f.consult();f.changeAuthority();release();
  assert.equal((await pending).status,'authority_changed');assert.equal(f.campaign.status().consumedMicroUsd,4000);
  assert.equal([...f.campaign.reports.values()][0].validationHold,'authority_or_equipment_changed');
  f.restoreAuthority();f.advance(SLOT);f.restart();f.observe();
  assert.equal((await f.consult()).status,'authority_changed');assert.equal(f.calls,1);
});
test('malicious output is paid for but not accepted',async t=>{
  const f=fixture(t,async()=>reply({text:JSON.stringify({...sample,command:'open breaker'})}));f.observe();
  assert.equal((await f.consult()).status,'rejected_output');
  assert.equal(f.campaign.reports.size,0);assert.equal(f.campaign.status().consumedMicroUsd,4000);
});
test('a refused answer says why and the last one is kept for the engineer',async t=>{
  const f=fixture(t,async()=>reply({text:JSON.stringify({...sample,command:'open breaker'}),stopReason:'end_turn',blockTypes:['text']}));f.observe();
  const dump=path.join(os.tmpdir(),'rej-'+process.pid+'.json');t.after(()=>fs.rmSync(dump,{force:true}));
  f.campaign.dumpPath=dump;
  const adv=new IntensiveAdvisor({campaign:f.campaign,provider:{complete:async()=>reply({text:JSON.stringify({...sample,command:'x'}),stopReason:'end_turn',blockTypes:['text']})},pricing,rejectDump:dump});
  const r=await adv.consult(request,{current:()=>true,equipmentEpoch:'battery-A'});
  assert.equal(r.status,'rejected_output');assert.equal(r.why,'answer_failed_validation');
  const d=JSON.parse(fs.readFileSync(dump,'utf8'));assert.equal(d.stopReason,'end_turn');assert.match(d.text,/consult-2/);
  const cut=new IntensiveAdvisor({campaign:f.campaign,provider:{complete:async()=>reply({text:'',stopReason:'max_tokens'})},pricing});
  f.advance(SLOT);f.observe();
  const r2=await cut.consult({...request,evidence:{...request.evidence,nightHighKwh:3.9}},{current:()=>true,equipmentEpoch:'battery-A'});
  assert.equal(r2.status,'rejected_output');assert.equal(r2.why,'no_usable_answer_max_tokens');
});
test('uncertain usage and unexpected cached tokens stop the campaign durably',async t=>{
  const f=fixture(t,async()=>reply({reportedUsage:undefined}));f.observe();
  assert.equal((await f.consult()).status,'usage_unreconciled');
  assert.equal(f.campaign.status().completionReason,'usage_unreconciled');
  assert.equal(f.campaign.status().consumedMicroUsd,pricing.reserve(4096));
  f.restart();assert.equal(f.campaign.status().state,'complete');
  const g=fixture(t,async()=>reply({reportedUsage:{...tokens,cacheCreationInputTokens:100}}));g.observe();
  assert.equal((await g.consult()).status,'usage_unreconciled');
  assert.equal(g.campaign.status().completionReason,'usage_unreconciled');
  g.restart();assert.equal(g.campaign.status().consumedMicroUsd,4400);
  assert.deepEqual([...g.campaign.entries.values()][0].usage,{...tokens,cacheCreationInputTokens:100});
});
test('credit rejection stops rather than falling back or spending other credits',async t=>{
  const f=fixture(t,async()=>{throw Object.assign(new Error('provider refused'),{spendLimit:true,notSent:false});});f.observe();
  assert.equal((await f.consult()).status,'provider_error');
  assert.equal(f.campaign.status().completionReason,'provider_credit_unavailable');
  assert.equal(f.campaign.status().reservedMicroUsd,pricing.reserve(4096));
  f.advance(SLOT);f.observe();assert.equal((await f.consult()).status,'complete');assert.equal(f.calls,1);
});

test('an essential trigger is not automatically a newly qualified event',async t=>{
  const f=fixture(t); f.observe(); assert.equal((await f.consult()).status,'ok');
  f.advance(60000); f.observe();
  assert.equal((await f.consult({...request,evidence:{...request.evidence,nightHighKwh:4}})).status,'routine_cooldown');
  assert.equal(f.calls,1);
});


test('a different campaign phase receives a fresh phase-specific interpretation of otherwise identical evidence',async t=>{
  const f=fixture(t);f.observe();assert.equal((await f.consult()).status,'ok');
  f.advance(5*DAY);f.observe();
  assert.equal((await f.consult()).status,'ok');assert.equal(f.calls,2);
  f.advance(SLOT);f.observe();assert.equal((await f.consult()).status,'cached');assert.equal(f.calls,2);
});


test('only pre-reservation cooldowns are explicitly safe to retry',async t=>{
  const f=fixture(t);f.observe();
  assert.equal((await f.consult()).status,'ok');
  const different={...request,evidence:{...request.evidence,nightHighKwh:4}};
  const early=await f.consult(different);
  assert.deepEqual(early,{status:'rate_limited',retrySafe:true});
  assert.equal(f.campaign.entries.size,1);assert.equal(f.calls,1);
  f.advance(90000);f.observe();
  assert.deepEqual(await f.consult(different),{status:'routine_cooldown',retrySafe:true});
  assert.equal(f.campaign.entries.size,1);assert.equal(f.calls,1);
  f.advance(SLOT);f.observe();
  assert.equal((await f.consult(different)).status,'ok');assert.equal(f.calls,2);
});
test('provider errors and unknown charged reservations cannot authorize retries',async t=>{
  const f=fixture(t,async()=>{throw Error('unknown dispatch outcome')});f.observe();
  const failure=await f.consult();
  assert.equal(failure.status,'provider_error');assert.equal(failure.retrySafe,undefined);
  const repeat=await f.consult();
  assert.equal(repeat.retrySafe,undefined);assert.equal(f.calls,1);
  assert.equal(f.campaign.status().uncertain,1);
});

test('the AI is given the owner-stated facts (battery, inverter, limits, tariff, outages) and no private identifiers',async t=>{
  let seen=null;
  const f=fixture(t,async req=>{seen=req.system;return reply();});
  f.observe();
  assert.equal((await f.consult()).status,'ok');
  assert.match(seen,/OWNER-STATED FACTS/);
  assert.match(seen,/2 x Phoenix TX-2500/);
  assert.match(seen,/24 V/);
  assert.match(seen,/must NOT list them as missing/);
  assert.match(seen,/40 A maximum, 10 A normal/);
  assert.match(seen,/grid outages are frequent/);
  assert.ok(!/ABC123DEF456|coordinates|latitude|longitude/i.test(seen));
});
