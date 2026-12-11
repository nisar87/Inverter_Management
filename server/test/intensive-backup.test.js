'use strict';
const test=require('node:test'),assert=require('node:assert/strict');
const fs=require('fs'),os=require('os'),path=require('path');
const {newKeys,sealFinance,openFinance,open,writeAtomic}=require('../vault');
const {FinancialBackup,restoreFinancial,backupFile,holdFile}=require('../intensive-backup');
const {IntensiveCampaign,DAY}=require('../intensive-campaign');
const {createIntensiveRuntime}=require('../intensive-runtime');
const T=Date.UTC(2026,11,11),installation='inst-'+'a'.repeat(32);
function fixture(t){
  const dir=fs.mkdtempSync(path.join(os.tmpdir(),'finance-backup-'));
  const file=path.join(dir,'journal');
  const keys=newKeys(100000),vaultState={exists:()=>true,read:()=>({dataKey:keys.dataKey.toString('base64'),wrap:keys.wrap})};
  let now=T;
  const make=(p=file)=>new IntensiveCampaign({file:p,installation,now:()=>now,guardFile:p+'.witness'});
  const c=make();
  const backup=new FinancialBackup({file,installation,vaultState,now:()=>now});
  c.authorize({ownerAuthorized:true,firstCampaignConfirmed:true,eligibleCreditConfirmed:true,
    allowanceMicroUsd:100000000,marginMicroUsd:1000000,creditExpiresAt:T+30*DAY});
  c.observe({atMs:T,real:true,qualified:true,authoritative:true});
  t.after(()=>{c.close();fs.rmSync(dir,{recursive:true,force:true});});
  return {dir,file,keys,vaultState,c,backup,make,advance:n=>{now+=n;},now:()=>now};
}
test('encrypted backup is installation-bound and cannot be opened as a credential vault',t=>{
  const f=fixture(t),h=f.backup.refresh(f.c);
  const decoded=openFinance(h.sealed,f.keys.recovery);
  assert.equal(decoded.journal,fs.readFileSync(f.file,'utf8'));
  assert.equal(decoded.installation,installation);
  assert.equal(open(h.sealed,f.keys.recovery),null);
  assert.equal(openFinance(h.sealed,newKeys(100000).recovery),null);
  for(const patch of [{seq:decoded.seq+1},{installation:'inst-'+'b'.repeat(32)},{created:decoded.created+1},{journalHash:'a'.repeat(64)}])
    assert.equal(openFinance(JSON.stringify({...JSON.parse(h.sealed),...patch}),f.keys.recovery),null);
  assert.ok(!h.sealed.includes('allowanceMicroUsd'));
  assert.equal(f.backup.refresh(f.c).sealed,h.sealed);
});
test('paged ciphertext is stable, rejects mixed sequence and detects older journal plus witness',t=>{
  const f=fixture(t);
  const m=f.backup.page(f.c);assert.equal(m.status,'ok');assert.equal(m.chunk,'');
  const p=f.backup.page(f.c,{seq:m.seq,offset:0});
  assert.equal(p.chunk,f.backup.refresh(f.c).sealed);assert.equal(p.nextOffset,m.total);
  const old=fs.readFileSync(f.file),witness=fs.readFileSync(f.file+'.witness');
  assert.ok(f.c.reserve('paid',4000000).ok);
  const n=f.backup.page(f.c);assert.ok(n.seq>m.seq);
  assert.equal(f.backup.page(f.c,{seq:m.seq,offset:0}).status,'backup_changed');
  assert.equal(f.backup.page(f.c,{seq:n.seq,offset:1}).status,'invalid_request');
  fs.writeFileSync(f.file,old);fs.writeFileSync(f.file+'.witness',witness);
  assert.equal(f.backup.integrity(),false);
  assert.equal(new FinancialBackup({file:f.file,installation,vaultState:f.vaultState}).integrity(),false);
});
test('authenticated restore retains unknown reservation and permanently refuses further spending',t=>{
  const f=fixture(t);assert.ok(f.c.reserve('paid',4000000).ok);
  const h=f.backup.refresh(f.c);
  const dest=path.join(f.dir,'restored');
  const marker=restoreFinancial({text:h.sealed,recovery:f.keys.recovery,installation,file:dest,now:f.now});
  assert.equal(marker.sourceSeq,h.outline.seq);
  assert.ok(fs.existsSync(holdFile(dest)));
  assert.throws(()=>restoreFinancial({text:h.sealed,recovery:f.keys.recovery,installation,file:dest,now:f.now}),/empty/);
  // Removing only the external hold still cannot restore spending authority.
  fs.unlinkSync(holdFile(dest));
  const c=f.make(dest);
  try{
    assert.ok(c.archivalOnly);assert.equal(c.spent(),4000000);assert.equal(c.status().state,'reconciliation_required');
    assert.equal(c.reserve('new',1000).reason,'archive_only');
    assert.equal(c.observe({atMs:T,real:true,qualified:true,authoritative:true}),false);
  }finally{c.close();}
  const rt=createIntensiveRuntime({env:{INTENSIVE_LIVE_ENABLED:'1',INTENSIVE_LEDGER_FILE:dest},installation});
  assert.equal(rt.status().state,'reconciliation_required');assert.equal(rt.normalAllowed(),false);
  rt.close();
  assert.throws(()=>restoreFinancial({text:h.sealed,recovery:f.keys.recovery,installation:'inst-'+'c'.repeat(32),file:path.join(f.dir,'wrong'),now:f.now}),/authenticated/);
  assert.ok(!fs.existsSync(path.join(f.dir,'wrong')));
});
test('checkpoint deletion during the process blocks further backup operations',t=>{
  const f=fixture(t);f.backup.refresh(f.c);fs.unlinkSync(backupFile(f.file));
  assert.equal(f.backup.integrity(),false);
  assert.equal(f.backup.page(f.c).status,'reconciliation_required');
});
