'use strict';
// M06 / audit item 3: the encrypted credential recovery vault. The SERVER is its only author: it holds every server credential
// (including the OpenAI and Claude keys), so the vault restores the complete server configuration. Phones never open it.
//
// Format (v2):
//   { "v":2, "kind":"solar-master-vault", "installation":"inst-…|origin-…", "seq":N, "created":ms, "kdf":"PBKDF2-SHA256", "iter":N,
//     "salt":b64, "keyNonce":b64, "wrappedKey":b64,   AES-256-GCM(KEK, dataKey, aad "solar-master-vault|key|v2"), KEK = PBKDF2(recovery key)
//     "nonce":b64, "data":b64 }                       AES-256-GCM(dataKey, contents, aad "solar-master-vault|data|v2|<installation>|<seq>")
// The installation and the sequence number are authenticated: a vault cannot be relabelled for another installation or replayed
// as newer than it is. The recovery key (26 characters, shown once by `init`) is never stored anywhere by the software.
//
// The server keeps the random data key in its private state file (chmod 600, next to server.env), so it can re-seal by itself
// whenever the configuration changes; the sequence number rises each time. The controlling phone fetches the sealed vault over the
// authenticated device channel and stores it in the owner's Drive (SolarMaster-vault/<installation>/), never replacing a newer one.
// The sequence number is at least the sealing time in milliseconds, so a vault sealed by a rebuilt server is newer than the old one.
//
// A vault holds configuration and credentials only: never the authority journal, device credentials, pending commands or
// commissioning approvals. Restoring it therefore never restores who controls the installation: phones are enrolled again.
//
// CLI (server host; values are never printed):
//   node vault.js init                         creates the vault state; prints the vault recovery key ONCE
//   node vault.js open <vault.smv> <env-file>  asks for the recovery key on stdin; writes the settings (chmod 600) atomically
const crypto = require('crypto');
const fs = require('fs');
const path = require('path');

const ALPHABET = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789';
const RECOVERY_CHARS = 26;
const ITERATIONS = 210000;
const AAD_KEY = Buffer.from('solar-master-vault|key|v2');
const aadData = (installation, seq) => Buffer.from(`solar-master-vault|data|v2|${installation}|${seq}`);
// What a vault may carry (all of it server configuration). Anything else in a vault is ignored on restore.
const SERVER_FIELDS = ['SOLAR_API_KEY', 'TUYA_DEVICE_ID', 'TUYA_LOCAL_KEY', 'PASSCODE_HASH', 'OPENAI_API_KEY', 'AI_ENABLED', 'AI_MODEL',
  'AI_INPUT_USD_PER_MTOK', 'AI_OUTPUT_USD_PER_MTOK', 'AI_CAP_MICRO_USD', 'ANTHROPIC_API_KEY', 'CLAUDE_MODEL',
  'CLAUDE_INPUT_USD_PER_MTOK', 'CLAUDE_OUTPUT_USD_PER_MTOK', 'TLS_MODE', 'HOST_NAMES', 'PUBLIC_URL'];
const NEVER = ['authority', 'deviceToken', 'device_token', 'pendingCommands', 'commands', 'commissioning', 'controller', 'AUTHORITY_FILE'];
const INSTALLATION = /^(inst-[a-f0-9]{32}|origin-[a-f0-9]{16})$/;
// Audit item 2: ONE location for the vault state, used by the CLI, the server and the systemd unit alike.
const DEFAULT_STATE_FILE = '/var/lib/solar-master/vault-state.json';
const DEFAULT_TLS_DIR = '/var/lib/solar-master/tls';
const stateFile = (env = process.env) => env.VAULT_STATE_FILE || DEFAULT_STATE_FILE;

function newRecoveryKey() {
  let s = '';
  while (s.length < RECOVERY_CHARS) { const b = crypto.randomBytes(1)[0]; if (b < 256 - (256 % ALPHABET.length)) s += ALPHABET[b % ALPHABET.length]; }
  return s;
}
const format = (r) => r.match(/.{1,4}/g).join('-');
function normalize(input) {
  const s = String(input || '').toUpperCase().replace(/[^A-Z0-9]/g, '');
  return s.length === RECOVERY_CHARS && [...s].every((c) => ALPHABET.includes(c)) ? s : null;
}
const kek = (r, salt, iter) => crypto.pbkdf2Sync(Buffer.from(r, 'utf8'), salt, iter, 32, 'sha256');
function gcm(key, nonce, aad, plain) {
  const c = crypto.createCipheriv('aes-256-gcm', key, nonce); c.setAAD(aad);
  return Buffer.concat([c.update(plain), c.final(), c.getAuthTag()]);
}
function ungcm(key, nonce, aad, sealed) {
  const d = crypto.createDecipheriv('aes-256-gcm', key, nonce); d.setAAD(aad); d.setAuthTag(sealed.subarray(sealed.length - 16));
  return Buffer.concat([d.update(sealed.subarray(0, sealed.length - 16)), d.final()]);
}

/** The installation a server belongs to, in the phone's own scope format (DeviceLinkRepository.installationScope). */
function installationOf({ tlsInstallation, publicUrl }) {
  if (tlsInstallation) return 'inst-' + tlsInstallation;
  if (publicUrl) return 'origin-' + crypto.createHash('sha256').update(publicUrl).digest('hex').slice(0, 16);
  return null;
}

function clean(contents) {
  const json = JSON.stringify(contents);
  for (const f of NEVER) if (new RegExp(`"${f}"`).test(json)) throw new Error(`a vault never carries ${f}`);
  return contents;
}

/** Atomic: temporary file, fsync, rename, fsync of the directory. A crash leaves the old file or the new one, never a mix. */
function writeAtomic(file, text, mode = 0o600) {
  const tmp = `${file}.tmp-${process.pid}-${crypto.randomBytes(4).toString('hex')}`;
  const fd = fs.openSync(tmp, 'wx', mode);
  try { fs.writeSync(fd, text); fs.fsyncSync(fd); } finally { fs.closeSync(fd); }
  fs.renameSync(tmp, file);
  try { const d = fs.openSync(path.dirname(file), 'r'); try { fs.fsyncSync(d); } finally { fs.closeSync(d); } } catch (e) { /* not supported */ }
}

/** Key material for a new vault: a random data key wrapped by a new recovery key. */
function newKeys(iterations = ITERATIONS) {
  const recovery = newRecoveryKey(), salt = crypto.randomBytes(16), keyNonce = crypto.randomBytes(12), dataKey = crypto.randomBytes(32);
  return { recovery, dataKey, wrap: { iter: iterations, salt: salt.toString('base64'), keyNonce: keyNonce.toString('base64'),
    wrappedKey: gcm(kek(recovery, salt, iterations), keyNonce, AAD_KEY, dataKey).toString('base64') } };
}

function seal(contents, dataKey, wrap, { installation, seq, now = Date.now() }) {
  if (!INSTALLATION.test(installation || '')) throw new Error('a vault belongs to an authenticated installation');
  if (!(Number.isInteger(seq) && seq > 0)) throw new Error('bad sequence');
  const nonce = crypto.randomBytes(12);
  return JSON.stringify({ v: 2, kind: 'solar-master-vault', installation, seq, created: now, kdf: 'PBKDF2-SHA256', ...wrap,
    nonce: nonce.toString('base64'), data: gcm(dataKey, nonce, aadData(installation, seq), Buffer.from(JSON.stringify(clean(contents)))).toString('base64') });
}

/** Public, unauthenticated outline of a vault (installation and sequence), for storage decisions; null if malformed. */
function outline(text) {
  try {
    const v = JSON.parse(text);
    if (v.v !== 2 || v.kind !== 'solar-master-vault' || !INSTALLATION.test(v.installation) || !Number.isInteger(v.seq) || v.seq < 1) return null;
    return { installation: v.installation, seq: v.seq, created: v.created };
  } catch (e) { return null; }
}

/**
 * Audit item 3: on a rebuilt server the LOGICAL installation identity is restored — the id phones, archives and learned knowledge
 * are bound to — while the TLS key, certificate and the authority journal are created fresh. Writes <tlsDir>/installation-id before
 * the server first starts (the server then makes a new key and certificate for that id). Refuses to replace a different id.
 */
function restoreInstallation(installation, tlsDir) {
  const m = /^inst-([a-f0-9]{32})$/.exec(installation || '');
  if (!m) return 'not needed (installation named by its public address)';
  fs.mkdirSync(tlsDir, { recursive: true, mode: 0o700 });
  const f = path.join(tlsDir, 'installation-id');
  if (fs.existsSync(f)) {
    const have = fs.readFileSync(f, 'utf8').trim();
    if (have === m[1]) return 'already in place';
    throw new Error(`${f} holds another installation id; move that TLS directory away first`);
  }
  for (const stale of ['host-key.pem', 'host-cert.pem', 'rotation.json', 'host-key.pem.next']) {
    if (fs.existsSync(path.join(tlsDir, stale))) throw new Error(`${tlsDir} already has a TLS identity; restore into an empty directory`);
  }
  writeAtomic(f, m[1] + '\n');
  return 'restored';
}

/** { contents, installation, seq }, or null for a wrong key or an altered or relabelled vault. */
// IL-08: separate authenticated financial envelope. Use the same recovery-key wrap,
// but domain-separate its encryption key and AAD from the credential vault.
const FINANCE_MAX_BYTES=48*1024*1024;
const FINANCE_JOURNAL_MAX=32*1024*1024;
function financeOutline(text){
  try{
    if(typeof text!=='string'||Buffer.byteLength(text)>FINANCE_MAX_BYTES)return null;
    const v=JSON.parse(text);
    if(v.v!==1||v.kind!=='solar-master-finance'||!INSTALLATION.test(v.installation||'')||
      !Number.isSafeInteger(v.seq)||v.seq<1||!Number.isSafeInteger(v.created)||v.created<1||
      !Number.isSafeInteger(v.journalBytes)||v.journalBytes<1||v.journalBytes>FINANCE_JOURNAL_MAX||
      !/^[a-f0-9]{64}$/.test(v.journalHash||'')||v.kdf!=='PBKDF2-SHA256'||
      !Number.isInteger(v.iter)||v.iter<100000||v.iter>5000000)return null;
    for(const [k,n] of Object.entries({salt:16,keyNonce:12,wrappedKey:48,nonce:12})){
      if(typeof v[k]!=='string'||Buffer.from(v[k],'base64').length!==n)return null;
    }
    if(typeof v.data!=='string'||Buffer.from(v.data,'base64').length!==v.journalBytes+16)return null;
    return v;
  }catch(_){return null;}
}
const financeAad=v=>Buffer.from(JSON.stringify(['solar-master-finance',1,v.installation,v.seq,v.created,v.journalBytes,v.journalHash,v.iter,v.salt,v.keyNonce,v.wrappedKey]));
const financeKey=dataKey=>crypto.createHmac('sha256',dataKey).update('solar-master-finance|data|v1').digest();
function sealFinance(journal,dataKey,wrap,{installation,seq,now=Date.now()}){
  if(typeof journal!=='string'||!journal.endsWith('\n'))throw Error('invalid financial journal');
  const bytes=Buffer.from(journal,'utf8');
  if(!INSTALLATION.test(installation||'')||!Number.isSafeInteger(seq)||seq<1||
    !Number.isSafeInteger(now)||now<1||bytes.length<1||bytes.length>FINANCE_JOURNAL_MAX||dataKey.length!==32)
    throw Error('invalid financial snapshot');
  const nonce=crypto.randomBytes(12);
  const v={v:1,kind:'solar-master-finance',installation,seq,created:now,kdf:'PBKDF2-SHA256',
    iter:wrap.iter,salt:wrap.salt,keyNonce:wrap.keyNonce,wrappedKey:wrap.wrappedKey,
    journalBytes:bytes.length,journalHash:crypto.createHash('sha256').update(bytes).digest('hex'),nonce:nonce.toString('base64')};
  v.data=gcm(financeKey(dataKey),nonce,financeAad(v),bytes).toString('base64');
  const text=JSON.stringify(v);
  if(!financeOutline(text))throw Error('invalid sealed financial snapshot');
  return text;
}
function openFinanceWithDataKey(text,dataKey){
  try{
    const v=financeOutline(text);if(!v||dataKey.length!==32)return null;
    const bytes=ungcm(financeKey(dataKey),Buffer.from(v.nonce,'base64'),financeAad(v),Buffer.from(v.data,'base64'));
    if(bytes.length!==v.journalBytes||crypto.createHash('sha256').update(bytes).digest('hex')!==v.journalHash)return null;
    const journal=bytes.toString('utf8');
    if(!journal.endsWith('\n')||!Buffer.from(journal,'utf8').equals(bytes))return null;
    return {installation:v.installation,seq:v.seq,created:v.created,journalBytes:v.journalBytes,journalHash:v.journalHash,journal};
  }catch(_){return null;}
}
function openFinance(text,recovery){
  try{
    const v=financeOutline(text),r=normalize(recovery);if(!v||!r)return null;
    const b=k=>Buffer.from(v[k],'base64');
    return openFinanceWithDataKey(text,ungcm(kek(r,b('salt'),v.iter),b('keyNonce'),AAD_KEY,b('wrappedKey')));
  }catch(_){return null;}
}

function open(text, recovery) {
  try {
    const r = normalize(recovery); if (!r) return null;
    const v = JSON.parse(text);
    if (!outline(text) || !(v.iter >= 100000 && v.iter <= 5000000)) return null;
    const b = (k) => Buffer.from(v[k], 'base64');
    const dataKey = ungcm(kek(r, b('salt'), v.iter), b('keyNonce'), AAD_KEY, b('wrappedKey'));
    if (dataKey.length !== 32) return null;
    return { contents: JSON.parse(ungcm(dataKey, b('nonce'), aadData(v.installation, v.seq), b('data')).toString('utf8')), installation: v.installation, seq: v.seq };
  } catch (e) { return null; }
}

/** The random data key of a vault or backup, opened with the owner's recovery key (null for a wrong key or a damaged wrap). */
function unwrapDataKey(wrap, recovery) {
  try {
    const r = normalize(recovery);
    if (!r || !(wrap.iter >= 100000 && wrap.iter <= 5000000)) return null;
    const b = (k) => Buffer.from(wrap[k], 'base64');
    const key = ungcm(kek(r, b('salt'), wrap.iter), b('keyNonce'), AAD_KEY, b('wrappedKey'));
    return key.length === 32 ? key : null;
  } catch (e) { return null; }
}

const toServerSettings = (contents) => {
  const s = {}; const src = (contents && contents.server) || {};
  for (const k of SERVER_FIELDS) if (typeof src[k] === 'string' && src[k]) s[k] = src[k];
  return s;
};
function fromServerSettings(env) {
  const server = {};
  for (const k of SERVER_FIELDS) if (env[k]) server[k] = env[k];
  return { v: 2, source: 'server', server };
}
const hashOf = (contents) => crypto.createHash('sha256').update(JSON.stringify(contents)).digest('hex');

/**
 * The server's vault state (a private file). [refresh] re-seals when the configuration or the installation changed and returns the
 * current sealed vault; it never re-uses a sequence number and writes the state atomically.
 */
class VaultState {
  constructor(file) { this.file = file; }
  exists() { return fs.existsSync(this.file); }
  read() {
    const st = fs.statSync(this.file);
    if (process.platform !== 'win32' && (st.mode & 0o077) !== 0) throw new Error('vault state must be readable only by its owner (chmod 600)');
    return JSON.parse(fs.readFileSync(this.file, 'utf8'));
  }
  init() {
    if (this.exists()) throw new Error('a vault already exists here; its key cannot be shown again');
    const k = newKeys();
    writeAtomic(this.file, JSON.stringify({ v: 2, dataKey: k.dataKey.toString('base64'), wrap: k.wrap, seq: 0, hash: null, installation: null, sealed: null }));
    return k.recovery;
  }
  refresh(env, installation, now = Date.now()) {
    if (!this.exists() || !installation) return null;
    const s = this.read();
    const contents = fromServerSettings(env); const h = hashOf(contents);
    if (s.sealed && s.hash === h && s.installation === installation) return { installation, seq: s.seq, vault: s.sealed };
    const seq = Math.max(s.seq + 1, now);   // milliseconds: rises across hosts too, so a rebuilt server's vault is newer
    const sealed = seal(contents, Buffer.from(s.dataKey, 'base64'), s.wrap, { installation, seq, now });
    writeAtomic(this.file, JSON.stringify({ ...s, seq, hash: h, installation, sealed }));
    return { installation, seq, vault: sealed };
  }
}

module.exports = { seal, open, outline, newKeys, newRecoveryKey, normalize, format, toServerSettings, fromServerSettings, installationOf, VaultState, writeAtomic,
  restoreInstallation, stateFile, unwrapDataKey, gcm, ungcm, DEFAULT_STATE_FILE, DEFAULT_TLS_DIR, SERVER_FIELDS,
  sealFinance,openFinance,openFinanceWithDataKey,financeOutline,FINANCE_MAX_BYTES,FINANCE_JOURNAL_MAX };

if (require.main === module) {
  const args = process.argv.slice(2);
  const opt = (name, dflt) => { const i = args.indexOf(name); if (i < 0) return dflt; const v = args[i + 1]; args.splice(i, 2); return v; };
  const tlsDir = opt('--tls-dir', process.env.TLS_DIR || DEFAULT_TLS_DIR);
  const [cmd, a, b] = args;
  const envFile = require('./env-file');
  const vaultStateFile = stateFile();
  try {
    if (cmd === 'init') {
      const key = new VaultState(vaultStateFile).init();
      // The only time the key exists outside the owner's notes.
      process.stdout.write(`Vault state created at ${vaultStateFile}. The server seals the vault itself and the controlling phone stores it in Drive.\n` +
        `Vault recovery key (write it down; keep it away from Drive, from the phone and from the backup recovery key):\n  ${format(key)}\n`);
    } else if (cmd === 'open' && a && b) {
      if (fs.existsSync(b)) throw new Error(`${b} exists; restore into a new file`);
      const key = fs.readFileSync(0, 'utf8').trim();
      const o = open(fs.readFileSync(a, 'utf8'), key);
      if (!o) { console.error('That key does not open this vault, or the vault was altered.'); process.exit(1); }
      const settings = toServerSettings(o.contents);
      const identity = restoreInstallation(o.installation, tlsDir);
      envFile.write(b, settings);
      console.log(`Restored ${Object.keys(settings).length} settings of ${o.installation} (vault #${o.seq}) to ${b} (chmod 600); ` +
        `installation identity: ${identity} (${tlsDir}). A new TLS key and a new authority journal are created at start-up: pair the ` +
        'phones again from the new QR; their archives and learned knowledge continue under the same installation. ' +
        'No authority, command or approval was restored.');
    } else { console.error('Usage: node vault.js init | node vault.js open <vault.smv> <env-file> [--tls-dir DIR]  (key on stdin; VAULT_STATE_FILE, TLS_DIR as in solar-master.service)'); process.exit(2); }
  } catch (e) { console.error('Vault: ' + e.message); process.exit(1); }
}
