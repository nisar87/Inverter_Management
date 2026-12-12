'use strict';
// Independent read-back for the command sender: "is the grid line closed?" taken from the inverter's own AC input
// (vendor Smart Solar feed, polled about once a minute). It is NOT the Tuya command reply and NOT the Tuya cloud.
// Grid input present (AC volts at or above gridOnV) = breaker closed. A real power cut looks the same as an open
// breaker, so a mismatch makes the sender raise a fault and alert; it never sends another command because of it.
// Use it with readbackTimeoutMs of about 3 minutes (the vendor feed is slow). Unreadable or stale = no reading.
const num = (v) => { const t = String(v ?? '').trim(); return /^-?\d+(\.\d+)?/.test(t) ? parseFloat(t) : null; };

function createVendorReadBreaker({ getLatest, now = Date.now, gridOnV = 180, maxAgeMs = 150_000 }) {
  if (typeof getLatest !== 'function') throw new Error('getLatest is required');
  return async function readBreaker() {
    const l = getLatest();
    if (!l || !l.data || !Number.isFinite(l.fetchedAt)) throw new Error('no inverter reading');
    const ageMs = now() - l.fetchedAt;
    if (ageMs < 0 || ageMs > maxAgeMs) throw new Error('inverter reading is stale');
    const v = num(l.data.AC_Volt);
    if (v === null) throw new Error('no AC volts in reading');
    return { closed: v >= gridOnV, ageMs, source: 'vendor-grid-input' };
  };
}
module.exports = { createVendorReadBreaker };
