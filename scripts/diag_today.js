'use strict';
// Read-only report: today's solar, load and battery by hour (Pakistan time) from minute-history.jsonl. Changes nothing.
// usage: node diag_today.js [/path/minute-history.jsonl] [daysAgo]
const fs = require('fs');
const file = process.argv[2] || '/var/lib/solar-master/minute-history.jsonl';
const ago = Number(process.argv[3] || 0);
const PK = 5 * 3600000;
const dayStart = Math.floor((Date.now() + PK) / 86400000 - ago) * 86400000 - PK;
const rows = new Map();
for (const line of fs.readFileSync(file, 'utf8').split('\n')) {
  if (!line.trim()) continue;
  let e; try { e = JSON.parse(line); } catch (_) { continue; }
  if (e.type !== 'minute-batch-v1') continue;
  for (const s of e.samples) { const t = s.minute * 60000; if (t >= dayStart && t < dayStart + 86400000) rows.set(s.minute, s); }
}
const by = {};
for (const s of rows.values()) {
  const h = Math.floor((s.minute * 60000 + PK) / 3600000) % 24;
  (by[h] = by[h] || []).push(s);
}
const avg = (a, k) => { const v = a.map((x) => x[k]).filter((x) => typeof x === 'number'); return v.length ? Math.round(v.reduce((p, c) => p + c, 0) / v.length) : '-'; };
const max = (a, k) => { const v = a.map((x) => x[k]).filter((x) => typeof x === 'number'); return v.length ? Math.round(Math.max(...v)) : '-'; };
console.log('hour(PKT) n | pvAvg pvMax | loadAvg loadMax | pv>=500&>=load | battV chgA | acV | mode');
for (const h of Object.keys(by).map(Number).sort((a, b) => a - b)) {
  const a = by[h];
  const ok = a.filter((s) => s.pvW >= 500 && s.pvW >= s.loadW).length;
  console.log(String(h).padStart(2, '0') + ' ' + String(a.length).padStart(2) + ' | ' + avg(a, 'pvW') + ' ' + max(a, 'pvW') + ' | ' + avg(a, 'loadW') + ' ' + max(a, 'loadW') + ' | ' + ok + ' | ' + avg(a, 'battV') + ' ' + avg(a, 'chargeA') + ' | ' + avg(a, 'acV') + ' | ' + (a[a.length - 1].mode || '-'));
}
