#!/usr/bin/env node
// One-time check of the Google Drive backup path. It uploads ONE small, encrypted TEST bundle that holds only a made-up
// sentence (no real data, and not the real vault key) to a folder named "Solar Master backups (test)", reads it back from
// Drive, and prints OK or the error. Usage:
//   node scripts/drive_test_upload.js ~/solar-master-private/google.env ~/solar-master-private/google-token.json
'use strict';
const fs = require('fs');
const os = require('os');
const path = require('path');
const crypto = require('crypto');
const { create } = require('../server/backup-bundle');
const { createUploader } = require('../server/drive-uploader');

function readEnv(file) {
  const out = {};
  for (const line of fs.readFileSync(file, 'utf8').split(/\r?\n/)) { const m = /^([A-Z_]+)=(.*)$/.exec(line.trim()); if (m) out[m[1]] = m[2]; }
  return out;
}

(async () => {
  const [envFile, tokenFile] = process.argv.slice(2);
  if (!envFile || !tokenFile) { console.error('Usage: node scripts/drive_test_upload.js <google.env> <google-token.json>'); process.exit(2); }
  const env = readEnv(envFile);
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'drivetest-'));
  const cfg = path.join(tmp, 'config.jsonl');
  fs.writeFileSync(cfg, '{"test":"made-up sentence, no real data"}\n');
  const wrap = { iter: 1, salt: crypto.randomBytes(16).toString('base64'), keyNonce: crypto.randomBytes(12).toString('base64'), wrappedKey: crypto.randomBytes(48).toString('base64') };
  const made = create({ files: { config: cfg }, dataKey: crypto.randomBytes(32), wrap, installation: 'inst-' + crypto.randomBytes(16).toString('hex'), seqFile: path.join(tmp, 'seq') });
  const up = createUploader({ clientId: env.GOOGLE_CLIENT_ID, clientSecret: env.GOOGLE_CLIENT_SECRET, tokenFile, folderName: 'Solar Master backups (test)', keep: 3 });
  try {
    const r = await up(made.bundle, { seq: made.seq, sha256: made.sha256 });
    console.log(r.ok && r.sha256 === made.sha256 ? 'DRIVE TEST OK: uploaded and read back, size and md5 match.' : 'DRIVE TEST FAILED: unexpected answer');
  } catch (e) { console.log('DRIVE TEST FAILED: ' + (e.code || 'error') + ' - ' + String(e.message).slice(0, 160)); }
  fs.rmSync(tmp, { recursive: true, force: true });
})();
