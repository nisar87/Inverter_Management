'use strict';
// Tuya cloud connector (permanent port of scripts/tuya_monitor.py). No dependencies, no network code of its own:
// the caller gives a "transport" (the real Tuya calls, or a fake in tests) and a "clock".
//
// transport = {
//   refreshToken(tokenInfo)      -> { access_token, refresh_token, expire_time (seconds), t (ms), uid }
//   fetchStatus(tokenInfo)       -> { online, status: { code: value }, ts?: { code: ms } }
//   sendCommand(tokenInfo, cmd)  -> any result   (only ever called when BOTH gates allow it)
// }
// clock = { now() -> ms }
//
// Commands are REFUSED by default. See sendCommand().
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');

// ---------- phase_a decoding (base64: 2 bytes voltage x0.1 V, 3 bytes current mA, 3 bytes power W) ----------
function decodePhaseA(b64) {
  if (typeof b64 !== 'string') return null;
  const b = Buffer.from(b64, 'base64');
  if (b.length < 8) return null;
  return {
    voltageV: b.readUInt16BE(0) / 10,
    currentA: ((b[2] << 16) | (b[3] << 8) | b[4]) / 1000,
    powerW: (b[5] << 16) | (b[6] << 8) | b[7],
  };
}

// ---------- safe error text (never show secrets) ----------
function safeError(err, secrets) {
  let text = String((err && err.message) || err || 'unknown error');
  for (const s of secrets || []) if (s && String(s).length >= 4) text = text.split(String(s)).join('***');
  // Long token-like strings are hidden. Plain words and error codes (letters and underscores only, one case) stay readable.
  text = text.replace(/[A-Za-z0-9_\-+/=]{24,}/g, (m) => (/^[a-z_]+$/.test(m) || /^[A-Z_]+$/.test(m) ? m : '***'));
  return text.slice(0, 200);
}

// ---------- atomic file save: temp file + fsync + rename, mode 0600 ----------
function saveAtomic(file, text, fsx) {
  fsx = fsx || fs;
  const dir = path.dirname(file);
  fsx.mkdirSync(dir, { recursive: true, mode: 0o700 });
  const tmp = file + '.tmp';
  const fd = fsx.openSync(tmp, 'w', 0o600);
  try { fsx.writeSync(fd, text); fsx.fsyncSync(fd); } finally { fsx.closeSync(fd); }
  fsx.renameSync(tmp, file);
  try { const d = fsx.openSync(dir, 'r'); try { fsx.fsyncSync(d); } finally { fsx.closeSync(d); } } catch (e) { /* not all systems allow it */ }
}

// Reads the state file. A missing or damaged file gives null (a half-written .tmp file is never read).
function loadJson(file, fsx) {
  try { return JSON.parse((fsx || fs).readFileSync(file, 'utf8')); } catch (e) { return null; }
}

// ---------- command ledger: append-only JSONL, each line holds the hash of the line before ----------
const GENESIS = '0'.repeat(64);
function lineHash(prev, body) { return crypto.createHash('sha256').update(prev + JSON.stringify(body)).digest('hex'); }

function verifyLedger(file) {
  let text = '';
  try { text = fs.readFileSync(file, 'utf8'); } catch (e) { return { ok: true, count: 0, lastHash: GENESIS, entries: [] }; }
  const lines = text.split('\n').filter((l) => l.length);
  let prev = GENESIS;
  const entries = [];
  for (let i = 0; i < lines.length; i++) {
    let row;
    try { row = JSON.parse(lines[i]); } catch (e) { return { ok: false, badLine: i + 1, reason: 'not json' }; }
    const body = { seq: row.seq, ts: row.ts, type: row.type, data: row.data };
    if (row.seq !== i + 1) return { ok: false, badLine: i + 1, reason: 'sequence' };
    if (row.prev !== prev) return { ok: false, badLine: i + 1, reason: 'chain' };
    if (row.hash !== lineHash(prev, body)) return { ok: false, badLine: i + 1, reason: 'hash' };
    prev = row.hash;
    entries.push(row);
  }
  return { ok: true, count: lines.length, lastHash: prev, entries };
}

class Ledger {
  constructor(file, clock) {
    this.file = file; this.clock = clock;
    const v = verifyLedger(file);
    this.broken = !v.ok;
    this.brokenReason = v.ok ? null : `line ${v.badLine}: ${v.reason}`;
    this.seq = v.ok ? v.count : 0;
    this.lastHash = v.ok ? v.lastHash : GENESIS;
    this.results = new Map(); // idempotency key -> last result data
    this.pending = new Set(); // keys with a request but no result yet (outcome unknown, e.g. after a restart)
    if (v.ok) for (const e of v.entries) {
      if (e.type === 'request' && e.data.key) this.pending.add(e.data.key);
      if (e.type === 'result' && e.data.key) { this.results.set(e.data.key, e.data); this.pending.delete(e.data.key); }
    }
  }
  // Fails closed: if the chain is broken nothing more is written (and commands are refused by the connector).
  append(type, data) {
    if (this.broken) throw new Error('ledger broken: ' + this.brokenReason);
    const body = { seq: this.seq + 1, ts: this.clock.now(), type, data };
    const hash = lineHash(this.lastHash, body);
    fs.mkdirSync(path.dirname(this.file), { recursive: true, mode: 0o700 });
    const fd = fs.openSync(this.file, 'a', 0o600);
    try { fs.writeSync(fd, JSON.stringify({ ...body, prev: this.lastHash, hash }) + '\n'); fs.fsyncSync(fd); } finally { fs.closeSync(fd); }
    this.seq = body.seq; this.lastHash = hash;
    if (type === 'request' && data.key) this.pending.add(data.key);
    if (type === 'result' && data.key) { this.results.set(data.key, data); this.pending.delete(data.key); }
  }
}

// ---------- the connector ----------
function createConnector(opts) {
  const o = opts || {};
  const clock = o.clock || { now: () => Date.now() };
  const transport = o.transport;
  const random = o.random || Math.random;
  const fsx = o.fs || fs;
  const stateFile = path.join(o.stateDir, 'tuya-state.json');
  const cfg = {
    commandsEnabled: o.commandsEnabled === true,                     // gate 1, default false
    breakerSwitchingApproved: o.breakerSwitchingApproved === true,   // gate 2, default false
    maxAgeMs: o.maxAgeMs || 30000,                                   // data older than this is not fresh
    requiredCodes: o.requiredCodes || ['phase_a'],
    refreshMarginMs: o.refreshMarginMs || 5 * 60 * 1000,             // renew the token this long before it ends
    backoffBaseMs: o.backoffBaseMs || 5000,
    backoffMaxMs: o.backoffMaxMs || 15 * 60 * 1000,
    circuitThreshold: o.circuitThreshold || 5,                       // failures in a row that open the circuit
    circuitOpenMs: o.circuitOpenMs || 5 * 60 * 1000,
    degradedAfter: o.degradedAfter || 1,
  };
  // Poll often enough that a reading is always younger than maxAgeMs; a slower poll left the data stale most of the time (grid-only load 'unknown').
  const pollEveryMs = o.pollMs || Math.min(120000, Math.floor(cfg.maxAgeMs / 3));
  const ledger = new Ledger(path.join(o.stateDir, 'command-ledger.jsonl'), clock);

  // persisted state: token info + highest fencing token handed out
  let state = loadJson(stateFile, fsx) || {};
  if (!state.tokenInfo && o.initialTokenInfo) state.tokenInfo = o.initialTokenInfo;
  if (!Number.isInteger(state.fence)) state.fence = 0;
  const save = () => saveAtomic(stateFile, JSON.stringify(state), fsx);

  const readings = {};        // code -> { value, sourceTs, receivedTs, source, lastChangeTs }
  let online = null;
  let fails = 0, lastError = null, circuitOpenUntil = 0, nextPollAt = 0, lastOkAt = null;
  let refreshing = null;      // the one running renewal (single-flight)
  let refreshCount = 0;

  const secrets = () => state.tokenInfo ? [state.tokenInfo.access_token, state.tokenInfo.refresh_token, state.tokenInfo.uid] : [];

  function tokenEnd() { const t = state.tokenInfo; return t ? t.t + t.expire_time * 1000 : 0; }

  // Exactly one renewal at a time: concurrent callers get the same promise.
  function ensureToken(force) {
    if (!state.tokenInfo) return Promise.reject(new Error('no token'));
    if (!force && tokenEnd() - clock.now() > cfg.refreshMarginMs) return Promise.resolve(state.tokenInfo);
    if (refreshing) return refreshing;
    refreshing = (async () => {
      try {
        const fresh = await transport.refreshToken(state.tokenInfo);
        state.tokenInfo = {
          t: fresh.t, uid: fresh.uid, expire_time: fresh.expire_time,
          access_token: fresh.access_token, refresh_token: fresh.refresh_token,
        };
        save();   // saved before anything else uses the new token (the old refresh token is now dead)
        refreshCount++;
        return state.tokenInfo;
      } finally { refreshing = null; }
    })();
    return refreshing;
  }

  function setReading(code, value, sourceTs, source) {
    const now = clock.now();
    const old = readings[code];
    if (old && old.sourceTs != null && sourceTs != null && sourceTs < old.sourceTs) return; // never go back in time
    const changed = !old || old.value !== value;
    readings[code] = {
      value, source, receivedTs: now,
      sourceTs: sourceTs != null ? sourceTs : null,
      lastChangeTs: changed ? now : old.lastChangeTs,
    };
  }

  // MQTT push: live data. msg = { status: { code: value }, ts?: ms }
  function handlePush(msg) {
    const ts = (msg && msg.ts) || clock.now();
    for (const [code, value] of Object.entries((msg && msg.status) || {})) setReading(code, value, ts, 'mqtt');
  }

  function backoffMs() {
    const raw = Math.min(cfg.backoffBaseMs * Math.pow(2, Math.min(fails, 10)), cfg.backoffMaxMs);
    return Math.round(raw * (0.9 + 0.2 * random())); // jitter +-10%
  }

  function onFailure(err) {
    fails++;
    lastError = safeError(err, secrets());
    const delay = backoffMs();
    nextPollAt = clock.now() + delay;
    if (fails >= cfg.circuitThreshold) circuitOpenUntil = clock.now() + cfg.circuitOpenMs;
    return delay;
  }

  // One REST poll. Respects backoff and the circuit breaker. Never throws.
  async function poll() {
    const now = clock.now();
    if (now < circuitOpenUntil) return { skipped: 'circuit-open' };
    if (now < nextPollAt) return { skipped: 'backoff' };
    try {
      const tok = await ensureToken(false);
      const res = await transport.fetchStatus(tok);
      online = res.online;
      for (const [code, value] of Object.entries(res.status || {})) {
        const srcTs = res.ts && res.ts[code] != null ? res.ts[code] : null;
        const old = readings[code];
        // REST phase_a is often stale. If the cloud gives no source time, the time we first saw this value is used.
        if (srcTs == null && code === 'phase_a' && old && old.value === value) continue; // unchanged: keep the old time
        const useTs = srcTs != null ? srcTs : (code === 'phase_a' ? now : null);
        setReading(code, value, useTs, 'rest');
      }
      fails = 0; lastError = null; circuitOpenUntil = 0; lastOkAt = now;
      nextPollAt = now + pollEveryMs;
      return { ok: true };
    } catch (err) {
      return { ok: false, retryInMs: onFailure(err), error: lastError };
    }
  }

  function health() {
    const now = clock.now();
    let state_ = 'ok';
    if (fails >= cfg.circuitThreshold || now < circuitOpenUntil) state_ = 'down';
    else if (fails >= cfg.degradedAfter) state_ = 'degraded';
    return { state: state_, consecutiveFailures: fails, circuitOpen: now < circuitOpenUntil, lastError, lastOkAt, tokenRefreshes: refreshCount };
  }

  // Values with their age. Stale data is never reported as fresh.
  function getLatest() {
    const now = clock.now();
    const values = {};
    for (const [code, r] of Object.entries(readings)) {
      const basis = r.sourceTs != null ? r.sourceTs : r.receivedTs;
      const ageMs = Math.max(0, now - basis);
      // If our own clock is now earlier than when we received it, the clock stepped back: the true age is unknown, so not fresh.
      const clockWentBack = now < r.receivedTs;
      values[code] = { value: r.value, source: r.source, sourceTs: r.sourceTs, receivedTs: r.receivedTs, ageMs, fresh: !clockWentBack && ageMs <= cfg.maxAgeMs };
    }
    if (values.phase_a) values.phase_a.decoded = decodePhaseA(values.phase_a.value);
    const h = health();
    const allFresh = cfg.requiredCodes.every((c) => values[c] && values[c].fresh);
    return { online, values, fresh: allFresh && h.state !== 'down', maxAgeMs: cfg.maxAgeMs, health: h };
  }

  // Fencing: a controller takes a new, higher token. Older tokens can no longer send commands.
  function acquireFence() { state.fence += 1; save(); return state.fence; }

  const BREAKER_CODES = new Set(['switch', 'switch_1']);

  // Every attempt is written to the ledger first (request) and last (result). Nothing is sent unless every check passes.
  async function sendCommand(req) {
    const r = req || {};
    const key = String(r.idempotencyKey || '');
    const code = String(r.code || '');
    const isBreaker = r.breakerSwitch === true || BREAKER_CODES.has(code);
    const prior = key && ledger.results.get(key);
    const finish = (outcome, extra) => {
      const data = { key, outcome, ...(extra || {}) };
      try { ledger.append('result', data); } catch (e) { /* ledger broken: still nothing was sent */ }
      return data;
    };
    if (prior) return { ...prior, duplicate: true };           // same key = same answer, nothing sent again
    // A request with no result (still running, or the server died mid-command): the outcome is unknown, so never send again.
    if (key && ledger.pending.has(key)) return { key, outcome: 'refused', reason: 'outcome-unknown', duplicate: true };
    try { ledger.append('request', { key, code, value: r.value, fence: r.fence, breakerSwitch: isBreaker }); }
    catch (e) { return { key, outcome: 'refused', reason: 'ledger-unavailable' }; }
    if (!key) return finish('refused', { reason: 'no-idempotency-key' });
    if (cfg.commandsEnabled !== true) return finish('refused', { reason: 'commands-disabled' });
    if (isBreaker && cfg.breakerSwitchingApproved !== true) return finish('refused', { reason: 'breaker-switching-not-approved' });
    if (!Number.isInteger(r.fence) || r.fence !== state.fence) return finish('fenced', { reason: 'stale-fence', current: state.fence });
    if (clock.now() < circuitOpenUntil) return finish('refused', { reason: 'circuit-open' });
    try {
      const tok = await ensureToken(false);
      const res = await transport.sendCommand(tok, { code, value: r.value });
      return finish('sent', { result: res === undefined ? null : res });
    } catch (err) {
      return finish('error', { error: safeError(err, secrets()) });
    }
  }

  return { poll, handlePush, getLatest, health, ensureToken, acquireFence, sendCommand,
    // Extra audit lines (type 'step' etc.) in the same hash chain. Throws if the chain is broken.
    appendLedger: (type, data) => ledger.append(String(type), data || {}),
    verifyLedger: () => verifyLedger(ledger.file), get fence() { return state.fence; } };
}

// Live push (MQTT) feeds the same readings as the REST poll. The cloud's REST answer for the power reading is often old and unchanged, which left
// the grid-only load 'unknown' (so no cut). Push is read only; if it cannot start, the REST poll keeps working as before. Returns { stop() } or null.
function attachPush(transport, connector, log) {
  if (!transport || typeof transport.startPush !== 'function' || !connector) return null;
  const say = typeof log === 'function' ? log : () => {};
  try {
    return transport.startPush({ getTokenInfo: () => connector.ensureToken(false), onPush: (m) => connector.handlePush(m),
      onState: (s) => say('tuya push: ' + String(s).slice(0, 60)) });
  } catch (e) { say('tuya push not started: ' + String((e && e.message) || e).slice(0, 60)); return null; }
}

module.exports = { attachPush, createConnector, decodePhaseA, safeError, saveAtomic, loadJson, verifyLedger };
