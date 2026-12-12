'use strict';
// Glue for the daily Google Drive backup. Everything here is OFF unless BACKUP_ENABLED=1.
// The vault key is typed ONCE by the owner on the server (loopback only) and lives in memory only. After a restart the backup waits (state 'locked').
const path = require('path');
const { createBackupRunner } = require('./backup-runner');
const { unwrapDataKey } = require('./vault');
const fs = require('fs');

const LOOPBACK = new Set(['127.0.0.1', '::1', '::ffff:127.0.0.1']);
const isLoopback = (addr) => LOOPBACK.has(String(addr || ''));

/** Builds the runner and the unlock holder. Returns null when backup is not enabled. */
function buildBackup(e, { installation, vaultStateFile, createUploader, now = Date.now, logger = console } = {}) {
  if (e.BACKUP_ENABLED !== '1') return null;
  const dir = e.BACKUP_DIR || path.dirname(vaultStateFile);
  const files = (e.BACKUP_FILES || '').split(',').map((x) => x.trim()).filter(Boolean);
  let dataKey = null;
  const uploader = e.GOOGLE_CLIENT_ID && e.GOOGLE_CLIENT_SECRET && e.GOOGLE_TOKEN_FILE
    ? createUploader({ clientId: e.GOOGLE_CLIENT_ID, clientSecret: e.GOOGLE_CLIENT_SECRET, tokenFile: e.GOOGLE_TOKEN_FILE, folderName: e.BACKUP_FOLDER || 'Solar Master backups', keep: 14 })
    : null;
  const runner = createBackupRunner({ enabled: true, now, stateFile: path.join(dir, 'backup-state.json'), files, vaultStateFile,
    getDataKey: () => dataKey, installation, uploader, logger });
  return {
    runner,
    status: () => ({ ...runner.status(), configured: !!uploader && files.length > 0 }),
    unlocked: () => !!dataKey,
    /** Returns true when the recovery key opens this vault's wrap. The key itself is never kept, only the derived data key (in memory). */
    unlock(recovery) {
      try {
        const wrap = JSON.parse(fs.readFileSync(vaultStateFile, 'utf8'));
        const k = unwrapDataKey(wrap, recovery);
        if (!k) return false;
        dataKey = k; return true;
      } catch (err) { return false; }
    },
    lock() { if (dataKey) dataKey.fill(0); dataKey = null; },
  };
}

module.exports = { buildBackup, isLoopback };
