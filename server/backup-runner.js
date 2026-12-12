'use strict';
// Scheduler-friendly backup runner. No timers here: the server calls tick() from its own timer.
// Disabled unless enabled:true. The data key comes ONLY from the injected getDataKey() (null = vault locked: do nothing, quietly).
// A backup counts as successful only when runBackup returns 'completed' (uploader verified the same SHA-256).
// State (last attempt / success / error text) is kept in a private file, atomically. Error text never carries secrets.
const fs = require('fs');
const { runBackup, verify } = require('./backup-bundle');
const { writeAtomic } = require('./vault');

const DAY = 24 * 3600 * 1000, HOUR = 3600 * 1000;

/** Short, fixed-vocabulary error text: long hex/base64-like runs are masked and the length is capped. */
function safeText(s) {
  return String(s || 'failed').replace(/[A-Za-z0-9+/=_-]{24,}/g, '[x]').replace(/[\r\n]+/g, ' ').slice(0, 160);
}

function createBackupRunner({ enabled = false, now = Date.now, stateFile, files, vaultStateFile, getDataKey, installation, uploader,
  intervalMs = DAY, retryMs = HOUR, logger = console } = {}) {
  let running = false, locked = false;
  const log = (m) => { try { if (logger && logger.log) logger.log(m); } catch (e) { /* ignore */ } };

  function load() {
    try {
      const s = JSON.parse(fs.readFileSync(stateFile, 'utf8'));
      return { lastSuccessAt: Number(s.lastSuccessAt) || null, lastAttemptAt: Number(s.lastAttemptAt) || null,
        lastError: typeof s.lastError === 'string' ? safeText(s.lastError) : null };
    } catch (e) { return { lastSuccessAt: null, lastAttemptAt: null, lastError: null }; }
  }
  function save(s) { writeAtomic(stateFile, JSON.stringify(s), 0o600); }

  function nextDueAt(s) {
    if (s.lastError && s.lastAttemptAt && (!s.lastSuccessAt || s.lastAttemptAt >= s.lastSuccessAt)) return s.lastAttemptAt + retryMs;
    if (s.lastSuccessAt) return s.lastSuccessAt + intervalMs;
    return now();
  }

  function status() {
    if (!enabled) return { enabled: false, lastSuccessAt: null, lastAttemptAt: null, lastError: null, nextDueAt: null, state: 'disabled' };
    const s = load(), due = nextDueAt(s);
    let state = 'ok';
    if (locked) state = 'locked';
    else if (s.lastError) state = 'failing';
    else if (now() >= due) state = 'due';
    return { enabled: true, lastSuccessAt: s.lastSuccessAt, lastAttemptAt: s.lastAttemptAt, lastError: s.lastError, nextDueAt: due, state };
  }

  /** Call from a timer. Resolves a short outcome string; never throws. */
  async function tick() {
    if (!enabled) return 'disabled';
    if (running) return 'busy';
    running = true;
    try {
      const s = load();
      if (now() < nextDueAt(s)) return 'not_due';
      let dataKey = null;
      try { dataKey = getDataKey(); } catch (e) { dataKey = null; }
      if (!dataKey) { locked = true; return 'locked'; }
      locked = false;
      let outcome, error = null;
      const at = now();
      try {
        const wrap = JSON.parse(fs.readFileSync(vaultStateFile, 'utf8'));
        const r = await runBackup({ files, dataKey, wrap: { iter: wrap.iter, salt: wrap.salt, keyNonce: wrap.keyNonce, wrappedKey: wrap.wrappedKey },
          installation, seqFile: stateFile + '.seq', now: at }, uploader);
        if (r.status === 'completed') outcome = 'completed';
        else if (r.status === 'failed') error = 'backup failed: ' + safeText(r.reason);
        else if (r.status === 'sealed') error = 'no uploader: backup was not stored off this host';
        else error = 'upload was not confirmed';
      } catch (e) { error = 'backup could not run'; }
      const next = { lastAttemptAt: at, lastSuccessAt: error ? s.lastSuccessAt : at, lastError: error };
      try { save(next); } catch (e) { log('backup state could not be saved'); }
      log(error ? `backup failed (${error})` : 'backup completed');
      return error ? 'failed' : 'completed';
    } finally { running = false; }
  }

  return { tick, status };
}

/** Opens a bundle to prove it can be restored. Writes nothing. key: { recovery } or { dataKey }. */
function restoreCheck({ bundleText, key, installation }) {
  const v = verify(bundleText, key, { installation });
  return v ? { ok: true, seq: v.seq, created: v.created, files: v.manifest.map((m) => m.name) } : { ok: false };
}

module.exports = { createBackupRunner, restoreCheck, safeText };
