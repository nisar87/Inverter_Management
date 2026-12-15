'use strict';
// One owner-typed secret kept in a private file (mode 600, written atomically). It is write-only from outside:
// status() says only whether a secret exists. The value is never returned, logged, or sent anywhere by this module.
const fs = require('fs');
const path = require('path');

function createSecretBox({ file, maxLen = 64 }) {
  if (!file) throw new Error('file is required');
  const status = () => { try { return { saved: fs.statSync(file).size > 0 }; } catch (_) { return { saved: false }; } };
  function save(value) {
    if (typeof value !== 'string' || value.length < 1 || value.length > maxLen || /[\u0000-\u001f\u007f]/.test(value)) return { ok: false, reason: 'invalid' };
    fs.mkdirSync(path.dirname(file), { recursive: true });
    const tmp = file + '.tmp-' + process.pid;
    const fd = fs.openSync(tmp, 'w', 0o600);
    try { fs.writeSync(fd, value + '\n'); fs.fsyncSync(fd); } finally { fs.closeSync(fd); }
    fs.chmodSync(tmp, 0o600);
    fs.renameSync(tmp, file);
    return { ok: true, saved: true };
  }
  function clear() { try { fs.unlinkSync(file); } catch (_) { /* already gone */ } return { ok: true, saved: false }; }
  /** For server code only (the read-only iSetting reader). Returns the secret or null. */
  function read() { try { const s = fs.readFileSync(file, 'utf8').replace(/\r?\n$/, ''); return s.length ? s : null; } catch (_) { return null; } }
  return { status, save, clear, read };
}
module.exports = { createSecretBox };
