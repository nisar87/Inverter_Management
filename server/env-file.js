'use strict';
// M05: secure runtime configuration for the coordination server. The owner keeps every server credential in ONE file outside the
// repository (default /etc/solar-master/server.env, or SOLAR_ENV_FILE), readable only by the service account. At start-up the file is
// refused when anyone but its owner can read or write it, and values already present in the process environment win.
// Format: KEY=VALUE lines; '#' comments; no shell expansion. Values are never printed.
const fs = require('fs');

const KEYS = new Set(['SOLAR_API_KEY', 'TUYA_DEVICE_ID', 'TUYA_LOCAL_KEY', 'PASSCODE_HASH', 'PORT', 'TLS_MODE', 'HOST_NAMES', 'TLS_DIR', 'PUBLIC_URL',
  'OPENSSL', 'AI_ENABLED', 'OPENAI_API_KEY', 'AI_MODEL', 'AI_INPUT_USD_PER_MTOK', 'AI_OUTPUT_USD_PER_MTOK', 'AI_CAP_MICRO_USD', 'AI_LEDGER_FILE',
  'ANTHROPIC_API_KEY', 'CLAUDE_MODEL', 'CLAUDE_INPUT_USD_PER_MTOK', 'CLAUDE_OUTPUT_USD_PER_MTOK', 'INTENSIVE_LEDGER_FILE', 'INTENSIVE_LIVE_ENABLED',
  'AUTHORITY_FILE', 'SHARED_FILE', 'MINUTE_HISTORY_FILE', 'BILLING_EVIDENCE_FILE', 'VAULT_STATE_FILE',
  'BACKUP_ENABLED', 'BACKUP_DIR', 'BACKUP_FILES', 'BACKUP_FOLDER', 'GOOGLE_CLIENT_ID', 'GOOGLE_CLIENT_SECRET', 'GOOGLE_TOKEN_FILE',
  'METER_ID', 'METER_FILE', 'METER_START_READING', 'METER_START_USED', 'METER_LIMIT', 'METER_READING_DAY', 'METER_START_DATE', 'PLAYBOOK_FILE', 'LOAD_LOG_FILE', 'POLL_INTERVAL_MS']);
// Only OpenAI and explicitly allowlisted Anthropic settings are supported. No activation flag is restored.
const FORBIDDEN = /^(GEMINI|GOOGLE_AI|MISTRAL|COHERE|GROQ)_/;

function parse(text) {
  const out = {};
  for (const [i, raw] of text.split(/\r?\n/).entries()) {
    const line = raw.trim();
    if (!line || line.startsWith('#')) continue;
    const m = /^([A-Z][A-Z0-9_]*)=(.*)$/.exec(line);
    if (!m) throw new Error(`line ${i + 1} is not KEY=VALUE`);
    const [, key, value] = m;
    if (FORBIDDEN.test(key)) throw new Error(`line ${i + 1}: ${key} is not supported (only OpenAI and Claude are supported)`);
    if (!KEYS.has(key)) throw new Error(`line ${i + 1}: unknown setting ${key}`);
    out[key] = value.replace(/^"(.*)"$/, '$1');
  }
  return out;
}

/** Loads [file] into [env] (existing values win). Throws on unsafe permissions or a malformed file; the message never contains values. */
function load(file, env = process.env, { platform = process.platform } = {}) {
  const st = fs.statSync(file);
  if (!st.isFile()) throw new Error('configuration path is not a file');
  if (platform !== 'win32' && (st.mode & 0o077) !== 0) throw new Error('configuration file must be readable only by its owner (chmod 600)');
  const values = parse(fs.readFileSync(file, 'utf8'));
  for (const [k, v] of Object.entries(values)) if (env[k] === undefined) env[k] = v;
  return Object.keys(values);
}

/** Writes [values] to [file] with mode 0600 (created that way, never widened), atomically. */
function write(file, values) {
  for (const k of Object.keys(values)) if (!KEYS.has(k)) throw new Error(`unknown setting ${k}`);
  const body = '# Solar Master server configuration. Keep private: chmod 600, never commit.\n' +
    Object.entries(values).filter(([, v]) => v !== undefined && v !== null && v !== '').map(([k, v]) => `${k}=${String(v).replace(/[\r\n]/g, '')}`).join('\n') + '\n';
  // Atomic and durable: a crash leaves the old file or the complete new one, never a partial configuration.
  const tmp = file + '.tmp-' + process.pid;
  const fd = fs.openSync(tmp, 'wx', 0o600);
  try { fs.writeSync(fd, body); fs.fsyncSync(fd); } finally { fs.closeSync(fd); }
  fs.renameSync(tmp, file);
  try { const d = fs.openSync(require('path').dirname(file), 'r'); try { fs.fsyncSync(d); } finally { fs.closeSync(d); } } catch (e) { /* not supported */ }
}

module.exports = { load, parse, write, KEYS };
