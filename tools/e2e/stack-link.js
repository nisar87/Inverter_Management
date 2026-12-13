'use strict';
// Makes a fresh single-use pairing link for a stack that is already running (the first one is used by smoke.js).
// The owner passcode of the run is kept in <out>/stack.json only for this purpose (a random value for one run).
const fs = require('node:fs'), path = require('node:path');
process.env.NODE_TLS_REJECT_UNAUTHORIZED = '0';
const dir = path.resolve(process.argv[2]);
const st = JSON.parse(fs.readFileSync(path.join(dir, 'stack.json'), 'utf8'));
(async () => {
  const base = `https://127.0.0.1:${st.serverPort}`;
  const login = await (await fetch(base + '/api/login', { method: 'POST', body: JSON.stringify({ passcode: st.passcode }) })).json();
  const pair = await (await fetch(base + '/api/authority/pair', { method: 'POST', headers: { Authorization: 'Bearer ' + login.token }, body: JSON.stringify({ name: 'E2E phone', replace: null }) })).json();
  if (!pair.link) { console.error('no link: ' + JSON.stringify(pair).slice(0, 200)); process.exit(1); }
  fs.writeFileSync(path.join(dir, 'link.txt'), pair.link); console.log('fresh link written');
})().catch((e) => { console.error(e); process.exit(1); });
