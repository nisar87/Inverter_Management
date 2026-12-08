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
const { AiBudget } = require('./ai-budget');
const { Authority } = require('./authority');
const { AiAdvisor } = require('./ai-advisor');
const { createOpenAiProvider } = require('./ai-openai');

function create({ apiKey, passcodeHash, fetchImpl, now, ai, authority }) {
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
    if (req.url.startsWith('/api/authority/')) {
      // Shared controller state. Intent and transfers are recorded here; this host never switches equipment itself.
      if (!authority) return send(res, 404, { error: 'Authority is not configured' });
      if (req.method === 'GET' && req.url === '/api/authority/status') return send(res, 200, authority.status());
      if (req.method === 'POST') {
        let b; try { b = JSON.parse(await readBody(req)) || {}; } catch (e) { return send(res, 400, { error: 'Bad request' }); }
        const routes = {
          '/api/authority/enroll': () => authority.enroll(b.deviceId, b.name),
          '/api/authority/heartbeat': () => authority.heartbeat(b.deviceId, b.generation),
          '/api/authority/transfer/begin': () => authority.beginTransfer(b.from, b.to),
          '/api/authority/transfer/accept': () => authority.acceptTransfer(b.to, b.nonce),
          '/api/authority/transfer/cancel': () => authority.cancelTransfer(b.by),
          '/api/authority/takeover': () => authority.takeover(b.to, { acknowledged: b.acknowledged }),
          '/api/authority/revoke': () => authority.revoke(b.deviceId),
          '/api/authority/intent': () => authority.submitIntent({ deviceId: b.deviceId, opId: b.opId, mode: b.mode }),
        };
        if (req.url === '/api/authority/authorize') {
          const r = authority.authorizeAutomatic({ deviceId: b.deviceId, controllerGeneration: b.controllerGeneration, intentGen: b.intentGen });
          return send(res, r.allowed ? 200 : 409, r);
        }
        if (routes[req.url]) { const r = routes[req.url](); return send(res, r.ok ? 200 : 409, r); }
      }
      return send(res, 404, { error: 'Not found' });
    }
    if (req.url.startsWith('/api/ai/')) {
      // Optional, read-only advisor. It never receives or returns anything that can drive equipment.
      if (!ai) return send(res, 404, { error: 'AI advisor is not configured' });
      if (req.method === 'GET' && req.url === '/api/ai/status')
        return send(res, 200, { enabled: ai.advisor.enabled, capMicroUsd: ai.budget.cap, spentMicroUsd: ai.budget.spent(), remainingMicroUsd: ai.budget.remaining(), note: 'Application ledger, not the provider balance.' });
      if (req.method === 'POST' && req.url === '/api/ai/report') {
        let body; try { body = JSON.parse(await readBody(req)); } catch (e) { return send(res, 400, { error: 'Bad request' }); }
        const r = await ai.advisor.report({ kind: body && body.kind, period: body && body.period, evidence: body && body.evidence });
        return send(res, r.status === 'ok' || r.status === 'cached' ? 200 : r.status === 'invalid_request' || r.status === 'no_evidence' ? 400 : 409, r);
      }
      if (req.method === 'POST' && req.url === '/api/ai/cap') {
        try { ai.budget.setCap(JSON.parse(await readBody(req)).capMicroUsd); return send(res, 200, { capMicroUsd: ai.budget.cap }); }
        catch (e) { return send(res, 400, { error: 'Invalid cap' }); }
      }
    }
    return send(res, 404, { error: 'Not found' });
  });
  return { server, poller, sessions };
}

if (require.main === module) {
  const apiKey = process.env.SOLAR_API_KEY, hash = process.env.PASSCODE_HASH;
  if (!apiKey || !hash) { console.error('Set SOLAR_API_KEY and PASSCODE_HASH.'); process.exit(1); }
  const e = process.env;
  let ai;
  if (e.AI_ENABLED === '1') {
    // Fail closed: every value is required and nothing has a default price or model.
    const prices = { inputUsdPerMTok: Number(e.AI_INPUT_USD_PER_MTOK), outputUsdPerMTok: Number(e.AI_OUTPUT_USD_PER_MTOK) };
    if (!e.OPENAI_API_KEY || !e.AI_MODEL || !(prices.inputUsdPerMTok >= 0) || !(prices.outputUsdPerMTok >= 0) || e.AI_INPUT_USD_PER_MTOK === '' || e.AI_OUTPUT_USD_PER_MTOK === '') {
      console.error('AI_ENABLED needs OPENAI_API_KEY, AI_MODEL, AI_INPUT_USD_PER_MTOK and AI_OUTPUT_USD_PER_MTOK.'); process.exit(1);
    }
    const budget = new AiBudget({ file: e.AI_LEDGER_FILE || path.join(__dirname, 'ai-ledger.jsonl'), capMicroUsd: Number(e.AI_CAP_MICRO_USD) || undefined });
    ai = { budget, advisor: new AiAdvisor({ budget, prices, enabled: true, provider: createOpenAiProvider({ apiKey: e.OPENAI_API_KEY, model: e.AI_MODEL }) }) };
  }
  const authority = new Authority({ file: e.AUTHORITY_FILE || path.join(__dirname, 'authority.jsonl') });
  const { server, poller } = create({ apiKey, passcodeHash: hash, ai, authority });
  setInterval(() => poller.tick(), 15_000); // tick() itself keeps to one request a minute
  poller.tick();
  server.listen(process.env.PORT || 8080, () => console.log('Solar Master server listening'));
}

module.exports = { create };
