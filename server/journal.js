'use strict';
// Shared durable-journal helpers for the authority and AI ledgers: single-writer lock, torn-tail repair and an append
// that fails closed. A journal line is one JSON object ending in a newline.
const fs = require('fs');
const crypto = require('crypto');

function pidAlive(pid) {
  if (!Number.isInteger(pid) || pid <= 0) return false;
  try { process.kill(pid, 0); return true; } catch (e) { return e.code === 'EPERM'; }
}

function readLock(path) {
  try {
    const [pid, token] = fs.readFileSync(path, 'utf8').trim().split(':');
    return { pid: Number(pid), token: token || '' };
  } catch (e) { return null; }
}

/**
 * One writer per journal. Returns { release }. A lock whose owner process is gone is replaced, but only while holding a
 * second short-lived recovery lock and after re-reading the lock, so two starting processes cannot both delete it and
 * both believe they own the journal. If the recovery lock itself is left behind, startup refuses (fail closed) and the
 * operator must remove it after confirming no server is running. Limit: liveness is a pid check, so a recycled pid
 * keeps a dead owner's lock in place (also fail closed).
 */
function acquireLock(file) {
  const lock = file + '.lock', recover = file + '.lock.recover';
  const mine = `${process.pid}:${crypto.randomBytes(8).toString('hex')}`;
  const create = (path) => { const fd = fs.openSync(path, 'wx', 0o600); try { fs.writeSync(fd, mine); fs.fsyncSync(fd); } finally { fs.closeSync(fd); } };
  const release = () => {
    const cur = readLock(lock);
    if (cur && `${cur.pid}:${cur.token}` === mine) { try { fs.unlinkSync(lock); } catch (e) { /* already gone */ } }
  };
  try { create(lock); }
  catch (e) {
    if (e.code !== 'EEXIST') throw e;
    const seen = readLock(lock);
    if (!seen || pidAlive(seen.pid)) throw new Error('Journal is in use by another process');
    try { create(recover); } catch (err) {
      if (err.code === 'EEXIST') throw new Error('Journal lock recovery is in progress or was interrupted: remove ' + recover + ' only if no server is running');
      throw err;
    }
    try {
      const again = readLock(lock);
      if (again && (again.pid !== seen.pid || again.token !== seen.token)) throw new Error('Journal is in use by another process');
      if (again && pidAlive(again.pid)) throw new Error('Journal is in use by another process');
      try { fs.unlinkSync(lock); } catch (err) { if (err.code !== 'ENOENT') throw err; }
      create(lock);
    } finally { try { fs.unlinkSync(recover); } catch (err) { /* ignore */ } }
  }
  const exitRelease = () => release();
  process.once('exit', exitRelease);
  return { release: () => { process.removeListener('exit', exitRelease); release(); }, path: lock };
}

/**
 * Reads every complete line. A final line without a newline is a torn write: it is cut off (or, if it is complete JSON
 * missing only its newline, completed) BEFORE anything is appended, so a new record can never be glued onto old bytes.
 * Any other unreadable line means the journal cannot be trusted and is reported as corrupt.
 * @returns {{events: object[], corrupt: string|null, repaired: string|null}}
 */
function loadAndRepair(file) {
  if (!file || !fs.existsSync(file)) return { events: [], corrupt: null, repaired: null };
  const buf = fs.readFileSync(file);
  const text = buf.toString('utf8');
  const events = []; let repaired = null;
  const cut = text.lastIndexOf('\n') + 1;               // bytes up to here are newline-terminated lines
  const body = text.slice(0, cut), tail = text.slice(cut);
  let n = 0;
  for (const line of body.split('\n')) {
    n++;
    if (!line.trim()) continue;
    let e; try { e = JSON.parse(line); } catch (err) { return { events, corrupt: `line ${n} is not valid JSON`, repaired }; }
    if (!e || typeof e !== 'object' || Array.isArray(e)) return { events, corrupt: `line ${n} is not an object`, repaired };
    events.push(e);
  }
  if (tail.length) {
    let ok = null; try { ok = JSON.parse(tail); } catch (err) { /* torn */ }
    try {
      if (ok && typeof ok === 'object' && !Array.isArray(ok)) { events.push(ok); fs.appendFileSync(file, '\n'); repaired = 'completed final line'; }
      else { fs.truncateSync(file, Buffer.byteLength(body, 'utf8')); repaired = 'removed torn final line'; }
      const fd = fs.openSync(file, 'r+'); try { fs.fsyncSync(fd); } finally { fs.closeSync(fd); }
    } catch (err) { return { events, corrupt: 'could not repair the journal tail', repaired }; }
  }
  return { events, corrupt: null, repaired };
}

/**
 * Appends one record durably. Failing to even open the file changes nothing and is safe to report. A failure or short
 * write after the file was opened leaves the on-disk state uncertain, so the caller must stop using this journal
 * (fault) until a restart re-reads and repairs it.
 * @returns {void} throws Error with .uncertain = true when the disk state may differ from memory
 */
function appendDurable(file, event) {
  const line = Buffer.from(JSON.stringify(event) + '\n', 'utf8');
  const fd = fs.openSync(file, 'a', 0o600);               // throws with nothing written
  try {
    const written = fs.writeSync(fd, line);
    if (written !== line.length) throw new Error('short journal write');
    fs.fsyncSync(fd);
  } catch (e) { e.uncertain = true; throw e; } finally { try { fs.closeSync(fd); } catch (e) { /* ignore */ } }
}

module.exports = { acquireLock, loadAndRepair, appendDurable, pidAlive };
