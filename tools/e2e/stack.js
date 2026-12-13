'use strict';
// Starts the whole fake world for the release gate, all on this machine:
//   fake vendor  <- the REAL server (HOST_COLLECTS=1, 5 s polling, E2E_TEST_MODE=1)  <- the phone (emulator) or smoke.js
//   a logging proxy that records every host the phone tries to reach (the phone must never ask the vendor itself)
// Writes <out>/stack.json (ports, pids, link) and keeps running until stopped (SIGTERM / Ctrl-C).
// Nothing here is a real key, a real passcode or a real vendor address.
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const net = require('node:net');
const crypto = require('node:crypto');
const { spawn } = require('node:child_process');
const { createFakeVendor, seedRows } = require('../fake-vendor/server');
const { hashPasscode } = require('../../server/auth');

const arg = (n, d) => { const i = process.argv.indexOf('--' + n); return i > 0 ? process.argv[i + 1] : d; };
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

function startProxy(logFile) {
  const seen = [];
  const server = net.createServer((c) => {
    c.once('data', (buf) => {
      const line = buf.toString('latin1').split('\r\n')[0];
      const m = /^CONNECT ([^ :]+):(\d+)/.exec(line) || /^[A-Z]+ https?:\/\/([^/ :]+)(?::(\d+))?/.exec(line);
      const host = m ? m[1] : '?';
      seen.push({ t: Date.now(), host, line: line.slice(0, 120) });
      fs.appendFileSync(logFile, JSON.stringify({ t: Date.now(), host }) + '\n');
      // Only the local machine is allowed through; everything else is refused, which is what we want to prove.
      if (host === '10.0.2.2' || host === '127.0.0.1' || host === 'localhost') {
        const up = net.connect(Number(m[2] || 443), '127.0.0.1', () => { if (/^CONNECT/.test(line)) { c.write('HTTP/1.1 200 OK\r\n\r\n'); } else { up.write(buf); } c.pipe(up); up.pipe(c); });
        up.on('error', () => c.destroy()); c.on('error', () => up.destroy());
      } else { c.end('HTTP/1.1 403 Refused by the test gate\r\n\r\n'); }
    });
    c.on('error', () => {});
  });
  return { server, seen };
}

async function main() {
  const out = path.resolve(arg('out', fs.mkdtempSync(path.join(os.tmpdir(), 'sm-e2e-'))));
  const host = arg('host', '127.0.0.1');             // the name the phone uses for this machine (10.0.2.2 inside the emulator)
  const serverPort = Number(arg('port', 8443));
  const fakeKey = 'FAKE-' + crypto.randomBytes(12).toString('hex');   // made-up, one run only
  const passcode = crypto.randomBytes(9).toString('hex');            // one run only
  fs.mkdirSync(out, { recursive: true });
  const state = path.join(out, 'state'); fs.mkdirSync(state, { recursive: true });

  const fv = createFakeVendor({ apiKey: fakeKey });
  await new Promise((r) => fv.server.listen(Number(arg('vendor-port', 0)), '127.0.0.1', r));
  const vendorPort = fv.server.address().port;

  const proxyLog = path.join(out, 'proxy.log');
  const proxy = startProxy(proxyLog);
  await new Promise((r) => proxy.server.listen(Number(arg('proxy-port', 0)), '0.0.0.0', r));
  const proxyPort = proxy.server.address().port;

  // 26 hours of history, so the 1 h / 6 h / 24 h charts have different, real-looking content from the first second.
  const loadLog = path.join(state, 'load-log.jsonl');
  fs.writeFileSync(loadLog, seedRows(Date.now(), 26).map((r) => JSON.stringify(r)).join('\n') + '\n');

  const env = {
    PATH: process.env.PATH, HOME: process.env.HOME || out,
    PASSCODE_HASH: hashPasscode(passcode), SOLAR_API_KEY: fakeKey,
    TLS_MODE: 'local', HOST_NAMES: host, PORT: String(serverPort), TLS_DIR: path.join(state, 'tls'),
    HOST_COLLECTS: '1', POLL_INTERVAL_MS: '5000',
    E2E_TEST_MODE: '1', VENDOR_BASE_URL: `http://127.0.0.1:${vendorPort}/api/inverter/`,
    LOAD_LOG_FILE: loadLog, AUTHORITY_FILE: path.join(state, 'authority.jsonl'), SHARED_FILE: path.join(state, 'shared.jsonl'),
    CONFIG_FILE: path.join(state, 'config.jsonl'), MINUTE_HISTORY_FILE: path.join(state, 'minute-history.jsonl'),
    BILLING_EVIDENCE_FILE: path.join(state, 'billing-evidence.jsonl'), VENDOR_PAUSE_FILE: path.join(state, 'vendor-pause.json'),
    AI_LEDGER_FILE: path.join(state, 'ai-ledger.jsonl'),
  };
  const logFd = fs.openSync(path.join(out, 'server.log'), 'a');
  const child = spawn(process.execPath, [path.join(__dirname, '..', '..', 'server', 'server.js')], { env, stdio: ['ignore', logFd, logFd] });
  let dead = false; child.on('exit', (c) => { dead = true; console.error('server exited', c); });

  const base = `https://127.0.0.1:${serverPort}`;
  process.env.NODE_TLS_REJECT_UNAUTHORIZED = '0';   // test machine only: the server's own self-signed certificate
  let up = false;
  for (let i = 0; i < 120 && !dead; i++) { try { const r = await fetch(base + '/api/hello'); if (r.ok) { up = true; break; } } catch (_) { /* not yet */ } await sleep(500); }
  if (!up) { console.error('server did not start; see ' + path.join(out, 'server.log')); process.exit(2); }

  const login = await (await fetch(base + '/api/login', { method: 'POST', body: JSON.stringify({ passcode }) })).json();
  const pair = await (await fetch(base + '/api/authority/pair', { method: 'POST', headers: { Authorization: 'Bearer ' + login.token }, body: JSON.stringify({ name: 'E2E phone' }) })).json();
  if (!pair.link) { console.error('no pairing link: ' + JSON.stringify(pair).slice(0, 200)); process.exit(3); }
  fs.writeFileSync(path.join(out, 'link.txt'), pair.link);
  fs.writeFileSync(path.join(out, 'stack.json'), JSON.stringify({ out, host, serverPort, vendorPort, proxyPort, fakeKey, passcode, pids: { stack: process.pid, server: child.pid }, ready: Date.now() }, null, 1), { mode: 0o600 });
  console.log('stack ready: ' + out);

  // Small control port so the walk can switch the fake vendor mode and read what it saw.
  const stop = () => { try { child.kill('SIGTERM'); } catch (_) {} fv.server.close(); proxy.server.close(); setTimeout(() => process.exit(0), 300); };
  process.on('SIGTERM', stop); process.on('SIGINT', stop);
  fs.writeFileSync(path.join(out, 'vendor-log-hint.txt'), `GET http://127.0.0.1:${vendorPort}/__log ; POST /__mode`);
}
main().catch((e) => { console.error(e); process.exit(1); });
