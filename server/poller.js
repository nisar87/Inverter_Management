'use strict';
// Talks to the vendor. One status request per minute, no matter how many people look at the dashboard.
// The 403 rule of the vendor is respected: after a 403 nothing is sent for 65 minutes; a 429 honours a bounded Retry-After.
// Timing is monotonic, and the installation-wide cooldown (from any phone) is honoured too (CP1-06).
const fs = require('node:fs');
const REAL_BASE = 'https://smartsolar.net.pk/api/inverter/';
/** The vendor address. Only the release gate (E2E_TEST_MODE=1) may point it at a fake vendor on this machine; production always uses the real one. */
function vendorBase(env = process.env) {
  if (env.E2E_TEST_MODE !== '1' || !env.VENDOR_BASE_URL) return REAL_BASE;
  const u = String(env.VENDOR_BASE_URL);
  return /^http:\/\/(127\.0\.0\.1|localhost):\d{2,5}\/api\/inverter\/$/.test(u) ? u : REAL_BASE;
}
const BASE = vendorBase();

class Poller {
  constructor({ apiKey, fetchImpl = fetch, now = null, mono = null, intervalMs = 60_000, storeEveryMs = 55_000, cooldownMs = () => 0, onCooldown = () => {}, onSample = () => {}, pauseFile = null, log = () => {} }) {
    this.pauseFile = pauseFile; this.log = log;
    this.apiKey = apiKey; this.fetch = fetchImpl; this.now = now || (() => Date.now()); this.intervalMs = intervalMs; this.storeEveryMs = storeEveryMs; this.lastStored = null;
    this.mono = mono || (!now ? () => Number(process.hrtime.bigint() / 1_000_000n) : this.now);   // real runs use the monotonic clock (audit NEW-05)
    this.cooldownMs = cooldownMs; this.onCooldown = onCooldown; this.onSample = onSample;
    this.latest = null; this.error = null; this.pausedUntil = 0; this.pausedMono = 0; this.lastRun = null;
    this.history = []; // {t, pv, load, batt}, one per poll, last 24 h
    this.apiData = null; this.lastApiAt = null; this.liveData = null; this.liveAt = null; this.live = null;   // live = status of the live-page reader, shown to phones
    // A pause survives a restart: restarting the server must never send a request while the vendor's block is still running.
    try {
      if (pauseFile && fs.existsSync(pauseFile)) {
        const until = Number(JSON.parse(fs.readFileSync(pauseFile, 'utf8')).until), t = this.now(), left = until - t;
        if (Number.isFinite(left) && left > 0 && left <= 70 * 60_000) { this.pausedMono = this.mono() + left; this.pausedUntil = until; this.error = 'Vendor pause continues after a restart.'; }
      }
    } catch (_) { /* an unreadable file means no saved pause */ }
  }

  /** A reading arrives, from the account key ('api', about once a minute) or the live page ('live', every few seconds).
   *  Live fields win while the live reading is fresh; fields only the key knows are kept. Saved history still gets one point a minute. */
  accept(data, t, source = 'api') {
    if (source === 'live') { this.liveData = data; this.liveAt = t; } else { this.apiData = data; this.lastApiAt = t; }
    const liveFresh = this.liveAt !== null && this.liveAt !== undefined && t - this.liveAt < 60_000 && t >= this.liveAt;
    const merged = { ...(this.apiData || {}), ...(liveFresh && this.liveData ? this.liveData : {}) };
    this.latest = { fetchedAt: t, data: merged, source: liveFresh ? 'live' : 'api' };
    const d = this.latest.data;
    const pv = num(d.PV_Watt), load = num(d.Output_Load_W), batt = num(d.Batt_Status);
    // Only a sample with real numbers counts towards energy; an unreadable one is not stored as zero.
    // Fast polling keeps the live view fresh; the saved history and energy totals still get one point a minute.
    const store = this.lastStored === null || t - this.lastStored >= this.storeEveryMs || t < this.lastStored;
    if (pv !== null && load !== null && store) { this.lastStored = t; this.history.push({ t, pv, load, batt }); try { this.onSample(t, load, pv, d); } catch (_) { /* logging must never stop polling */ } }
    const cutoff = t - 24 * 3600_000;
    while (this.history.length && this.history[0].t < cutoff) this.history.shift();
  }

  async tick() {
    const t = this.now(), m = this.mono();
    const shared = this.cooldownMs();
    if (m < this.pausedMono || shared > 0) { this.pausedUntil = t + Math.max(this.pausedMono - m, shared); return 'paused'; }
    if (this.lastRun !== null && m - this.lastRun < this.intervalMs - 1000) return 'too-soon';
    if (this.inFlight) return 'busy';          // one request at a time: a slow answer cannot overlap the next tick (audit A03)
    this.inFlight = true; this.lastRun = m;
    const pause = (ms, reason, why) => {
      this.pausedMono = m + ms; this.pausedUntil = t + ms; this.error = why; this.onCooldown(ms, reason);
      try { this.log(`vendor ${reason}: paused until ${new Date(t + ms).toISOString()}`); } catch (_) { /* logging only */ }
      try { if (this.pauseFile) fs.writeFileSync(this.pauseFile, JSON.stringify({ until: t + ms, reason })); } catch (_) { /* best effort */ }
    };
    try {
      const r = await this.fetch(BASE + 'status.php', { headers: { 'X-API-KEY': this.apiKey, Accept: 'application/json' }, signal: AbortSignal.timeout(15_000) });
      if (r.status === 403) { pause(65 * 60_000, 'forbidden', 'Vendor answered 403. Paused for 65 minutes.'); return '403'; }
      if (r.status === 429) {
        const ms = retryAfterMs(r.headers && typeof r.headers.get === 'function' ? r.headers.get('retry-after') : null, t);
        pause(ms, 'rate_limited', `Vendor asked to slow down. Paused for ${Math.round(ms / 60_000)} minutes.`); return '429';
      }
      if (!r.ok) { this.error = `Vendor answered ${r.status}`; return 'error'; }
      const body = await r.json();
      if (!body || typeof body.data !== 'object' || body.data === null || Array.isArray(body.data)) { this.error = 'Vendor answer had no data'; return 'error'; }
      this.error = null;
      this.accept(body.data, t, 'api');
      return 'ok';
    } catch (e) { this.error = 'Connection problem'; return 'error'; }
    finally { this.inFlight = false; }
  }
}

/** Same bounds as the phone: at least a minute, at most the documented hour plus margin; unusable means the full pause. */
function retryAfterMs(h, now) {
  const v = String(h ?? '').trim();
  let ms = /^\d+$/.test(v) ? Number(v) * 1000 : (v ? Date.parse(v) - now : NaN);
  if (!Number.isFinite(ms)) ms = 65 * 60_000;
  return Math.min(65 * 60_000, Math.max(60_000, ms));
}

// A missing or unreadable field is unknown (null), never 0 (audit A02): a zero would be stored as a real measurement.
function num(v) { const t = String(v ?? '').trim(); if (!/^-?\d+(\.\d+)?\s*[A-Za-z%°]*$/.test(t)) return null; const n = parseFloat(t); return Number.isFinite(n) ? n : null; }

function summary(history, now = Date.now()) {
  // Rough energy for the last 24 hours from the one-minute samples (kWh = W * minutes / 60000).
  const kwh = (key) => history.reduce((a, h) => a + h[key] / 60000, 0);
  return { samples: history.length, solarKwh: +kwh('pv').toFixed(2), loadKwh: +kwh('load').toFixed(2), at: now };
}

module.exports = { vendorBase, Poller, num, summary, BASE, retryAfterMs };
