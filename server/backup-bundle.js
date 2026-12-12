'use strict';
// Encrypted, authenticated backup bundle of the config-sync journal, the minute history and the energy ledger.
// Same sealed-envelope style as the vault and intensive-backup.js: one JSON text, AES-256-GCM, the data key wrapped by the vault
// recovery key. The bundle key is HMAC(dataKey, "solar-master-backup-bundle|data|v1"), so it differs from the vault and finance keys.
//
//   { v:1, kind:"solar-master-backup-bundle", installation, seq, created, manifestSha256, kdf, iter, salt, keyNonce, wrappedKey, nonce, data }
//   data = AES-256-GCM(bundleKey, JSON{ manifest:[{name,bytes,sha256}], files:{name: base64} }, aad = all header fields above)
//
// The header (installation, seq, manifest hash, key wrap) is authenticated, so a bundle cannot be relabelled or have its manifest
// swapped. seq only rises (the larger of last+1 and the clock in ms, kept in seqFile). The recovery key is never stored.
//
// Uploading is NOT here. runBackup() is the one place where an uploader plugs in: it gets the finished, already verified text.
// A backup counts as 'completed' only after it verified AND the uploader confirmed the same SHA-256; otherwise it is never called done.
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const { unwrapDataKey, gcm, ungcm, writeAtomic } = require('./vault');

// Logical name -> file name used on restore. Only these can be in a bundle.
const NAMES = { config: 'config-sync.jsonl', minuteHistory: 'minute-history.jsonl', energyLedger: 'energy-ledger.jsonl' };
const MAX_TOTAL = 150 * 1024 * 1024;       // plain bytes in one bundle (the minute history alone may reach 96 MiB)
const INSTALLATION = /^(inst-[a-f0-9]{32}|origin-[a-f0-9]{16})$/;
const sha = (b) => crypto.createHash('sha256').update(b).digest('hex');
const bundleKey = (dataKey) => crypto.createHmac('sha256', dataKey).update('solar-master-backup-bundle|data|v1').digest();
const aadOf = (v) => Buffer.from(JSON.stringify(['solar-master-backup-bundle', 1, v.installation, v.seq, v.created, v.manifestSha256, v.iter, v.salt, v.keyNonce, v.wrappedKey]));
const dataKeyOf = (key, header) => key.dataKey || (key.recovery ? unwrapDataKey(header, key.recovery) : null);

/** Whole lines only: a journal being appended to may end in a half-written line, which is cut off from the copy. */
function readWholeLines(file) {
  const b = fs.readFileSync(file);
  return b.subarray(0, b.lastIndexOf(10) + 1);
}

/**
 * @param files   { config, minuteHistory, energyLedger } paths (config required, the others optional)
 * @param dataKey 32-byte vault data key; wrap: { iter, salt, keyNonce, wrappedKey } as in the vault state file
 * @param seqFile private file holding the last sequence number used
 * @returns {{bundle, seq, sha256, manifest}} only after the bundle was opened again and checked (see verify)
 */
function create({ files, dataKey, wrap, installation, seqFile, now = Date.now() }) {
  if (!INSTALLATION.test(installation || '')) throw new Error('a bundle belongs to an installation');
  if (!Buffer.isBuffer(dataKey) || dataKey.length !== 32) throw new Error('bad data key');
  if (!files || !files.config) throw new Error('the config journal is required');
  const manifest = [], contents = {}; let total = 0;
  for (const [name, file] of Object.entries(files)) {
    if (!NAMES[name]) throw new Error(`not a backup file: ${name}`);
    if (!file) continue;
    const bytes = readWholeLines(file);
    total += bytes.length;
    manifest.push({ name, bytes: bytes.length, sha256: sha(bytes) });
    contents[name] = bytes.toString('base64');
  }
  if (total > MAX_TOTAL) throw new Error('backup too large');
  manifest.sort((a, b) => (a.name < b.name ? -1 : 1));
  let last = 0;
  try { last = Number(fs.readFileSync(seqFile, 'utf8')) || 0; } catch (e) { if (e.code !== 'ENOENT') throw e; }
  const seq = Math.max(last + 1, now);
  const nonce = crypto.randomBytes(12);
  const v = { v: 1, kind: 'solar-master-backup-bundle', installation, seq, created: now, manifestSha256: sha(JSON.stringify(manifest)),
    kdf: 'PBKDF2-SHA256', iter: wrap.iter, salt: wrap.salt, keyNonce: wrap.keyNonce, wrappedKey: wrap.wrappedKey, nonce: nonce.toString('base64') };
  v.data = gcm(bundleKey(dataKey), nonce, aadOf(v), Buffer.from(JSON.stringify({ manifest, files: contents }))).toString('base64');
  const bundle = JSON.stringify(v);
  const checked = verify(bundle, { dataKey }, { installation });
  if (!checked) throw new Error('the new bundle did not verify; it is discarded');
  writeAtomic(seqFile, String(seq));       // the number is used up only once the bundle exists
  return { bundle, seq, sha256: sha(Buffer.from(bundle)), manifest };
}

/** Opens a bundle fully; { header, manifest, files:{name:Buffer} } or null for anything wrong (wrong key, damage, truncation). */
function open(text, key, installation) {
  try {
    if (typeof text !== 'string' || Buffer.byteLength(text) > MAX_TOTAL * 2) return null;
    const v = JSON.parse(text);
    if (v.v !== 1 || v.kind !== 'solar-master-backup-bundle' || !INSTALLATION.test(v.installation || '') || !Number.isSafeInteger(v.seq) || v.seq < 1 ||
        !Number.isSafeInteger(v.created) || !/^[a-f0-9]{64}$/.test(v.manifestSha256 || '')) return null;
    if (installation && v.installation !== installation) return null;
    const dk = dataKeyOf(key || {}, v);
    if (!dk || dk.length !== 32) return null;
    const plain = JSON.parse(ungcm(bundleKey(dk), Buffer.from(v.nonce, 'base64'), aadOf(v), Buffer.from(v.data, 'base64')).toString('utf8'));
    if (sha(JSON.stringify(plain.manifest)) !== v.manifestSha256 || !Array.isArray(plain.manifest) || !plain.manifest.some((m) => m.name === 'config')) return null;
    const files = {};
    for (const m of plain.manifest) {
      if (!NAMES[m.name] || files[m.name] || typeof plain.files[m.name] !== 'string') return null;
      const b = Buffer.from(plain.files[m.name], 'base64');
      if (b.length !== m.bytes || sha(b) !== m.sha256) return null;
      files[m.name] = b;
    }
    if (Object.keys(plain.files).length !== plain.manifest.length) return null;
    return { header: v, manifest: plain.manifest, files };
  } catch (e) { return null; }
}

/**
 * Checks a bundle end to end: authentication, installation, manifest hash, every file's size and SHA-256.
 * @param key { recovery } (the 26-character recovery key) or { dataKey }
 * @returns {{installation, seq, created, sha256, manifest}|null}
 */
function verify(bundle, key, { installation } = {}) {
  const o = open(bundle, key, installation);
  return o ? { installation: o.header.installation, seq: o.header.seq, created: o.header.created, sha256: sha(Buffer.from(bundle)), manifest: o.manifest } : null;
}

/**
 * Writes the files of a verified bundle into destDir (created 0700 if missing), each with mode 0600.
 * Refuses, before writing anything, if any target already exists. Never overwrites.
 */
function restore(bundle, key, destDir, { installation } = {}) {
  const o = open(bundle, key, installation);
  if (!o) throw new Error('bundle not verified; nothing restored');
  fs.mkdirSync(destDir, { recursive: true, mode: 0o700 });
  const targets = Object.keys(o.files).map((n) => path.join(destDir, NAMES[n]));
  for (const t of targets) {
    try { fs.lstatSync(t); throw new Error(`${t} already exists; restore into an empty directory`); } catch (e) { if (e.code !== 'ENOENT') throw e; }
  }
  const made = [];
  try {
    Object.keys(o.files).forEach((n, i) => {
      const fd = fs.openSync(targets[i], 'wx', 0o600); made.push(targets[i]);
      try { fs.writeSync(fd, o.files[n]); fs.fsyncSync(fd); } finally { fs.closeSync(fd); }
      fs.chmodSync(targets[i], 0o600);
    });
  } catch (e) { for (const f of made) { try { fs.unlinkSync(f); } catch (_) { /* best effort */ } } throw e; }
  return { seq: o.header.seq, restored: targets };
}

/**
 * The uploader boundary. [uploader] is async (bundleText, {seq, sha256, installation}) => {ok:true, sha256} and is supplied by
 * whoever later adds the Google Drive upload. Result status:
 *   'failed'    the bundle could not be made or verified
 *   'sealed'    verified, but no uploader was given: it exists only on this host, so it is NOT reported as a completed backup
 *   'completed' verified, uploaded, and the uploader confirmed the same SHA-256
 *   'not_uploaded' the uploader failed or confirmed something else
 */
async function runBackup(options, uploader = null) {
  let made;
  try { made = create(options); } catch (e) { return { status: 'failed', reason: e.message }; }
  if (!uploader) return { status: 'sealed', seq: made.seq, sha256: made.sha256, bundle: made.bundle };
  try {
    const r = await uploader(made.bundle, { seq: made.seq, sha256: made.sha256, installation: options.installation });
    if (r && r.ok === true && r.sha256 === made.sha256) return { status: 'completed', seq: made.seq, sha256: made.sha256 };
  } catch (e) { /* falls through */ }
  return { status: 'not_uploaded', seq: made.seq, sha256: made.sha256, bundle: made.bundle };
}

module.exports = { create, verify, restore, runBackup, NAMES };
