'use strict';
// Financial checkpoint and offline restore. A restored backup is evidence, never spending authority.
// No credentials, device authority or commissioning state are restored by this module.
const fs=require('fs'),path=require('path'),os=require('os'),crypto=require('crypto');
const {sealFinance,openFinance,openFinanceWithDataKey,FINANCE_MAX_BYTES,FINANCE_JOURNAL_MAX,writeAtomic}=require('./vault');
const {acquireLock}=require('./journal');
const {IntensiveCampaign}=require('./intensive-campaign');
const {financialSummary}=require('./intensive-summary');
const hash=b=>crypto.createHash('sha256').update(b).digest('hex');
const CHUNK=96*1024;
const backupFile=file=>file+'.finance-sealed';
const holdFile=file=>file+'.recovery-hold';
function exists(file){try{fs.lstatSync(file);return true;}catch(e){if(e.code==='ENOENT')return false;throw e;}}
function privateRead(file,max){
  const s=fs.lstatSync(file);
  if(!s.isFile()||s.size>max||(process.platform!=='win32'&&(s.mode&0o077)!==0))throw Error('unsafe financial state');
  return fs.readFileSync(file);
}
class FinancialBackup{
  constructor({file,installation,vaultState,now=Date.now}){
    Object.assign(this,{file,installation,vaultState,now});this.cached=null;
  }
  // A surviving authenticated checkpoint also witnesses the exact journal prefix. Restoring
  // an older journal AND witness cannot roll back a newer checkpoint that remains here.
  verifiedHead(){
    if(!exists(backupFile(this.file)))return null;
    const sealed=privateRead(backupFile(this.file),FINANCE_MAX_BYTES).toString('utf8');
    const state=this.vaultState.read(),dataKey=Buffer.from(state.dataKey||'','base64');
    const keyMark=hash(Buffer.from(JSON.stringify({dataKey:state.dataKey,wrap:state.wrap})));
    if(this.cached?.sealed===sealed&&this.cached.keyMark===keyMark)return this.cached;
    const o=openFinanceWithDataKey(sealed,dataKey);
    if(!o||o.installation!==this.installation)throw Error('financial checkpoint not authenticated');
    // Do not retain a second plaintext journal in memory.
    const {journal,...outline}=o;
    if(this.cached&&(outline.seq<this.cached.outline.seq||
      outline.seq===this.cached.outline.seq&&sealed!==this.cached.sealed))throw Error('financial checkpoint rollback or conflict');
    this.cached={sealed,outline,sha:hash(Buffer.from(sealed)),keyMark};
    return this.cached;
  }
  integrity({required=false}={}){
    try{
      const h=this.verifiedHead();if(!h)return !required&&this.cached===null;
      const j=privateRead(this.file,FINANCE_JOURNAL_MAX);
      return j.length>=h.outline.journalBytes&&hash(j.subarray(0,h.outline.journalBytes))===h.outline.journalHash;
    }catch(_){return false;}
  }
  ready(){try{return this.vaultState.exists()&&Buffer.from(this.vaultState.read().dataKey||'','base64').length===32;}catch(_){return false;}}
  refresh(campaign){
    if(!campaign?.authorization||campaign.archivalOnly||!campaign.checkIntegrity()||!this.integrity()||campaign.installation!==this.installation)
      return null;
    if(!this.ready())return null;
    const bytes=privateRead(this.file,FINANCE_JOURNAL_MAX),digest=hash(bytes);
    const old=this.verifiedHead();
    if(old?.outline.journalHash===digest)return old;
    const state=this.vaultState.read(),key=Buffer.from(state.dataKey,'base64');
    const now=this.now(),seq=Math.max((old?.outline.seq??0)+1,now);
    const sealed=sealFinance(bytes.toString('utf8'),key,state.wrap,{installation:this.installation,seq,now});
    writeAtomic(backupFile(this.file),sealed);
    return this.verifiedHead();
  }
  // Freeze the checkpoint on a manifest request. Chunks always name that exact sequence.
  // Concurrent replacement refuses the old request rather than mixing two encrypted files.
  page(campaign,{seq=null,offset=0}={}){
    if(!campaign?.authorization||campaign.archivalOnly||!campaign.checkIntegrity()||!this.integrity())return {status:'reconciliation_required'};
    try{
      if(!Number.isSafeInteger(offset)||offset<0||(seq===null&&offset!==0)||
        (seq!==null&&(!Number.isSafeInteger(seq)||seq<1)))return {status:'invalid_request'};
      const h=seq===null?this.refresh(campaign):this.verifiedHead();
      if(!h)return {status:'backup_not_configured'};
      if(seq!==null&&seq!==h.outline.seq)return {status:'backup_changed'};
      const total=Buffer.byteLength(h.sealed,'utf8');
      if(offset>total||(offset%CHUNK!==0&&offset!==total))return {status:'invalid_request'};
      const part=seq===null?'':h.sealed.slice(offset,offset+CHUNK);
      return {status:'ok',installation:h.outline.installation,seq:h.outline.seq,created:h.outline.created,
        total,sha256:h.sha,offset,nextOffset:offset+part.length,chunk:part};
    }catch(_){return {status:'backup_unavailable'};}
  }
}
/** Replay only an authenticated copy, in a private scratch directory. A historical
 * open reservation becomes unknown in this COPY, never an automatic refund.
 * The source remains byte-for-byte unchanged, including on validation failure. */
function withVerifiedCopy(o,now,fn){
  let tmp,c;
  try{
    tmp=fs.mkdtempSync(path.join(os.tmpdir(),'finance-verify-'));
    const verify=path.join(tmp,'journal');
    writeAtomic(verify,o.journal);writeAtomic(verify+'.witness',o.journalHash+'\n');
    c=new IntensiveCampaign({file:verify,guardFile:verify+'.witness',installation:o.installation,now});
    if(!c.checkIntegrity()||!c.authorization||c.authorization.installation!==o.installation||c.archivalOnly)
      throw Error('invalid financial journal');
    return fn(c,verify);
  }finally{c?.close();if(tmp)fs.rmSync(tmp,{recursive:true,force:true});}
}
function authenticate(text,recovery,installation){
  const o=openFinance(text,recovery);
  if(!o||o.installation!==installation)throw Error('financial backup or installation not authenticated');
  return o;
}
/** Historical, read-only accounting. Do not advance campaign time, create a final
 * report retroactively, expose credentials or declare later charges reconciled. */
function inspectFinancial({text,recovery,installation}){
  const o=authenticate(text,recovery,installation);
  return withVerifiedCopy(o,()=>o.created,c=>({
    schema:1,mode:'ARCHIVE_ONLY',snapshotAt:o.created,sourceSeq:o.seq,sourceHash:o.journalHash,
    campaignId:c.authorization.campaignId,startedAt:c.startedAt??null,completedAt:c.completedAt??null,
    completionReason:c.stopReason??null,observationWindows:c.slots?.size??0,
    dailyReviews:c.dailyReviews?.size??0,finalReportPresent:!!c.finalSummary,
    financial:financialSummary(c),laterChargesReconciled:false,paidProvidersAuthorized:false
  }));
}
/** Restore the verified journal with a permanent archive_restore event. The
 * separate hold is written FIRST. Neither restart nor live flag permits dispatch.
 * A valid old copy may omit charges made after capture. */
function restoreFinancial({text,recovery,installation,file,now=Date.now}){
  const o=authenticate(text,recovery,installation);
  if(!path.isAbsolute(file))throw Error('absolute destination required');
  const lock=acquireLock(file);
  try{
    if([file,file+'.witness',backupFile(file),holdFile(file)].some(exists))throw Error('restore requires empty financial state');
    // Check replay at the historical capture instant before accepting a destination
    // clock. A valid envelope cannot give a later-dated journal an earlier stamp.
    return withVerifiedCopy(o,()=>o.created,(c,verify)=>{
      c.now=now;
      if(!c.checkIntegrity()||now()<o.created)throw Error('invalid recovery clock');
      c.markArchiveRestore(o.seq,o.journalHash);
      const marker={v:1,installation,campaignId:c.authorization.campaignId,sourceSeq:o.seq,snapshotAt:o.created,sourceHash:o.journalHash};
      const journal=privateRead(verify,FINANCE_JOURNAL_MAX);
      writeAtomic(holdFile(file),JSON.stringify(marker));
      writeAtomic(file,journal);
      writeAtomic(file+'.witness',hash(journal)+'\n');
      return marker;
    });
  }finally{lock.release();}
}
function hasRecoveryHold(file){
  try{return exists(holdFile(file));}catch(_){return true;}
}
module.exports={FinancialBackup,inspectFinancial,restoreFinancial,hasRecoveryHold,backupFile,holdFile,CHUNK};
if(require.main===module){
  try{
    const [cmd,source,installation,file]=process.argv.slice(2);
    if(!source||!installation||!['inspect','restore'].includes(cmd)||(cmd==='restore'?!file:!!file))throw Error('invalid arguments');
    const text=privateRead(source,FINANCE_MAX_BYTES).toString('utf8'),recovery=fs.readFileSync(0,'utf8').trim();
    if(cmd==='inspect')console.log(JSON.stringify(inspectFinancial({text,recovery,installation}),null,2));
    else{
      const marker=restoreFinancial({text,recovery,installation,file});
      console.log('Recovered financial snapshot #'+marker.sourceSeq+' in ARCHIVE ONLY mode. Paid providers remain disabled. Reconcile later charges with the provider.');
    }
  }catch(_){console.error('Financial inspection/recovery refused. Usage: node intensive-backup.js inspect <private-backup.smf> <installation> OR restore <private-backup.smf> <installation> <absolute-ledger-path> (vault recovery key on stdin). Check key, installation, permissions, clock and empty destination.');process.exitCode=1;}
}
