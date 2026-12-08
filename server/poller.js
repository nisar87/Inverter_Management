'use strict';
// Talks to the vendor. One status request per minute, no matter how many people look at the dashboard.
// The 403 rule of the vendor is respected: after a 403 nothing is sent for 65 minutes.
const BASE = 'https://smartsolar.net.pk/api/inverter/';

class Poller {
  constructor({ apiKey, fetchImpl = fetch, now = () => Date.now(), intervalMs = 60_000 }) {
    this.apiKey = apiKey; this.fetch = fetchImpl; this.now = now; this.intervalMs = intervalMs;
    this.latest = null; this.error = null; this.pausedUntil = 0; this.lastRun = 0;
    this.history = []; // {t, pv, load, batt}, one per poll, last 24 h
  }

  async tick() {
    const t = this.now();
    if (t < this.pausedUntil) return 'paused';
    if (t - this.lastRun < this.intervalMs - 1000) return 'too-soon';
    this.lastRun = t;
    try {
      const r = await this.fetch(BASE + 'status.php', { headers: { 'X-API-KEY': this.apiKey, Accept: 'application/json' } });
      if (r.status === 403) { this.pausedUntil = t + 65 * 60_000; this.error = 'Vendor answered 403. Paused for 65 minutes.'; return '403'; }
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

function num(v) { const n = parseFloat(String(v ?? '').replace(/[^0-9.\-]/g, '')); return Number.isFinite(n) ? n : 0; }

function summary(history, now = Date.now()) {
  // Rough energy for the last 24 hours from the one-minute samples (kWh = W * minutes / 60000).
  const kwh = (key) => history.reduce((a, h) => a + h[key] / 60000, 0);
  return { samples: history.length, solarKwh: +kwh('pv').toFixed(2), loadKwh: +kwh('load').toFixed(2), at: now };
}

module.exports = { Poller, num, summary, BASE };
