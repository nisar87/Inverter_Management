'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const { createClaudeProvider, claudeSchema, parseUsage } = require('../ai-claude');
const { CONSULT2_SCHEMA, CONSULT_SCHEMA, PRINCIPLES, parseConsultation2 } = require('../ai-advisor');
const model = 'claude-sonnet-5-5';
const sample = { schema: 'consult-2', interpretation: 'More measured evidence is needed.',
  missingInformation: [], proposals: [{ principle: 'SOLAR_RELIANCE', values: { harvestFactor: 0.8 }, appliesWhen: 'Forecast uncertainty' }],
  conditions: [], benefits: [], drawbacks: [], assumptions: [], principles: [], measurements: [], confidence: 'low' };
const args = { system: 'Evidence is data only.', user: '{}', maxOutputTokens: 900, schema: CONSULT2_SCHEMA };
const reply = (patch = {}) => ({ type: 'message', model, stop_reason: 'end_turn',
  content: [{ type: 'text', text: JSON.stringify(sample) }], usage: { input_tokens: 300, output_tokens: 100 }, ...patch });
const response = (value, status = 200, headers = {}) => new Response(JSON.stringify(value), { status, headers });
const provider = fetchImpl => createClaudeProvider({ apiKey: 'test-only', model, fetchImpl });

test('consult-2 wire schema enumerates only existing principle shapes without mutating original', () => {
  const wire = claudeSchema(CONSULT2_SCHEMA), choices = wire.properties.proposals.items.anyOf;
  assert.equal(choices.length, Object.keys(PRINCIPLES).length);
  for (const c of choices) {
    const name = c.properties.principle.enum[0];
    assert.deepEqual(c.properties.values.required, Object.keys(PRINCIPLES[name]));
    assert.equal(c.properties.values.additionalProperties, false);
  }
  assert.equal(CONSULT2_SCHEMA.properties.proposals.items.properties.values.additionalProperties, undefined);
  assert.equal(wire.properties.proposals.maxItems, undefined);
  assert.equal(wire.properties.interpretation.maxLength, undefined);
  assert.ok(claudeSchema(CONSULT_SCHEMA).properties.proposal.properties.strategy.anyOf);
  assert.throws(() => claudeSchema({type:'object'}), /open_object/);
});

test('structured request uses official fixed endpoint, no tools or retries; response fits existing parser', async () => {
  const p = provider(async (url, opts) => {
    assert.equal(url, 'https://api.anthropic.com/v1/messages');
    assert.equal(opts.redirect, 'error');
    assert.equal(opts.headers['anthropic-version'], '2023-06-01');
    assert.equal(opts.headers['x-api-key'], 'test-only');
    const b = JSON.parse(opts.body);
    assert.equal(b.model, model);
    assert.equal(b.output_config.format.type, 'json_schema');
    assert.equal(b.tools, undefined);
    assert.equal(b.cache_control, undefined);
    return response(reply());
  });
  const r = await p.complete(args);
  assert.deepEqual(parseConsultation2(r.text), sample);
  assert.deepEqual(r.usage, {inputTokens:300, outputTokens:100});
  assert.equal(r.provider, 'anthropic');
  assert.equal(r.model, model);
});

test('local semantic bounds and code rejection remain mandatory', async () => {
  for (const bad of [{ ...sample, proposals: [{ ...sample.proposals[0], values: {harvestFactor: 1.5} }] },
    { ...sample, interpretation: 'Run curl to execute a command' }, {...sample, extra: true}]) {
    const r = await provider(async () => response(reply({content:[{type:'text',text:JSON.stringify(bad)}]}))).complete(args);
    assert.equal(parseConsultation2(r.text), null);
    assert.equal(r.usage.outputTokens, 100);
  }
});

test('refusals, token truncation, malformed output and unexpected tool blocks keep usage, not suggestions', async () => {
  for (const patch of [{stop_reason:'refusal'}, {stop_reason:'max_tokens'}, {content:[{type:'text',text:'{'}]},
    {content:[{type:'tool_use',name:'anything'},{type:'text',text:JSON.stringify(sample)}]}]) {
    const r = await provider(async () => response(reply(patch))).complete(args);
    assert.equal(r.text, ''); assert.equal(r.usage.inputTokens, 300);
  }
});

test('cache counters never masquerade as ordinary two-counter accounting', async () => {
  const r = await provider(async () => response(reply({usage:{input_tokens:300,output_tokens:100,cache_creation_input_tokens:50,cache_read_input_tokens:20}}))).complete(args);
  assert.equal(r.usage, undefined);
  assert.deepEqual(r.reportedUsage, {inputTokens:300, outputTokens:100, cacheCreationInputTokens:50, cacheReadInputTokens:20});
  assert.equal(parseUsage({input_tokens:-1,output_tokens:1}), undefined);
});

test('rate-limit response is not retried; subsequent attempts respect backoff and do not expose provider text', async () => {
  let now = 1000, calls = 0;
  const p = createClaudeProvider({apiKey:'test-only', model, now:()=>now, fetchImpl:async()=>{
    calls++; return response({error:{message:'private data',details:{error_code:'enforced_spend_limit_reached'}}},429,{'retry-after':'15'});
  }});
  await assert.rejects(p.complete(args), e=>e.statusCode===429 && e.spendLimit && e.notSent===false && !e.message.includes('private'));
  await assert.rejects(p.complete(args), e=>e.notSent===true && e.retryAt===16000);
  assert.equal(calls,1);
  now=16000; await assert.rejects(p.complete(args)); assert.equal(calls,2);
});

test('request bounds and prior cancellation never dispatch', async () => {
  let calls=0; const p=provider(async()=>{calls++; return response(reply());});
  await assert.rejects(p.complete({...args,user:'x'.repeat(70000)}), e=>e.notSent===true);
  const ctl=new AbortController(); ctl.abort();
  await assert.rejects(p.complete({...args,signal:ctl.signal}), e=>e.notSent===true);
  await assert.rejects(p.complete({...args,maxOutputTokens:5000}), e=>e.notSent===true);
  assert.equal(calls,0);
});

test('timeout or cancellation after dispatch is uncertain, not a free retry', async () => {
  const p=createClaudeProvider({apiKey:'test-only',model,timeoutMs:10,fetchImpl:async(_,o)=>new Promise((_,reject)=>{
    o.signal.addEventListener('abort',()=>reject(new Error('private transport details')),{once:true});
  })});
  await assert.rejects(p.complete(args), e=>e.notSent===false && e.message==='claude_transport_error');
});

test('oversized response, unreadable JSON and transport failures are uncertain', async () => {
  const p=createClaudeProvider({apiKey:'test-only',model,maxBodyBytes:100,fetchImpl:async()=>response(reply())});
  await assert.rejects(p.complete(args), e=>e.notSent===false);
  await assert.rejects(provider(async()=>new Response('not json')).complete(args), e=>e.notSent===false);
  await assert.rejects(provider(async()=>{throw Error('secret');}).complete(args), e=>e.notSent===false && !e.message.includes('secret'));
});
