'use strict';
const test=require('node:test'),assert=require('node:assert/strict'),fs=require('fs'),path=require('path'),vm=require('vm');
function page(){
  const html=fs.readFileSync(path.join(__dirname,'../public/index.html'),'utf8');
  const js=html.match(/<script>([\s\S]*?)<\/script>/)[1],elements=new Map();
  const el=id=>{if(!elements.has(id))elements.set(id,{value:'',checked:false,hidden:true,disabled:false,textContent:''});return elements.get(id);};
  const requests=[];
  const context=vm.createContext({document:{getElementById:el},sessionStorage:{getItem:()=>'',setItem(){},removeItem(){}},
    setInterval(){},confirm:()=>false,fetch:async(...args)=>{requests.push(args);throw Error('unexpected fetch')}});
  vm.runInContext(js,context);
  const config={canAuthorize:true,model:'claude-sonnet-5-5',inputUsdPerMTok:2,outputUsdPerMTok:10,
    minimumReservationMicroUsd:4018000,maximumAllowanceMicroUsd:100000000,returnOpenAiAvailable:true};
  const build=(setup=config)=>vm.runInContext('campaignPayload('+JSON.stringify(setup)+',0)',context);
  return {el,build,config,requests,context};
}
test('owner setup requires all explicit confirmations, amount, margin and exact expiry; never authorizes on load',()=>{
  const p=page();
  assert.equal(p.requests.length,0);
  p.el('campaign-allowance').value='100.00';p.el('campaign-margin').value='1.00';
  p.el('campaign-expiry').value='2027-01-05T00:00';
  assert.throws(()=>p.build(),/Confirm all five/);
  for(const id of ['campaign-first','campaign-credit','campaign-isolate','campaign-rates','campaign-owner'])p.el(id).checked=true;
  const result=p.build();
  assert.equal(result.allowanceMicroUsd,100000000);assert.equal(result.marginMicroUsd,1000000);
  assert.equal(result.returnOpenAi,false);assert.equal(result.creditOnlyConfirmed,true);
  assert.equal(result.model,p.config.model);
  p.el('campaign-return').checked=true;
  assert.throws(()=>p.build({...p.config,returnOpenAiAvailable:false}),/not configured/);
  assert.equal(p.build().returnOpenAi,true);
  p.el('campaign-margin').value='98.00';assert.throws(()=>p.build(),/safe allowance/);
  p.el('campaign-margin').value='1.000';assert.throws(()=>p.build(),/two decimal/);
  assert.throws(()=>p.build({...p.config,canAuthorize:false}),/unavailable/);
  assert.equal(p.requests.length,0);
});
