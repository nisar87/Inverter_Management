'use strict';
// Solar Master web server. No dependencies. Configuration only through environment variables:
//   SOLAR_API_KEY        the vendor key (never written to disk or to any log)
//   PASSCODE_HASH        output of: node hash.js <passcode>
//   PORT                 default 8080
const http = require('http');
const fs = require('fs');
const path = require('path');
const { Sessions } = require('./auth');
const { Poller, summary } = require('./poller');

function create({ apiKey, passcodeHash, fetchImpl, now }) {
  const poller = new Poller({ apiKey, fetchImpl, now });
  const sessions = new Sessions();
  const page = fs.readFileSync(path.join(__dirname, 'public', 'index.html'));

  const send = (res, code, body, type = 'application/json') => {
    res.writeHead(code, { 'Content-Type': type, 'Cache-Control': 'no-store', 'X-Content-Type-Options': 'nosniff' });
    res.end(typeof body === 'string' || Buffer.isBuffer(body) ? body : JSON.stringify(body));
  };
  const readBody = (req) => new Promise((ok) => { let b = ''; req.on('data', (c) => { b += c; if (b.length > 4096) req.destroy(); }); req.on('end', () => ok(b)); });
  const tokenOf = (req) => (req.headers.authorization || '').replace(/^Bearer /, '');

  const server = http.createServer(async (req, res) => {
    // One owner, one passcode: lock out by account, not by network address (behind a proxy every visitor shares one address).
    const ip = 'owner';
    if (req.method === 'GET' && req.url === '/') return send(res, 200, page, 'text/html; charset=utf-8');
    if (req.method === 'POST' && req.url === '/api/login') {
      let pass = ''; try { pass = JSON.parse(await readBody(req)).passcode; } catch (e) { /* bad body */ }
      const r = sessions.login(ip, pass, passcodeHash);
      if (r.locked) return send(res, 429, { error: 'Too many wrong tries. Wait and try again.' });
      return r.ok ? send(res, 200, { token: r.token }) : send(res, 401, { error: 'Wrong passcode' });
    }
    if (req.url.startsWith('/api/') && !sessions.valid(tokenOf(req))) return send(res, 401, { error: 'Sign in first' });
    if (req.method === 'GET' && req.url === '/api/status')
      return send(res, 200, { status: poller.latest, error: poller.error, pausedUntil: poller.pausedUntil });
    if (req.method === 'GET' && req.url === '/api/summary') return send(res, 200, summary(poller.history, (now || Date.now)()));
    if (req.method === 'GET' && req.url === '/api/history') return send(res, 200, poller.history);
    return send(res, 404, { error: 'Not found' });
  });
  return { server, poller, sessions };
}

if (require.main === module) {
  const apiKey = process.env.SOLAR_API_KEY, hash = process.env.PASSCODE_HASH;
  if (!apiKey || !hash) { console.error('Set SOLAR_API_KEY and PASSCODE_HASH.'); process.exit(1); }
  const { server, poller } = create({ apiKey, passcodeHash: hash });
  setInterval(() => poller.tick(), 15_000); // tick() itself keeps to one request a minute
  poller.tick();
  server.listen(process.env.PORT || 8080, () => console.log('Solar Master server listening'));
}

module.exports = { create };
