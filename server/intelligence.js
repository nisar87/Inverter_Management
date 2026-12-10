'use strict';
// FINAL-02: the controller's learned intelligence, shared with every enrolled phone so secondary phones neither learn, poll nor
// spend on AI themselves. Advisory only: no command, no tariff, no coordinates, no device identifiers. One latest snapshot,
// published by the current healthy controller only, bound to the installation's current inverter equipment epoch, and dropped
// when authority, equipment or freshness no longer hold. Strict schema; unknown fields are refused.
const HOLD = 15 * 60_000, MAX_BYTES = 32 * 1024;
const monoNow = () => Number(process.hrtime.bigint() / 1000000n);
const isObj = (v) => v !== null && typeof v === 'object' && !Array.isArray(v);
const exact = (v, keys) => isObj(v) && Object.keys(v).length === keys.length && keys.every((k) => Object.prototype.hasOwnProperty.call(v, k));
const num = (v, lo, hi) => typeof v === 'number' && Number.isFinite(v) && v >= lo && v <= hi;
const nnum = (v, lo, hi) => v === null || num(v, lo, hi);
const int = (v, lo, hi) => Number.isSafeInteger(v) && v >= lo && v <= hi;
const ts = (v) => int(v, 1, 4_000_000_000_000);
const str = (v, max) => typeof v === 'string' && v.length <= max;
const code = (v) => typeof v === 'string' && /^[A-Z0-9_]{1,48}$/.test(v);
const arr = (v, max, each) => Array.isArray(v) && v.length <= max && v.every(each);
const DATE = /^\d{4}-\d{2}-\d{2}$/;
const STRATEGIES = ['GRID_ON', 'SOLAR_BATTERY_THROUGH_NIGHT', 'SOLAR_BATTERY_THEN_GRID'];
const REPORT_KINDS = ['daily', 'weekly', 'monthly', 'anomaly', 'health'];

function validSnapshot(s) {
  if (!exact(s, ['schema', 'issuedAt', 'equipment', 'forecast', 'night', 'reserve', 'recovery', 'plan', 'decision', 'maintenance', 'pump', 'reports'])) return false;
  if (s.schema !== 1 || !ts(s.issuedAt) || !(s.equipment === null || /^[a-f0-9]{32}$/.test(s.equipment))) return false;
  const f = s.forecast;
  if (!(f === null || (exact(f, ['days', 'quality']) &&
      arr(f.days, 7, (d) => exact(d, ['date', 'lowKwh', 'kwh', 'referenceKwh']) && DATE.test(d.date) &&
        nnum(d.lowKwh, 0, 1500) && nnum(d.kwh, 0, 1500) && nnum(d.referenceKwh, 0, 1500) && (d.lowKwh === null || d.kwh === null || d.lowKwh <= d.kwh)) &&
      (f.quality === null || (exact(f.quality, ['days', 'errorPct']) && int(f.quality.days, 0, 3650) && nnum(f.quality.errorPct, 0, 1000)))))) return false;
  const n = s.night;
  if (!(n === null || (exact(n, ['fromMinute', 'toMinute', 'lowKwh', 'typicalKwh', 'highKwh', 'nights']) && int(n.fromMinute, 1, 70_000_000) &&
      int(n.toMinute, n.fromMinute + 1, n.fromMinute + 24 * 60) && num(n.lowKwh, 0, 100) && num(n.typicalKwh, n.lowKwh, 100) && num(n.highKwh, n.typicalKwh, 100) &&
      int(n.nights, 0, 3650)))) return false;
  const r = s.reserve;
  if (!exact(r, ['requiredPct', 'reasons', 'lowPct', 'uncertaintyPct', 'calibration']) || !num(r.requiredPct, 0, 100) || !arr(r.reasons, 12, code) ||
      !nnum(r.lowPct, 0, 100) || !nnum(r.uncertaintyPct, 0, 100) || !(r.calibration === null || code(r.calibration))) return false;
  const rc = s.recovery;
  if (!(rc === null || (exact(rc, ['active', 'tierA', 'reason']) && typeof rc.active === 'boolean' && (rc.tierA === null || int(rc.tierA, 0, 200)) && code(rc.reason)))) return false;
  const p = s.plan;
  if (!(p === null || (exact(p, ['chosen', 'why', 'outcomes']) && (p.chosen === null || STRATEGIES.includes(p.chosen)) && str(p.why, 600) &&
      arr(p.outcomes, 3, (o) => exact(o, ['strategy', 'feasible', 'dawnLowPct', 'gridKwhHigh', 'blockedBy']) && STRATEGIES.includes(o.strategy) &&
        typeof o.feasible === 'boolean' && nnum(o.dawnLowPct, -1000, 1000) && nnum(o.gridKwhHigh, 0, 100) && arr(o.blockedBy, 12, code))))) return false;
  const d = s.decision;
  if (!(d === null || (exact(d, ['action', 'reason', 'change', 'codes', 'atMs']) && code(d.action) && str(d.reason, 600) && str(d.change, 600) &&
      arr(d.codes, 16, code) && ts(d.atMs) && d.atMs <= s.issuedAt))) return false;
  if (!arr(s.maintenance, 40, (m) => exact(m, ['id', 'title', 'status', 'dueMs']) && /^[A-Za-z0-9_.:-]{1,64}$/.test(m.id) && str(m.title, 120) &&
      code(m.status) && (m.dueMs === null || ts(m.dueMs)))) return false;
  if (!exact(s.pump, ['evidence', 'abnormal']) || !code(s.pump.evidence) || !arr(s.pump.abnormal, 10, (a) => str(a, 160))) return false;
  if (!arr(s.reports, 10, (x) => exact(x, ['kind', 'period', 'text', 'source', 'atMs']) && REPORT_KINDS.includes(x.kind) && str(x.period, 32) &&
      str(x.text, 4000) && ['local', 'ai'].includes(x.source) && ts(x.atMs) && x.atMs <= s.issuedAt)) return false;
  return true;
}

class IntelligenceProjection {
  constructor({ isController, equipmentOf = () => null, now = Date.now, mono = monoNow }) {
    Object.assign(this, { isController, equipmentOf, now, mono });
    this.current = null; this.lastMono = null;
  }
  publish(by, p) {
    if (!exact(p, ['generation', 'snapshot']) || !int(p.generation, 1, Number.MAX_SAFE_INTEGER)) return { ok: false, reason: 'invalid' };
    if (p.snapshot !== null && (Buffer.byteLength(JSON.stringify(p.snapshot)) > MAX_BYTES || !validSnapshot(p.snapshot))) return { ok: false, reason: 'invalid' };
    if (!this.isController(by, p.generation)) return { ok: false, reason: 'not_controller' };
    const now = this.now(), m = this.mono();
    if (!ts(now) || (this.lastMono !== null && m < this.lastMono)) { this.current = null; return { ok: false, reason: 'invalid_clock' }; }
    this.lastMono = m;
    if (p.snapshot === null) { this.current = null; return { ok: true }; }
    const s = p.snapshot;
    if (s.issuedAt > now || now - s.issuedAt > HOLD) return { ok: false, reason: 'expired' };
    // Learned claims are bound to the installation's current inverter: a snapshot for other equipment is refused.
    const equipment = this.equipmentOf();
    if (equipment && s.equipment !== equipment) return { ok: false, reason: 'equipment_changed' };
    const prev = this.current;
    if (prev && prev.by === by && prev.generation === p.generation && s.issuedAt < prev.snapshot.issuedAt) return { ok: false, reason: 'older' };
    // Repeated delivery of the same snapshot is idempotent.
    if (prev && prev.by === by && prev.generation === p.generation && s.issuedAt === prev.snapshot.issuedAt)
      return JSON.stringify(s) === JSON.stringify(prev.snapshot) ? { ok: true } : { ok: false, reason: 'conflict' };
    this.current = { by, generation: p.generation, snapshot: JSON.parse(JSON.stringify(s)), receivedAt: now, receivedMono: m };
    return { ok: true };
  }
  read() {
    const c = this.current;
    if (!c) return { ok: true, snapshot: null };
    const now = this.now(), m = this.mono(), age = m - c.receivedMono;
    const equipment = this.equipmentOf();
    if (!ts(now) || m < this.lastMono || !int(age, 0, HOLD - 1) || !this.isController(c.by, c.generation) || now < c.receivedAt ||
        (equipment && c.snapshot.equipment !== equipment)) { this.current = null; return { ok: true, snapshot: null }; }
    this.lastMono = m;
    return { ok: true, snapshot: { by: c.by, generation: c.generation, receivedAt: c.receivedAt, ageMs: age, data: JSON.parse(JSON.stringify(c.snapshot)) } };
  }
}
module.exports = { IntelligenceProjection, validSnapshot, HOLD, MAX_BYTES };
