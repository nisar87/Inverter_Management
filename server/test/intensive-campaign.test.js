'use strict';
const test = require('node:test'), assert = require('node:assert/strict');
const fs = require('node:fs'), os = require('node:os'), path = require('node:path');
const { IntensiveCampaign, DAY, SLOT, DURATION, PHASES } = require('../intensive-campaign');
const { AiBudget } = require('../ai-budget');
const usage = {inputTokens: 10, outputTokens: 5, cacheCreationInputTokens: 0, cacheReadInputTokens: 0};
const base = Date.parse('2026-12-29T00:00:00Z');
function fixture(t, opts = {}) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'intensive-test-'));
  let now = base, c;
  const file = path.join(dir, 'campaign.jsonl');
  const make = (installation = 'test-installation') => new IntensiveCampaign({file, installation, now: () => now});
  c = make();
  t.after(() => { c.close(); fs.rmSync(dir, {recursive:true,force:true}); });
  return {
    get c() { return c; }, file, now: () => now, advance: n => {now += n;},
    authorize: (patch = {}) => c.authorize({ownerAuthorized:true, firstCampaignConfirmed:true, eligibleCreditConfirmed:true,
      allowanceMicroUsd:100000000, marginMicroUsd:1000000, creditExpiresAt:base+40*DAY,...opts,...patch}),
    observe: (patch = {}) => c.observe({atMs:now,real:true,qualified:true,authoritative:true,...patch}),
    restart: installation => {c.close(); c=make(installation); return c;},
    settle: (id,cost,report) => c.settle(id,cost,report,usage)
  };
}

test('missing journal never activates; explicit owner authorization and qualified fresh real observation are required', t => {
  const f=fixture(t);
  assert.equal(f.c.status().state,'not_authorized');
  assert.equal(f.c.reserve('x',100).reason,'campaign_not_authorized');
  assert.equal(f.observe(),false);
  assert.throws(()=>f.authorize({ownerAuthorized:false}),/confirmation/);
  assert.throws(()=>f.authorize({firstCampaignConfirmed:false}),/confirmation/);
  assert.throws(()=>f.authorize({eligibleCreditConfirmed:false}),/confirmation/);
  assert.throws(()=>f.authorize({allowanceMicroUsd:100000001}));
  f.authorize();
  assert.equal(f.c.reserve('x',100).reason,'awaiting_observation');
  assert.equal(f.observe({real:false}),false);
  assert.equal(f.observe({authoritative:false}),false);
  assert.equal(f.observe({qualified:false}),false);
  assert.equal(f.observe({atMs:base-121000}),false);
  assert.equal(f.observe({atMs:base+1}),false);
  assert.equal(f.c.status().startedAt,null);
  assert.equal(f.observe(),true);
  assert.equal(f.c.status().state,'active');
  assert.equal(f.c.status().plannedEndAt,base+DURATION);
  assert.throws(()=>f.authorize());
  assert.throws(()=>f.c.setCap(100000000));
  assert.throws(()=>f.c.resume());
});

test('five phases, elapsed duration and sparse observation coverage are distinguished', t => {
  const f=fixture(t); f.authorize(); f.observe();
  assert.equal(f.c.status().observedSlots,1);
  f.advance(1000); f.observe();
  assert.equal(f.c.status().observedSlots,1);
  for(let i=1;i<5;i++) {
    f.advance(5*DAY-(i===1?1000:0)); f.observe();
    const s=f.c.status();
    assert.equal(s.phase,PHASES[i]); assert.equal(s.day,5*i+1); assert.equal(s.observedSlots,i+1);
    assert.ok(s.possibleSlots>s.observedSlots);
  }
  f.advance(5*DAY);
  assert.equal(f.c.status().state,'complete');
  assert.equal(f.c.status().completionReason,'duration_complete');
  assert.equal(f.c.status().daysCompleted,25);
  f.restart();
  assert.equal(f.c.status().state,'complete');
  assert.equal(f.c.status().completedAt,base+DURATION);
  assert.throws(()=>f.authorize());
});

test('total campaign cap survives calendar rollover, restart and attempted cap reset', t => {
  const f=fixture(t,{allowanceMicroUsd:1000,marginMicroUsd:100}); f.authorize(); f.observe();
  const a=f.c.reserve('first',700); assert.equal(a.ok,true);
  f.settle(a.id,600,{generatedAt:new Date(base).toISOString(),kind:'consultation'});
  f.advance(5*DAY); f.restart(); f.observe();
  assert.equal(f.c.remaining(),300);
  assert.equal(f.c.reserve('first',100).reason,'cached');
  assert.equal(f.c.reserve('too-large',301).reason,'over_cap');
  const b=f.c.reserve('second',300); assert.equal(b.ok,true);
  f.settle(b.id,300);
  const s=f.c.status(); assert.equal(s.state,'complete'); assert.equal(s.completionReason,'allowance_exhausted');
  assert.equal(s.consumedMicroUsd,900); assert.equal(s.marginMicroUsd,100);
});

test('credit expiry before day 25 prevents new calls and records final reason', t => {
  const f=fixture(t,{creditExpiresAt:base+3*DAY}); f.authorize(); f.observe();
  f.advance(3*DAY-100000); f.observe();
  assert.equal(f.c.reserve('too-late',100).reason,'campaign_deadline_near');
  f.advance(100000);
  assert.equal(f.c.status().completionReason,'credit_expired');
  assert.equal(f.c.status().state,'complete');
  assert.equal(f.c.status().daysCompleted,3);
});

test('one in-flight request, persistent evidence dedup, routine interval and event priority', t => {
  const f=fixture(t); f.authorize(); f.observe();
  const a=f.c.reserve('same',100); assert.equal(a.ok,true);
  assert.equal(f.c.reserve('same',100).reason,'in_flight');
  assert.equal(f.c.reserve('different',100,{kind:'event'}).reason,'in_flight');
  f.settle(a.id,60,{generatedAt:'2026-12-29T00:00:00Z',kind:'consultation'});
  f.advance(60000); f.observe();
  assert.equal(f.c.reserve('new-routine',100).reason,'routine_cooldown');
  const b=f.c.reserve('important',100,{kind:'event'}); assert.equal(b.ok,true);
  f.settle(b.id,50);
  f.advance(60000); f.restart(); f.observe();
  assert.equal(f.c.reserve('same',100).reason,'cached');
  assert.equal(f.c.reserve('important',100).reason,'already_attempted');
  assert.equal(f.c.reserve('new-routine',100).reason,'routine_cooldown');
  f.advance(SLOT); f.observe();
  assert.equal(f.c.reserve('new-routine',100).ok,true);
});

test('daily opportunities persist across restart; lack of fresh observation cannot dispatch', t => {
  const f=fixture(t); f.authorize(); f.observe();
  const a=f.c.reserve('daily-1',100,{kind:'daily'}); assert.equal(a.ok,true); f.settle(a.id,30);
  f.advance(SLOT); f.restart();
  assert.equal(f.c.reserve('event',100,{kind:'event'}).reason,'stale_observation');
  f.observe();
  assert.equal(f.c.reserve('another-daily',100,{kind:'daily'}).reason,'daily_already_attempted');
  f.advance(DAY); f.observe();
  assert.equal(f.c.reserve('daily-2',100,{kind:'daily'}).ok,true);
});

test('uncertain dispatch persists before later work and remains charged over repeated restarts', t => {
  const f=fixture(t); f.authorize(); f.observe();
  const a=f.c.reserve('interrupted',1000); assert.equal(a.ok,true);
  f.advance(SLOT); f.restart(); f.observe();
  assert.equal(f.c.status().reservedMicroUsd,1000);
  assert.equal(f.c.reserve('interrupted',1000).reason,'unknown_outcome');
  const b=f.c.reserve('next',400); assert.equal(b.ok,true); f.settle(b.id,200);
  f.restart();
  assert.equal(f.c.status().reservedMicroUsd,1000);
  assert.equal(f.c.status().consumedMicroUsd,200);
  assert.equal(f.c.status().uncertain,1);
  assert.equal(f.c.status().state,'active');
});

test('not-sent releases reservation; uncertain failure never refunds automatically', t => {
  const f=fixture(t); f.authorize(); f.observe();
  const a=f.c.reserve('never-sent',100); f.c.fail(a.id,false);
  assert.equal(f.c.spent(),0);
  f.advance(SLOT); f.observe();
  const b=f.c.reserve('never-sent',100); assert.equal(b.ok,true); f.c.fail(b.id,true);
  f.advance(SLOT); f.restart(); f.observe();
  assert.equal(f.c.spent(),100);
  assert.equal(f.c.reserve('never-sent',100).reason,'unknown_outcome');
});

test('missing usage and over-reservation settlement stop spending durably', t => {
  const a=fixture(t); a.authorize(); a.observe();
  const r=a.c.reserve('unknown-usage',500);
  a.c.settle(r.id,0);
  assert.equal(a.c.status().consumedMicroUsd,500);
  assert.equal(a.c.status().completionReason,'usage_unreconciled');
  a.restart(); assert.equal(a.c.status().state,'complete');
  const b=fixture(t); b.authorize(); b.observe();
  const s=b.c.reserve('underestimated',100); b.settle(s.id,120);
  assert.equal(b.c.status().completionReason,'usage_exceeded_reservation');
  b.restart(); assert.equal(b.c.status().consumedMicroUsd,120);
});

test('stop waits for in-flight settlement, persists completion and does not lose response', t => {
  const f=fixture(t); f.authorize(); f.observe();
  const a=f.c.reserve('pending',100);
  f.c.stop('owner_stopped');
  assert.equal(f.c.status().state,'finishing');
  assert.equal(f.c.reserve('new',1).reason,'campaign_stopped');
  f.advance(DAY); f.settle(a.id,60,{generatedAt:'2026-12-30T00:00:00Z',kind:'consultation'});
  assert.equal(f.c.status().state,'complete');
  assert.equal(f.c.status().day,1);
  f.restart();
  assert.equal(f.c.reserve('pending',1).reason,'cached');
});

test('corrupt journal, wrong installation and clock rollback refuse reservations', t => {
  const f=fixture(t); f.authorize(); f.observe();
  f.restart('other-installation');
  assert.equal(f.c.status().state,'reconciliation_required');
  assert.equal(f.c.reserve('x',100).reason,'campaign_ledger_unavailable');
  f.restart(); f.advance(-1);
  assert.equal(f.c.reserve('x',100).reason,'campaign_ledger_unavailable');
  f.advance(1); f.c.close();
  fs.appendFileSync(f.file,'not a record\n'); f.restart();
  assert.equal(f.c.status().state,'reconciliation_required');
});

test('single writer lock, closed ledger and ordinary monthly budget isolation', t => {
  const f=fixture(t); f.authorize(); f.observe();
  assert.throws(()=>new IntensiveCampaign({file:f.file,installation:'test-installation',now:f.now}),/in use/);
  const monthly=new AiBudget({now:f.now,capMicroUsd:100});
  const r=monthly.reserve('normal',100); monthly.settle(r.id,100);
  assert.equal(monthly.remaining(),0);
  f.advance(5*DAY); assert.equal(monthly.remaining(),100);
  assert.equal(f.c.remaining(),99000000);
  f.c.close();
  assert.equal(f.c.reserve('x',100).reason,'campaign_ledger_unavailable');
});

test('deleted ledger cannot automatically restart the campaign', t => {
  const f=fixture(t); f.authorize(); f.observe();
  const id=f.c.status().campaignId; f.c.close(); fs.unlinkSync(f.file); f.restart();
  assert.equal(f.c.status().campaignId,null);
  assert.equal(f.c.status().state,'not_authorized');
  assert.equal(f.observe(),false);
  assert.equal(f.c.reserve('x',100).reason,'campaign_not_authorized');
  assert.throws(()=>f.authorize({firstCampaignConfirmed:false}));
  assert.ok(id);
});

test('restart requires a newly qualified observation even within the original freshness window', t => {
  const f=fixture(t); f.authorize(); f.observe();
  f.advance(1000); f.restart();
  assert.equal(f.c.reserve('fresh-after-restart',100).reason,'stale_observation');
  f.observe(); assert.equal(f.c.reserve('fresh-after-restart',100).ok,true);
});

test('a fixed minimum safe reservation can end a campaign with unusable remaining funds, but not while settling', t => {
  const f=fixture(t,{allowanceMicroUsd:1000,marginMicroUsd:100}); f.authorize(); f.observe();
  const a=f.c.reserve('first',800); assert.equal(a.ok,true);
  assert.equal(f.c.completeIfUnfundable(500),false);
  f.settle(a.id,600);
  assert.equal(f.c.completeIfUnfundable(300),false);
  assert.equal(f.c.completeIfUnfundable(301),true);
  const s=f.c.status(); assert.equal(s.completionReason,'insufficient_safe_reserve'); assert.equal(s.remainingMicroUsd,300);
  f.restart(); assert.equal(f.c.status().state,'complete');
});

test('late observation after offline credit expiry never inflates elapsed days', t => {
  const f=fixture(t,{creditExpiresAt:base+3*DAY}); f.authorize(); f.observe();
  f.advance(12*DAY); f.restart();
  const s=f.c.status(); assert.equal(s.completionReason,'credit_expired'); assert.equal(s.daysCompleted,3);
});
