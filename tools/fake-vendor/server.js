'use strict';
// A fake of the solar vendor's status service, for the release gate only. It never leaves this machine.
//   GET  /api/inverter/status.php   (header X-API-KEY)  ->  { status, data: {...} } shaped like the real answer
//   POST /__mode  { mode, slowMs? }  normal | slow | 403 | 429 | gaps | overload (3600 W load) | fault (inverter error text)
//   GET  /__log                      every request seen: who, what, when (the gate checks that only the server asked)
// Anything other than a status read is answered 404 and marked "unexpected": the app must never command the vendor.
const http = require('node:http');

const KARACHI_OFFSET_MS = 5 * 3600_000;
const MON = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];
const p2 = (n) => String(n).padStart(2, '0');

/** "Update: 07:18 13-Dec-26" in Asia/Karachi (UTC+5, no daylight saving). */
function updateText(tMs) {
  const d = new Date(tMs + KARACHI_OFFSET_MS);
  return `Update: ${p2(d.getUTCHours())}:${p2(d.getUTCMinutes())} ${d.getUTCDate()}-${MON[d.getUTCMonth()]}-${p2(d.getUTCFullYear() % 100)}`;
}

/** A believable winter day, a pure function of the time so charts are different over 1 h, 6 h and 24 h. */
function numbers(tMs) {
  const d = new Date(tMs + KARACHI_OFFSET_MS);
  const hour = d.getUTCHours() + d.getUTCMinutes() / 60 + d.getUTCSeconds() / 3600;
  const sun = Math.max(0, Math.sin(((hour - 7) / 10) * Math.PI));           // 07:00..17:00
  const pv = Math.round(sun * 2600 * (0.9 + 0.1 * Math.sin(tMs / 240_000)));
  const load = Math.round(900 + 500 * Math.sin(tMs / 1_800_000) + 300 * Math.sin(tMs / 97_000) + (hour > 18 && hour < 23 ? 400 : 0));
  const soc = Math.round(Math.min(100, Math.max(20, 55 + 40 * Math.sin(((hour - 6) / 24) * 2 * Math.PI))));
  const battV = +(23.5 + soc * 0.05 + (pv > load ? 0.4 : -0.2)).toFixed(1);
  const net = pv - load;
  const charge = net > 0 ? Math.min(40, +(net / battV).toFixed(1)) : 0;
  const discharge = net < 0 && pv < 400 ? +(Math.min(60, -net / battV)).toFixed(1) : 0;
  const grid = pv + (discharge > 0 ? 0 : 0) >= load ? 0 : Math.max(0, load - pv);
  return { hour, pv, load, soc, battV, charge, discharge, grid };
}

/** The "data" object, with the units the real service puts after its numbers. */
function reading(tMs) {
  const n = numbers(tMs);
  const gridOn = n.grid > 0 || n.pv < 300;
  return {
    AC_Volt: gridOn ? '239.5 V' : '0 V', AC_Freq: gridOn ? '49.7 HZ' : '0 HZ', AC_Watt: `${n.grid} W`, AC_Amp: `${(n.grid / 239.5).toFixed(2)} A`,
    Output_Volt: '239.5 V', Output_Freq: '49.7 HZ',
    PV_Volt: n.pv > 0 ? '119.4 V' : '0 V', PV_Watt: `${n.pv} W`, PV_Amp: `${(n.pv / 120).toFixed(1)} A`, PV_Efi: n.pv > 0 ? '97 %' : '0 %',
    Output_Load_A: `${(n.load / 239.5).toFixed(1)} A`, Output_Load_W: `${n.load} W`, Output_Load_VA: `${Math.round(n.load * 1.03)} VA`, Output_Load_P: `${Math.round(n.load / 3200 * 100)} %`,
    Batt_Volt: `${n.battV} V`, Batt_Status: `${n.soc} %`,
    Batt_Charge_A: `${n.charge} A`, Batt_Charge_W: `${Math.round(n.charge * n.battV)} W`, Batt_Discharge_A: `${n.discharge} A`, Batt_Discharge_W: `${Math.round(n.discharge * n.battV)} W`,
    In_Mode: gridOn ? 'Line Mode' : 'Battery Mode', Inv_Temp: '27 C, 25 C', Inv_Fan: '30 %', Dev_Error: 'No Error', Batt_Charg_Mode: 'Solar first',
    Last_Update: updateText(tMs),
  };
}

/** One row per minute for the load log, the same shape the real server writes (numbers only). */
function seedRows(nowMs, hours = 26) {
  const rows = []; const start = Math.floor((nowMs - hours * 3600_000) / 60_000) * 60_000;
  for (let t = start; t <= nowMs; t += 60_000) {
    const d = reading(t); const row = {};
    for (const k of ['AC_Volt', 'AC_Freq', 'AC_Watt', 'AC_Amp', 'Output_Volt', 'Output_Freq', 'PV_Volt', 'PV_Watt', 'PV_Amp', 'PV_Efi', 'Output_Load_W', 'Output_Load_VA', 'Output_Load_P', 'Output_Load_A', 'Batt_Volt', 'Batt_Status', 'Batt_Charge_A', 'Batt_Charge_W', 'Batt_Discharge_A', 'Batt_Discharge_W'])
      row[k] = parseFloat(d[k]);
    rows.push({ t, load: row.Output_Load_W, pv: row.PV_Watt, row });
  }
  return rows;
}

function createFakeVendor({ apiKey, now = Date.now, wait = (ms) => new Promise((r) => setTimeout(r, ms)) } = {}) {
  if (!apiKey) throw new Error('apiKey is required');
  const state = { mode: 'normal', slowMs: 6000, gapToggle: false };
  const log = [];
  const server = http.createServer(async (req, res) => {
    const send = (code, obj, headers = {}) => { res.writeHead(code, { 'Content-Type': 'application/json', ...headers }); res.end(JSON.stringify(obj)); };
    const url = req.url.split('?')[0];
    const entry = { t: now(), method: req.method, path: url, remote: req.socket.remoteAddress, hasKey: !!req.headers['x-api-key'], mode: state.mode, unexpected: false };
    if (url === '/__mode' && req.method === 'POST') {
      let b = ''; for await (const c of req) b += c;
      try { const j = JSON.parse(b || '{}'); if (!['normal', 'slow', '403', '429', 'gaps', 'overload', 'fault'].includes(j.mode)) return send(400, { error: 'unknown mode' }); state.mode = j.mode; if (Number.isFinite(j.slowMs)) state.slowMs = j.slowMs; return send(200, { mode: state.mode }); }
      catch (_) { return send(400, { error: 'bad body' }); }
    }
    if (url === '/__log' && req.method === 'GET') return send(200, { log });
    if (!(url === '/api/inverter/status.php' && req.method === 'GET')) { entry.unexpected = true; log.push(entry); return send(404, { message: 'Not found' }); }
    log.push(entry);
    if (req.headers['x-api-key'] !== apiKey) return send(401, { message: 'API key rejected' });
    if (state.mode === '403') return send(403, { message: 'Forbidden' });
    if (state.mode === '429') return send(429, { message: 'Too many requests' }, { 'Retry-After': '60' });
    if (state.mode === 'gaps') { state.gapToggle = !state.gapToggle; if (state.gapToggle) return send(500, { message: 'Temporary problem' }); }
    if (state.mode === 'slow') await wait(state.slowMs);
    const data = reading(now());
    // Warning scenarios for the gate: a linked phone must raise the matching warning from the server's reading.
    if (state.mode === 'overload') Object.assign(data, { Output_Load_W: '3600 W', Output_Load_VA: '3700 VA', Output_Load_P: '112 %' });
    if (state.mode === 'fault') data.Dev_Error = 'Fault 07';
    return send(200, { status: 'success', data });
  });
  return { server, state, log };
}

module.exports = { createFakeVendor, reading, seedRows, updateText, numbers };

if (require.main === module) {
  const arg = (n, d) => { const i = process.argv.indexOf('--' + n); return i > 0 ? process.argv[i + 1] : d; };
  const apiKey = process.env.FAKE_VENDOR_KEY || arg('key');
  if (!apiKey) { console.error('Give the fake key with --key or FAKE_VENDOR_KEY (a made-up value, never a real one).'); process.exit(1); }
  const port = Number(arg('port', 18080));
  const { server } = createFakeVendor({ apiKey });
  server.listen(port, '127.0.0.1', () => console.log(`fake vendor listening on 127.0.0.1:${port}`));
}
