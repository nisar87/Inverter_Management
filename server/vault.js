'use strict';
// M06: the optional encrypted credential recovery vault, in the SAME format the phone writes (core/CredentialVault.kt), so either side
// can open the other's vault when the phone, the server or both are lost.
//
//   { "v":1, "kind":"solar-master-vault", "created":ms, "kdf":"PBKDF2-SHA256", "iter":N, "salt":b64,
//     "keyNonce":b64, "wrappedKey":b64,   AES-256-GCM(KEK, dataKey, aad "solar-master-vault|key|v1"), KEK = PBKDF2(recovery key)
//     "nonce":b64, "data":b64 }           AES-256-GCM(dataKey, JSON contents, aad "solar-master-vault|data|v1")
//
// The vault recovery key (26 characters, shown once) is never written next to the vault. A vault holds credentials and connection
// settings ONLY. It never holds the authority journal, device credentials, pending commands or commissioning approvals, so restoring
// it never restores who controls the installation: phones must be enrolled again by the owner and switching stays as commissioned.
//
// CLI (run on the server host; values are never printed):
//   node vault.js seal <env-file> <out.smv>       seals the allowlisted server settings; prints a NEW recovery key once
//   node vault.js open <vault.smv> <env-file>     asks for the recovery key on stdin, writes the settings to <env-file> (chmod 600)
const crypto = require('crypto');
const fs = require('fs');

const ALPHABET = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789';
const RECOVERY_CHARS = 26;
const ITERATIONS = 210000;
const AAD_KEY = Buffer.from('solar-master-vault|key|v1');
const AAD_DATA = Buffer.from('solar-master-vault|data|v1');
// What a vault may carry. Anything else in a vault is ignored on restore.
const SERVER_FIELDS = ['SOLAR_API_KEY', 'TUYA_DEVICE_ID', 'TUYA_LOCAL_KEY', 'PASSCODE_HASH', 'OPENAI_API_KEY', 'AI_ENABLED', 'AI_MODEL',
  'AI_INPUT_USD_PER_MTOK', 'AI_OUTPUT_USD_PER_MTOK', 'AI_CAP_MICRO_USD', 'TLS_MODE', 'HOST_NAMES', 'PUBLIC_URL'];
const NEVER = ['authority', 'deviceToken', 'device_token', 'pendingCommands', 'commands', 'commissioning', 'controller', 'AUTHORITY_FILE'];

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

/** Contents are cleaned before sealing: forbidden fields are refused outright. */
function clean(contents) {
  const json = JSON.stringify(contents);
  for (const f of NEVER) if (new RegExp(`"${f}"`).test(json)) throw new Error(`a vault never carries ${f}`);
  return contents;
}

function seal(contents, recovery, { iterations = ITERATIONS, now = Date.now() } = {}) {
  const r = normalize(recovery); if (!r) throw new Error('invalid recovery key');
  const salt = crypto.randomBytes(16), keyNonce = crypto.randomBytes(12), nonce = crypto.randomBytes(12), dataKey = crypto.randomBytes(32);
  const out = { v: 1, kind: 'solar-master-vault', created: now, kdf: 'PBKDF2-SHA256', iter: iterations, salt: salt.toString('base64'),
    keyNonce: keyNonce.toString('base64'), wrappedKey: gcm(kek(r, salt, iterations), keyNonce, AAD_KEY, dataKey).toString('base64'),
    nonce: nonce.toString('base64'), data: gcm(dataKey, nonce, AAD_DATA, Buffer.from(JSON.stringify(clean(contents)))).toString('base64') };
  dataKey.fill(0);
  return JSON.stringify(out);
}

/** The contents, or null for a wrong key or an altered vault. */
function open(text, recovery) {
  try {
    const r = normalize(recovery); if (!r) return null;
    const v = JSON.parse(text);
    if (v.v !== 1 || v.kind !== 'solar-master-vault' || !(v.iter >= 100000 && v.iter <= 5000000)) return null;
    const b = (k) => Buffer.from(v[k], 'base64');
    const dataKey = ungcm(kek(r, b('salt'), v.iter), b('keyNonce'), AAD_KEY, b('wrappedKey'));
    if (dataKey.length !== 32) return null;
    return JSON.parse(ungcm(dataKey, b('nonce'), AAD_DATA, b('data')).toString('utf8'));
  } catch (e) { return null; }
}

/** Server settings from a vault made by the server or by the phone (inverter key and breaker credentials). */
function toServerSettings(contents) {
  const s = {};
  const src = contents && contents.server ? contents.server : {};
  for (const k of SERVER_FIELDS) if (typeof src[k] === 'string' && src[k]) s[k] = src[k];
  if (!s.SOLAR_API_KEY && typeof contents.inverterKey === 'string' && contents.inverterKey) s.SOLAR_API_KEY = contents.inverterKey;
  if (!s.TUYA_DEVICE_ID && contents.tuya && contents.tuya.id && contents.tuya.key) { s.TUYA_DEVICE_ID = String(contents.tuya.id); s.TUYA_LOCAL_KEY = String(contents.tuya.key); }
  return s;
}

function fromServerSettings(env) {
  const server = {};
  for (const k of SERVER_FIELDS) if (env[k]) server[k] = env[k];
  return { v: 1, source: 'server', server };
}

module.exports = { seal, open, newRecoveryKey, normalize, format, toServerSettings, fromServerSettings, SERVER_FIELDS };

if (require.main === module) {
  const [cmd, a, b] = process.argv.slice(2);
  const envFile = require('./env-file');
  try {
    if (cmd === 'seal' && a && b) {
      const env = envFile.parse(fs.readFileSync(a, 'utf8'));
      const key = newRecoveryKey();
      fs.writeFileSync(b, seal(fromServerSettings(env), key), { mode: 0o600, flag: 'wx' });
      // The only time the key exists outside the owner's notes. It is not written anywhere.
      process.stdout.write(`Vault written to ${b}. Upload it to the SolarMaster-vault folder in your Google Drive.\n` +
        `Vault recovery key (write it down; keep it away from the vault and from the archive recovery key):\n  ${format(key)}\n`);
    } else if (cmd === 'open' && a && b) {
      const key = fs.readFileSync(0, 'utf8').trim();
      const c = open(fs.readFileSync(a, 'utf8'), key);
      if (!c) { console.error('That key does not open this vault, or the vault was altered.'); process.exit(1); }
      const settings = toServerSettings(c);
      envFile.write(b, settings);
      console.log(`Restored ${Object.keys(settings).length} settings to ${b} (chmod 600). Phones must be enrolled again; no authority was restored.`);
    } else { console.error('Usage: node vault.js seal <env-file> <out.smv> | node vault.js open <vault.smv> <env-file>  (key on stdin)'); process.exit(2); }
  } catch (e) { console.error('Vault: ' + e.message); process.exit(1); }
}
