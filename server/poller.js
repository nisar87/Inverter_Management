'use strict';
// Talks to the vendor. One status request per minute, no matter how many people look at the dashboard.
// The 403 rule of the vendor is respected: after a 403 nothing is sent for 65 minutes; a 429 honours a bounded Retry-After.
// Timing is monotonic, and the installation-wide cooldown (from any phone) is honoured too (CP1-06).
const BASE = 'https://smartsolar.net.pk/api/inverter/';

class Poller {
  constructor({ apiKey, fetchImpl = fetch, now = () => Date.now(), mono = null, intervalMs = 60_000, cooldownMs = () => 0, onCooldown = () => {} }) {
    this.apiKey = apiKey; this.fetch = fetchImpl; this.now = now; this.intervalMs = intervalMs;
    this.mono = mono || (now === Date.now || !now ? () => Number(process.hrtime.bigint() / 1_000_000n) : now);
    this.cooldownMs = cooldownMs; this.onCooldown = onCooldown;
    this.latest = null; this.error = null; this.pausedUntil = 0; this.pausedMono = 0; this.lastRun = null;
    this.history = []; // {t, pv, load, batt}, one per poll, last 24 h
  }

  async tick() {
    const t = this.now(), m = this.mono();
    const shared = this.cooldownMs();
    if (m < this.pausedMono || shared > 0) { this.pausedUntil = t + Math.max(this.pausedMono - m, shared); return 'paused'; }
    if (this.lastRun !== null && m - this.lastRun < this.intervalMs - 1000) return 'too-soon';
    this.lastRun = m;
    const pause = (ms, reason, why) => { this.pausedMono = m + ms; this.pausedUntil = t + ms; this.error = why; this.onCooldown(ms, reason); };
    try {
      const r = await this.fetch(BASE + 'status.php', { headers: { 'X-API-KEY': this.apiKey, Accept: 'application/json' } });
      if (r.status === 403) { pause(65 * 60_000, 'forbidden', 'Vendor answered 403. Paused for 65 minutes.'); return '403'; }
      if (r.status === 429) {
        const ms = retryAfterMs(r.headers && typeof r.headers.get === 'function' ? r.headers.get('retry-after') : null, t);
        pause(ms, 'rate_limited', `Vendor asked to slow down. Paused for ${Math.round(ms / 60_000)} minutes.`); return '429';
      }
      if (!r.ok) { this.error = `Vendor answered ${r.status}`; return 'error'; }
      const body = await r.json();
      this.latest = { fetchedAt: t, data: body.data || {} };
      this.error = null;
      const d = this.latest.data;
      this.history.push({ t, pv: num(d.PV_Watt), load: num(d.Output_Load_W), batt: num(d.Batt_Status) });
      const cutoff = t - 24 * 3600_000;
      while (this.history.length && this.history[0].t < cutoff) this.history.shift();
      return 'ok';
    } catch (e) { this.error = 'Connection problem'; return 'error'; }
  }
}

/** Same bounds as the phone: at least a minute, at most the documented hour plus margin; unusable means the full pause. */
function retryAfterMs(h, now) {
  const v = String(h ?? '').trim();
  let ms = /^\d+$/.test(v) ? Number(v) * 1000 : (v ? Date.parse(v) - now : NaN);
  if (!Number.isFinite(ms)) ms = 65 * 60_000;
  return Math.min(65 * 60_000, Math.max(60_000, ms));
}

function num(v) { const n = parseFloat(String(v ?? '').replace(/[^0-9.\-]/g, '')); return Number.isFinite(n) ? n : 0; }

function summary(history, now = Date.now()) {
  // Rough energy for the last 24 hours from the one-minute samples (kWh = W * minutes / 60000).
  const kwh = (key) => history.reduce((a, h) => a + h[key] / 60000, 0);
  return { samples: history.length, solarKwh: +kwh('pv').toFixed(2), loadKwh: +kwh('load').toFixed(2), at: now };
}

module.exports = { Poller, num, summary, BASE, retryAfterMs };
