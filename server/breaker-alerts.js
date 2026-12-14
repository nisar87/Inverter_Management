'use strict';
// Tells the owner's phones when the breaker needs a human. The controller writes an "alert.event" fact; every phone shows it.
// Raised for: any critical sender alert (for example a restore that failed), and a latched breaker fault. Cleared when the fault is cleared.
// It only writes alerts. It never switches anything.
function createBreakerAlerter({ shared, authority, hostId, now = Date.now, log = () => {}, repeatMs = 30 * 60_000 }) {
  const lastRaised = new Map();   // rule -> ms
  const open = new Set();         // rules currently raised
  const id = (rule, t, cleared) => (rule + '-' + Math.floor(t / 60_000) + (cleared ? '-c' : '')).slice(0, 64);
  const write = (rule, state, title, text) => {
    try {
      if (!(authority.generation >= 1)) return false;
      const t = now();
      const r = shared.write({ deviceId: hostId, generation: authority.generation, opId: ('srv-al-' + id(rule, t, state === 'cleared')).slice(0, 64), type: 'alert.event',
        payload: { alertId: id(rule, t, state === 'cleared'), rule, state, atMs: t, title: String(title).slice(0, 120), text: String(text).slice(0, 400) } });
      if (!r || !r.ok) log('breaker alert not written: ' + (r && r.reason));
      return !!(r && r.ok);
    } catch (e) { log('breaker alert error: ' + String((e && e.message) || e).slice(0, 80)); return false; }
  };
  function raise(rule, title, text) {
    const t = now();
    if (open.has(rule) && t - (lastRaised.get(rule) || 0) < repeatMs) return false;
    lastRaised.set(rule, t); open.add(rule);
    return write(rule, 'raised', title, text);
  }
  function clear(rule, title, text) {
    if (!open.has(rule)) return false;
    open.delete(rule);
    return write(rule, 'cleared', title, text);
  }
  /** For the command sender's alert callback. Only critical ones reach the phone. */
  function fromSender(a) {
    log('breaker ' + a.level + ' ' + a.code + ': ' + a.message);
    if (a.level !== 'critical') return;
    raise(('brk_' + a.code).toLowerCase().replace(/[^a-z0-9_]/g, '_').slice(0, 32), 'Breaker needs your check', a.message);
  }
  /** Called every few seconds with the runtime status. */
  function watch(status) {
    const f = status && status.fault;
    if (f) raise('breaker_fault', 'Breaker fault: check it now', 'The server stopped all switching because of a breaker problem (' + String(f.code).slice(0, 60) + '). Check the breaker by hand. Switching stays blocked until you clear the fault.');
    else clear('breaker_fault', 'Breaker fault cleared', 'The breaker fault was cleared. Switching can work again.');
  }
  return { raise, clear, fromSender, watch };
}
module.exports = { createBreakerAlerter };
