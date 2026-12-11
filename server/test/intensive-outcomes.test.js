'use strict';
const test=require('node:test'),assert=require('node:assert/strict');
const {detectOutcomes,measuredWindow,OUTCOME_AGE}=require('../intensive-outcomes');
const {validEvent}=require('../intensive-events');
const {sanitizeConsultation}=require('../ai-advisor');
const MIN=60000,DAY=86400000;
const S=Date.UTC(2026,11,11,13),N=S+MIN*60,E=N+MIN*120;
const A='phone-a-0001',installation='house',epoch='a'.repeat(32);
function fixture({solar=false,missing=[],afterReceipt=false}={}){
  const from=solar?Date.UTC(2026,11,11,19):N,to=solar?from+DAY:E;
  const now=to+MIN;
  const row={installation,kind:'NIGHT_PLAN',episodeKey:installation+'|NIGHT_PLAN|'+N/MIN,
    startedAt:N,endedAt:E,createdAt:N-MIN,authority:'controller@1',decisionStatus:'SIMULATED',
    outcomeStatus:'PENDING',outcome:null,equipment:JSON.stringify({inverter:epoch}),
    situation:JSON.stringify({atMs:N-MIN,nightHighKwh:1,harvestLowKwh:5})};
  const e={type:'knowledge.row',by:A,gen:1,at:afterReceipt?from+MIN:N-MIN,rev:1,
    payload:{table:'experience_episode',key:row.episodeKey,row}};
  const rows=[];
  for(let m=from/MIN;m<=to/MIN;m++)if(!missing.includes(m-from/MIN))rows.push({by:A,generation:1,receivedAt:m*MIN,
    sample:{minute:m,loadW:1000,pvW:100}});
  const shared={equipment:new Map([['inverter',{epochId:epoch}]]),events:[e]};
  const history={reason:()=>null,rowsInRange:(a,b)=>{assert.ok(b-a<=1440,'real history lookup bound');return rows.filter(r=>r.sample.minute>=a&&r.sample.minute<b)}};
  return {history,shared,id:A,generation:1,now,qualifiedAt:to,fromMs:S,installation,campaignId:'c',equipmentEpoch:epoch,rows,e,row};
}
test('night demand event uses a prospective issued plan and qualified adjacent measurements',()=>{
  const f=fixture(),events=detectOutcomes(f);
  assert.equal(events.length,1);const e=events[0];assert.equal(e.type,'NIGHT_DEMAND_OVERRUN');
  assert.equal(e.before,1);assert.equal(e.after,2);assert.equal(e.coveredMinutes,120);assert.equal(e.upperKwh,2);
  assert.equal(validEvent(e),true);
  assert.equal(detectOutcomes({...f,now:f.now+MIN})[0].key,e.key);
  assert.equal(detectOutcomes({...f,generation:2}).length,0);
  assert.equal(detectOutcomes({...f,installation:'other'}).length,0);
  assert.equal(detectOutcomes({...f,fromMs:N+MIN}).length,0);
  assert.equal(detectOutcomes({...f,now:E+OUTCOME_AGE+1,qualifiedAt:E+OUTCOME_AGE}).length,0);
  assert.equal(detectOutcomes(fixture({afterReceipt:true})).length,0);
  f.row.outcomeStatus='OBSERVED';assert.equal(detectOutcomes(f).length,0);
});
test('solar shortfall uses missing-sample sensitivity, never a retrospective forecast or a partial total',()=>{
  const f=fixture({solar:true}),e=detectOutcomes(f)[0];
  assert.equal(e.type,'SOLAR_FORECAST_SHORTFALL');assert.equal(e.before,5);assert.equal(e.after,2.4);
  assert.equal(e.expectedMinutes,1440);assert.equal(e.coveredMinutes,1440);
  // One missing interior endpoint creates two unknown intervals (up to 5 kWh).
  assert.equal(detectOutcomes(fixture({solar:true,missing:[500]})).length,0);
  assert.equal(detectOutcomes(fixture({solar:true,afterReceipt:true})).length,0);
  assert.equal(validEvent(e),true);
  const evidence={eventType:e.type,eventBefore:e.before,eventAfter:e.after,eventExpectedMinutes:e.expectedMinutes,
    eventCoveredMinutes:e.coveredMinutes,eventUpperKwh:e.upperKwh,observedMinutes:5};
  const req={schema:'consult-2',trigger:'CAMPAIGN_EVENT',evidence};
  assert.equal(sanitizeConsultation(req,true).evidence.eventCoveredMinutes,1440);
  assert.equal(sanitizeConsultation({...req,evidence:{...evidence,eventUpperKwh:0}},true),null);
  assert.equal(sanitizeConsultation({...req,evidence:{...evidence,eventCoveredMinutes:12}},true),null);
});
test('late backfill, gaps and duplicated endpoints cannot falsely certify a day',()=>{
  const f=fixture({solar:true});
  f.rows[500].receivedAt+=10*MIN;
  assert.equal(detectOutcomes(f).length,0);
  const g=fixture({solar:true});g.rows.push({...g.rows[500]});
  assert.equal(detectOutcomes(g).length,0);
  const h=fixture();h.shared.events=[];
  assert.equal(detectOutcomes(h).length,0);
});


test('compaction and restart retain the first prospective estimate, not a later revision',t=>{
  const fs=require('fs'),path=require('path'),os=require('os'),{SharedLog}=require('../shared');
  const dir=fs.mkdtempSync(path.join(os.tmpdir(),'prospective-'));
  let now=N-MIN;
  const settings={file:path.join(dir,'shared.jsonl'),now:()=>now,generation:()=>1,isController:(id,g)=>id===A&&g===1};
  let l=new SharedLog(settings);
  t.after(()=>{l.close();fs.rmSync(dir,{recursive:true,force:true});});
  const f=fixture(),row=f.row;
  function write(p,op){return l.write({type:'knowledge.row',deviceId:A,generation:1,opId:op,payload:p});}
  function payload(r){return {table:'experience_episode',key:r.episodeKey,updatedAt:now,row:r};}
  assert.ok(write(payload(row),'original-01').ok);
  const initial=l.prospectivePlans.get(row.episodeKey);
  assert.equal(initial.event.gen,1);assert.equal(initial.nightHighKwh,1);
  // Changed before the start, but must not replace the original issuance.
  now+=MIN/2;
  assert.ok(write(payload({...row,situation:JSON.stringify({atMs:N-MIN,nightHighKwh:0.5,harvestLowKwh:1})}),'revised-01').ok);
  now=E;
  assert.ok(write(payload({...row,outcomeStatus:'OBSERVED',outcome:'{}'}),'outcome-01').ok);
  assert.ok(l.compact());
  assert.equal(l.events.length,2);assert.equal(l.events[0].rev,initial.event.rev);
  l.close();l=new SharedLog(settings);
  assert.equal(l.corrupt,null);assert.equal(l.events.length,2);
  assert.equal(JSON.parse(l.upserts.get('knowledge.row|experience_episode|'+row.episodeKey).c).row.outcomeStatus,'OBSERVED');
  l.equipment.set('inverter',{epochId:epoch});
  const e=detectOutcomes({...f,shared:l})[0];
  assert.equal(e.before,1);assert.equal(e.after,2);
  // Both night and following-day comparison windows are now expired.
  now=E+4*DAY;assert.ok(l.compact());assert.equal(l.events.length,1);
  l.close();l=new SharedLog(settings);assert.equal(l.prospectivePlans.size,0);
});
test('local authority labels do not substitute for a recorded server generation',()=>{
  const f=fixture();delete f.e.gen;assert.equal(detectOutcomes(f).length,0);
  f.e.gen=2;assert.equal(detectOutcomes(f).length,0);
  f.e.gen=1;assert.equal(detectOutcomes(f).length,1);
});
test('real typed minute history integrates all 1441 endpoints of a full solar day',t=>{
  const fs=require('fs'),path=require('path'),os=require('os'),{MinuteHistory}=require('../minute-history');
  const dir=fs.mkdtempSync(path.join(os.tmpdir(),'prospective-minute-'));
  const f=fixture({solar:true}),start=f.rows[0].sample.minute;
  let clock=start*MIN;
  const h=new MinuteHistory({file:path.join(dir,'minutes.jsonl'),now:()=>clock,isController:(id,g)=>id===A&&g===1});
  t.after(()=>{h.close();fs.rmSync(dir,{recursive:true,force:true});});
  for(let i=0;i<=1440;i+=3){
    const samples=f.rows.slice(i,i+3).map(({sample:s})=>({minute:s.minute,acV:null,acHz:null,outV:null,loadVA:null,
      loadW:s.loadW,loadPct:null,battV:null,chargeA:null,dischargeA:null,reportedSoc:null,pvV:null,pvW:s.pvW,
      temps:null,mode:null,faultCode:null}));
    clock=samples[samples.length-1].minute*MIN;
    assert.ok(h.append(A,{streamId:h.streamId,generation:1,samples}).ok);
  }
  const result=detectOutcomes({...f,history:h})[0];
  assert.equal(result.type,'SOLAR_FORECAST_SHORTFALL');assert.equal(result.coveredMinutes,1440);
  assert.equal(result.after,2.4);
});
