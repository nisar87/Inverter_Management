'use strict';
// A pretend phone, in Node, for the gate's first half and for local runs: joins with the pairing link and then reads
// what the real app reads, for a while, and checks the things that went wrong for the owner.
//   node tools/e2e/smoke.js <stack-dir> [seconds=90]
const fs = require('node:fs');
const path = require('node:path');
process.env.NODE_TLS_REJECT_UNAUTHORIZED = '0';
const dir = path.resolve(process.argv[2] || '.');
const secs = Number(process.argv[3] || 90);
const st = JSON.parse(fs.readFileSync(path.join(dir, 'stack.json'), 'utf8'));
const link = new URL(fs.readFileSync(path.join(dir, 'link.txt'), 'utf8').replace('solarmaster://pair?', 'http://x/?'));
const base = `https://127.0.0.1:${st.serverPort}`;
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const fails = [];
const check = (ok, msg) => { if (!ok) { fails.push(msg); console.error('FAIL: ' + msg); } else console.log('ok: ' + msg); };

(async () => {
  const red = await fetch(base + '/api/pair/redeem', { method: 'POST', body: JSON.stringify({ code: link.searchParams.get('c'), deviceId: 'e2e-smoke', name: 'smoke' }) });
  const joined = await red.json(); check(red.status === 200 && joined.ok, 'phone joins with the link');
  const tok = joined.credential || joined.token || joined.deviceToken;
  check(!!tok, 'phone got its own credential');
  const H = { 'X-Device-Token': tok };
  let good = 0, bad = 0, lastAt = 0, backward = 0; const t0 = Date.now();
  while (Date.now() - t0 < secs * 1000) {
    const r = await fetch(base + '/api/device/vendor/status', { headers: H });
    const j = r.ok ? await r.json() : null; const s = j && j.status;
    if (r.ok && s && s.data && s.data.Batt_Volt && s.data.Output_Load_W && Date.now() - s.fetchedAt < 20000) { good++; const f = s.fetchedAt || 0; if (f && f < lastAt) backward++; lastAt = Math.max(lastAt, f); } else { bad++; if (bad < 4) console.error('bad status ' + r.status + ' ' + JSON.stringify(j).slice(0, 160)); }
    await sleep(5000);
  }
  check(good > 0 && bad === 0, `server answers every poll with a reading while healthy (${good} good, ${bad} bad)`);
  check(backward === 0, 'reading time never goes backwards');
  const r1 = await (await fetch(base + '/api/device/series?minutes=60', { headers: H })).json();
  const r6 = await (await fetch(base + '/api/device/series?minutes=360', { headers: H })).json();
  const r24 = await (await fetch(base + '/api/device/series?minutes=1440', { headers: H })).json();
  check(r1.samples > 30 && r6.samples > r1.samples && r24.samples > r6.samples, `series grows with range (${r1.samples}/${r6.samples}/${r24.samples})`);
  check(JSON.stringify(r1.series) !== JSON.stringify(r6.series) && JSON.stringify(r6.series) !== JSON.stringify(r24.series), 'charts differ between 1 h, 6 h and 24 h');
  const log = (await (await fetch(`http://127.0.0.1:${st.vendorPort}/__log`)).json()).log;
  check(log.length >= Math.min(10, secs / 6), `server polled the fake vendor (${log.length} requests)`);
  check(!log.some((e) => e.unexpected), 'nobody asked the vendor for anything but a status read');
  check(log.every((e) => e.remote === '127.0.0.1' || e.remote === '::ffff:127.0.0.1'), 'only the server (this machine) asked the vendor');
  console.log(fails.length ? `SMOKE FAILED (${fails.length})` : 'SMOKE PASSED');
  process.exit(fails.length ? 1 : 0);
})().catch((e) => { console.error(e); process.exit(1); });
