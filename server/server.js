'use strict';
// Solar Master web server. No dependencies. Configuration only through environment variables:
//   SOLAR_API_KEY        the vendor key (never written to disk or to any log)
//   TUYA_DEVICE_ID / TUYA_LOCAL_KEY   optional; given only to the healthy master phone
//   PASSCODE_HASH        output of: node hash.js <passcode>
//   PORT                 default 8080
const http = require('http');
const https = require('https');
const fs = require('fs');
const path = require('path');
const { Sessions } = require('./auth');
const { Poller, summary } = require('./poller');
const { LivePage, liveOrigin, createRepairAi } = require('./live-page');
const { HostAi } = require('./host-ai');
const { LoadLog, usage: loadUsage, gridOutages, report: loadReport, series: loadSeries } = require('./load-events');
const { Pairing } = require('./pairing');
const { AiBudget, validCap } = require('./ai-budget');
const { Authority } = require('./authority');
const { SharedLog } = require('./shared');
const { MinuteHistory } = require('./minute-history');
const { SolarOutlook } = require('./solar-outlook');
const { IntelligenceProjection } = require('./intelligence');
const { BillingRegistry } = require('./billing-registry');
const { FinanceProjection } = require('./finance-projection');
const { AiAdvisor } = require('./ai-advisor');
const { createOpenAiProvider } = require('./ai-openai');

function create({ pollMs = 60_000, apiKey, liveOptions = null, passcodeHash, fetchImpl, now, ai, authority, shared, pairing, history, billing, publicUrl = null, tuya = null, tls = null, vault = null, intensive = null, configSync = null, backup = null, billReader = null, meter = null, playbook = null, loadLog = null , hostAiEnabled = false, hostRef = null, breaker = null, secretBox = null, idBox = null}) {
  loadLog = loadLog || new LoadLog({ now: now || Date.now });
  // Owner choice: the SERVER is the one collector (phones only read from it). Set HOST_COLLECTS=1 to keep polling after phones are linked.
  const hostCollects = process.env.HOST_COLLECTS === '1';
  const poller = new Poller({ apiKey, fetchImpl, now, intervalMs: pollMs, pauseFile: process.env.VENDOR_PAUSE_FILE || null, log: (m) => console.error(m), onSample: (t, l, pv, d) => loadLog.add(t, l, pv, d), cooldownMs: () => (shared ? shared.cooldownMs() : 0),
    onCooldown: (ms, reason) => { if (shared) shared.hostCooldown(ms, reason); } });
  const live = liveOptions ? new LivePage({ fetchImpl, now: now || Date.now, log: (m) => console.error(m), ...liveOptions, poller }) : null;
  const sessions = new Sessions();
  const page = fs.readFileSync(path.join(__dirname, 'public', 'index.html'));

  const send = (res, code, body, type = 'application/json') => {
    res.writeHead(code, { 'Content-Type': type, 'Cache-Control': 'no-store', 'X-Content-Type-Options': 'nosniff' });
    res.end(typeof body === 'string' || Buffer.isBuffer(body) ? body : JSON.stringify(body));
  };
  const solarOutlook=authority?new SolarOutlook({now:now||Date.now,
    isController:(id,gen)=>id===authority.controllerId&&gen===authority.generation&&
      authority.status().controllerHealthy&&authority.status().state==='active'}):null;
  const intelligence=authority?new IntelligenceProjection({now:now||Date.now,
    equipmentOf:()=>(shared&&shared.equipment&&shared.equipment.get('inverter')||{}).epochId||null,
    isController:(id,gen)=>id===authority.controllerId&&gen===authority.generation&&
      authority.status().controllerHealthy&&authority.status().state==='active'}):null;
  const financeProjection=authority&&shared&&billing&&history?new FinanceProjection({
    now:now||Date.now,
    authorityTag:(id,g)=>authority.advisoryAuthorityTag(id,g),
    registry:()=>history.reason()||billing.streamId!==history.streamId?null:billing.read(),
    ledger:()=>shared.financeLedgerStamp()
  }):null;
  const readBody=(req,limit=4096)=>new Promise((ok,fail)=>{
    let chunks=[],size=0,tooLarge=false;
    req.on('data',c=>{
      if(tooLarge)return;
      size+=c.length;
      if(size>limit){tooLarge=true;chunks=[];fail(new Error('Body too large'));return;}
      chunks.push(c);
    });
    req.on('end',()=>{if(!tooLarge)ok(Buffer.concat(chunks).toString('utf8'));});
    req.on('aborted',()=>fail(new Error('Request aborted')));
    req.on('error',fail);
  });
  // With a local TLS identity the link also carries the full pin and the installation id, and the owner sees the full fingerprint.
  const linkFor = (r) => (r.ok && publicUrl ? { ...r,
    link: `solarmaster://pair?s=${encodeURIComponent(publicUrl)}&c=${r.code}` + (tls ? `&p=${encodeURIComponent(tls.pin)}&i=${tls.installation}` : ''),
    ...(tls ? { fingerprint: tls.hello().fingerprint, installation: tls.installation } : {}) } : r);
  const tokenOf = (req) => (req.headers.authorization || '').replace(/^Bearer /, '');
  const normalAiAllowed = () => !!ai && (!intensive || (!!ai.advisor.enabled && intensive.normalAllowed()));
  const aiStatus = (context=null) => {
    const normal = { enabled: normalAiAllowed() && !!ai?.advisor.enabled, capMicroUsd: ai?.budget.cap ?? 0,
      spentMicroUsd: ai?.budget.spent() ?? 0, remainingMicroUsd: ai?.budget.remaining() ?? 0, suspended: ai?.budget.suspended ?? null };
    if (!intensive) return normal;
    const s=intensive.status();
    if(context&&s.state==='active')s.eventOpportunity=intensive.eventOpportunity(context,s);
    if (s.provider==='anthropic') return { enabled:true, capMicroUsd:s.allowanceMicroUsd-s.marginMicroUsd,
      spentMicroUsd:s.consumedMicroUsd+s.reservedMicroUsd, remainingMicroUsd:s.remainingMicroUsd, suspended:null, intensive:s };
    return {...normal,intensive:s};
  };
  const intensiveContext = (id,credential) => ({authority,shared,history,financeProjection,id,credential,generation:authority?.generation});
  // Server-driven learning campaign (HOST_AI=1 with HOST_COLLECTS=1): the server qualifies its own observations. Advice only.
  const hostAi = hostAiEnabled && intensive && authority && shared && history
    ? new HostAi({ authority, shared, history, intensive, poller, financeProjection, now: now || Date.now, log: (m) => console.error(m) }) : null;
  if (hostRef) hostRef.ai = hostAi;
  const observeIntensive = (id,credential) => {
    try { intensive?.observe(intensiveContext(id,credential)); } catch (_) { /* campaign fault must not interrupt monitoring */ }
  };

  const handle = async (req, res) => {
    // Lock out per network address, so a stranger's wrong guesses cannot lock the owner out (audit M-4). Behind a proxy that
    // hides addresses everyone shares one counter, as before. The owner can still revoke a phone from the local network.
    const ip = req.socket?.remoteAddress || 'unknown';
    if (req.method === 'GET' && req.url === '/') return send(res, 200, page, 'text/html; charset=utf-8');
    // Backup unlock: ONLY from this machine (loopback), so the owner types the vault key in the server terminal. The key is never stored.
    if (req.method === 'POST' && req.url === '/local/backup-unlock') {
      const { isLoopback } = require('./backup-wiring');
      if (!backup || !isLoopback(req.socket?.remoteAddress) || req.headers['x-forwarded-for']) return send(res, 404, { error: 'Not found' });
      let b; try { b = JSON.parse(await readBody(req)) || {}; } catch (e) { return send(res, 400, { error: 'Bad request' }); }
      return send(res, backup.unlock(String(b.recovery || '')) ? 200 : 403, { unlocked: backup.unlocked() });
    }
    if (req.method === 'POST' && req.url === '/api/login') {
      let pass = ''; try { pass = JSON.parse(await readBody(req)).passcode; } catch (e) { /* bad body */ }
      const r = sessions.login(ip, pass, passcodeHash);
      if (r.locked) return send(res, 429, { error: 'Too many wrong tries. Wait and try again.' });
      return r.ok ? send(res, 200, { token: r.token }) : send(res, 401, { error: 'Wrong passcode' });
    }
    if (req.method === 'POST' && req.url === '/api/pair/redeem') {
      // The only unauthenticated device route: a single-use, short-lived code in exchange for this phone's own credential.
      if (!pairing) return send(res, 404, { error: 'Pairing is not configured' });
      let b; try { b = JSON.parse(await readBody(req)) || {}; } catch (e) { return send(res, 400, { error: 'Bad request' }); }
      const r = pairing.redeem({ code: b.code, deviceId: b.deviceId, name: b.name });
      return send(res, r.ok ? 200 : r.reason === 'rate_limited' ? 429 : r.reason === 'invalid_code' ? 403 : 409, r.ok ? { ...r, server: publicUrl } : { ok: false, reason: r.reason });
    }
    if (req.method === 'GET' && req.url === '/api/hello') {
      // Unauthenticated and credential-free: over the pinned channel a phone checks that this is ITS installation before it sends
      // any credential (CP1 HTTPS amendment 3). Carries the signed rotation announcement, if one is pending.
      return tls ? send(res, 200, tls.hello()) : send(res, 404, { error: 'No local TLS identity' });
    }
    if (req.url.startsWith('/api/device/')) {
      // A phone proves who it is with the credential issued at enrollment. Any device id in the body is ignored.
      if (!authority) return send(res, 404, { error: 'Authority is not configured' });
      const credential = req.headers['x-device-token'];
      const me = authority.authenticate(credential);
      if (!me) return send(res, 401, { error: 'Unknown device' });
      if (req.method === 'POST' && req.url === '/api/device/web-session') {
        // The enrolled phone opens the live page without typing the passcode. The token is READ-ONLY: live data routes only.
        return send(res, 200, { ok: true, token: sessions.issueReadOnly() });
      }
      if (req.url.startsWith('/api/device/ai/')) {
        // Enrolled phones may read reports and ask read-only questions. They can never change the cap, resume spending or see the
        // API key. FINAL-07: only the controller submits report evidence (its own qualified evidence); another phone gets a cached
        // report or nothing. Questions are answered from the controller's shared snapshot held here, never from the asking phone,
        // once per question and evidence for every phone, inside the one central monthly budget.
        if (!ai && !intensive) return send(res, 404, { error: 'AI advisor is not configured' });
        if (req.method === 'GET' && req.url === '/api/device/ai/status') return send(res, 200, aiStatus(intensiveContext(me,credential)));
        if(req.method==='GET'&&req.url.startsWith('/api/device/ai/intensive/receipts')){
          const u=new URL(req.url,'http://localhost'),q=u.searchParams;
          if(u.pathname!=='/api/device/ai/intensive/receipts')return send(res,404,{status:'not_found'});
          if([...q.keys()].some(k=>!['campaignId','after','limit'].includes(k)||q.getAll(k).length!==1))
            return send(res,400,{status:'invalid_request'});
          const num=(k,d)=>q.has(k)?(/^\d+$/.test(q.get(k))?Number(q.get(k)):NaN):d;
          const r=intensive?.receiptPage({campaignId:q.get('campaignId'),after:num('after',0),limit:num('limit',4)});
          return send(res,r?.status==='ok'?200:r?.status==='invalid_request'?400:r?409:404,r??{status:'not_configured'});
        }
        if(req.method==='GET'&&req.url==='/api/device/ai/intensive/summary'){
          const r=intensive?.summary();return send(res,r?.status==='ok'?200:r?409:404,r??{status:'not_configured'});
        }
        if (req.method === 'GET' && req.url === '/api/device/ai/intensive/reviews') {
          const r=intensive?.reviews();return send(res,r?.status==='ok'?200:r?409:404,r??{status:'not_configured'});
        }
        if (req.method === 'GET' && req.url === '/api/device/ai/reports') return send(res, 200, { reports: ai?.budget.listReports() ?? [] });
        if (req.method === 'POST' && req.url === '/api/device/ai/consult') {
          // LAI-03: only the controller consults; another phone reads the shared result. One answer per evidence for all phones.
          let body; try { body = JSON.parse(await readBody(req, 16 * 1024)); } catch (e) { return send(res, 400, { error: 'Bad request' }); }
          if (authority.authenticate(credential) !== me) return send(res, 401, { error: 'Unknown device' });
          if (me !== authority.controllerId) return send(res, 403, { status: 'not_controller' });
          // Delayed campaign requests must not be interpreted as normal-provider spending permission.
          const normal=normalAiAllowed();
          if(body?.providerMode==='intensive' && (!intensive || normal))return send(res,409,{status:'campaign_changed'});
          if(body?.providerMode==='normal' && !normal)return send(res,409,{status:'campaign_changed'});
          const r = intensive && !normal ? await intensive.consult(body,intensiveContext(me,credential)) :
            ai ? await ai.advisor.consult(body) : {status:'disabled'};
          return send(res, r.status === 'ok' || r.status === 'cached' ? 200 : r.status === 'invalid_request' ? 400 : 409, r);
        }
        if (req.method === 'POST' && (req.url === '/api/device/ai/report' || req.url === '/api/device/ai/question')) {
          let body; try { body = JSON.parse(await readBody(req, 16 * 1024)); } catch (e) { return send(res, 400, { error: 'Bad request' }); }
          if (authority.authenticate(credential) !== me) return send(res, 401, { error: 'Unknown device' });
          if (!normalAiAllowed()) return send(res, 409, {status:'campaign_reports_not_yet_available'});
          let r;
          if (req.url === '/api/device/ai/report') {
            if (me !== authority.controllerId) {
              const cached = body && typeof body.kind === 'string' && typeof body.period === 'string' ? ai.budget.reports.get(`${body.kind}:${body.period}`) : null;
              return cached ? send(res, 200, { status: 'cached', report: cached }) : send(res, 403, { status: 'not_controller' });
            }
            r = await ai.advisor.report({ kind: body && body.kind, period: body && body.period, evidence: body && body.evidence });
          } else {
            const snap = intelligence && intelligence.read().snapshot;
            const evidence = snap ? require('./ai-advisor').evidenceFromIntelligence(snap.data) : null;
            if (!evidence) return send(res, 409, { status: 'no_evidence' });
            r = await ai.advisor.ask({ question: body && body.question, evidence });
          }
          return send(res, r.status === 'ok' || r.status === 'cached' ? 200 : ['invalid_request', 'no_evidence', 'period_incomplete', 'insufficient_coverage'].includes(r.status) ? 400 : 409, r);
        }
        return send(res, 404, { error: 'Not found' });
      }
      // Phones read the vendor status the host already collects, so a viewer needs no inverter key and adds no vendor traffic.
      if (req.method === 'GET' && req.url === '/api/device/vendor/status') {
        // While the master phone is collecting, its reading is the one source; the host does not also ask the vendor.
        // Once an installation has a master, the host never asks the vendor itself ("collector mode"): the reading is the master's, with
        // its age measured by this server's own clock, or nothing.
        if (!hostCollects && shared && authority && authority.generation > 0) {
          const t = shared.currentTelemetry(), fresh = shared.masterIsCollecting();
          return send(res, 200, { status: fresh ? (t.status || null) : null, source: 'master', atMs: fresh ? t.atMs : null, receivedAgeMs: t ? t.ageMs : null, generation: t ? t.generation : null, error: fresh ? null : 'No fresh reading from the master phone.', pausedUntil: null });
        }
        return send(res, 200, { status: poller.latest, source: 'host', error: poller.error, pausedUntil: poller.pausedUntil, live: poller.live, breaker: breaker ? breaker.status() : null });
      }
      // Credential provisioning: the host (which got its secrets from the owner's deployment secrets, never from the APK or repository) hands
      // the vendor credentials ONLY to the phone that is the healthy master right now, over this authenticated route, never logged.
      // A phone that is not the master, or whose heartbeat is stale, gets nothing. LAN access to the breaker cannot be provisioned: the master
      // phone must be on the same network as the breaker.
      if (req.method === 'GET' && req.url === '/api/device/vendor/credentials') {
        if (me !== authority.controllerId || !authority.status().controllerHealthy) return send(res, 403, { ok: false, reason: 'not_controller' });
        return send(res, 200, { ok: true, generation: authority.generation, you: me, inverterKey: apiKey || null, tuya: tuya ? { id: tuya.id, key: tuya.key } : null });
      }
      if(req.method==='GET'&&req.url.startsWith('/api/device/intensive-backup')){
        if(me!==authority.controllerId||!authority.status().controllerHealthy)return send(res,403,{status:'not_controller'});
        const u=new URL(req.url,'http://localhost'),q=u.searchParams;
        if(u.pathname!=='/api/device/intensive-backup'||[...q.keys()].some(k=>!['seq','offset'].includes(k)||q.getAll(k).length!==1))return send(res,400,{status:'invalid_request'});
        const num=(k,d)=>q.has(k)?(/^\d+$/.test(q.get(k))?Number(q.get(k)):NaN):d;
        const r=intensive?.backupPage({seq:num('seq',null),offset:num('offset',0)})??{status:'backup_not_configured'};
        return send(res,r.status==='ok'?200:r.status==='invalid_request'?400:r.status==='backup_not_configured'?404:409,r);
      }
      // Audit item 3: the sealed credential vault, for the healthy controller to store in the owner's Drive. Ciphertext only: no phone
      // holds the vault key, and the OpenAI key inside never reaches a phone in readable form.
      if (req.method === 'GET' && req.url === '/api/device/vault') {
        if (me !== authority.controllerId || !authority.status().controllerHealthy) return send(res, 403, { ok: false, reason: 'not_controller' });
        let v = null; try { v = vault ? vault.current() : null; } catch (e) { return send(res, 503, { ok: false, reason: 'vault_unavailable' }); }
        return v ? send(res, 200, { ok: true, installation: v.installation, seq: v.seq, vault: v.vault }) : send(res, 404, { ok: false, reason: 'vault_not_initialized' });
      }
      if (req.method === 'POST' && req.url === '/api/device/pair/create') {
        if (!pairing) return send(res, 404, { error: 'Pairing is not configured' });
        if (me !== authority.controllerId || !authority.status().controllerHealthy) return send(res, 409, { ok: false, reason: 'not_controller' });
        let b; try { b = JSON.parse(await readBody(req)) || {}; } catch (e) { return send(res, 400, { error: 'Bad request' }); }
        const r = pairing.create({ createdBy: me, name: b.name });
        return send(res, r.ok ? 200 : 409, linkFor(r));
      }
      if (req.method === 'GET' && req.url === '/api/device/phones') return send(res, 200, { devices: authority.listDevices(), you: me });
      if(req.url==='/api/device/finance/evidence'){
        if(!billing||!history||history.reason()||billing.streamId!==history.streamId)
          return send(res,409,{ok:false,reason:'billing_unavailable'});
        if(req.method==='GET'){
          const r=billing.read();return send(res,r.ok?200:409,r);
        }
        if(req.method==='POST'){
          let b;try{b=JSON.parse(await readBody(req,8192));}catch(_){return send(res,400,{ok:false,reason:'invalid'});}
          if(authority.authenticate(credential)!==me)return send(res,401,{ok:false,reason:'unknown_device'});
          const r=billing.write(me,b);
          return send(res,r.ok?200:r.reason==='invalid'?400:r.reason==='not_controller'?403:409,r);
        }
        return send(res,405,{ok:false,reason:'method'});
      }
      if(req.url==='/api/device/finance/projection/fence'){
        if(!financeProjection)return send(res,409,{ok:false,reason:'billing_unavailable'});
        if(req.method!=='GET')return send(res,405,{ok:false,reason:'method'});
        const r=financeProjection.fence(me,authority.generation);
        return send(res,r.ok?200:r.reason==='not_controller'?403:409,r);
      }
      if(req.url==='/api/device/finance/projection'){
        if(!financeProjection)return send(res,409,{ok:false,reason:'billing_unavailable'});
        if(req.method==='GET')return send(res,200,financeProjection.read());
        if(req.method==='POST'){
          let b;try{b=JSON.parse(await readBody(req,8192));}catch(_){return send(res,400,{ok:false,reason:'invalid'});}
          if(authority.authenticate(credential)!==me)return send(res,401,{ok:false,reason:'unknown_device'});
          const r=financeProjection.publish(me,b);
          return send(res,r.ok?200:r.reason==='invalid'?400:r.reason==='not_controller'?403:409,r);
        }
        return send(res,405,{ok:false,reason:'method'});
      }
      if(req.url==='/api/device/product/intelligence'){
        if(!intelligence)return send(res,404,{ok:false,reason:'unavailable'});
        if(req.method==='GET')return send(res,200,intelligence.read());
        if(req.method==='POST'){
          let b;try{b=JSON.parse(await readBody(req,40*1024));}catch(_){return send(res,400,{ok:false,reason:'invalid'});}
          if(authority.authenticate(credential)!==me)return send(res,401,{ok:false,reason:'unknown_device'});
          const r=intelligence.publish(me,b);
          return send(res,r.ok?200:r.reason==='invalid'?400:r.reason==='not_controller'?403:409,r);
        }
        return send(res,405,{ok:false,reason:'method'});
      }
      if(req.url==='/api/device/product/solar'){
        if(!solarOutlook)return send(res,404,{ok:false,reason:'unavailable'});
        if(req.method==='GET')return send(res,200,solarOutlook.read());
        if(req.method==='POST'){
          let b;try{b=JSON.parse(await readBody(req,8192));}catch(_){return send(res,400,{ok:false,reason:'invalid'});}
          if(authority.authenticate(credential)!==me)return send(res,401,{ok:false,reason:'unknown_device'});
          const r=solarOutlook.publish(me,b);
          return send(res,r.ok?200:r.reason==='invalid'?400:r.reason==='not_controller'?403:409,r);
        }
        return send(res,405,{ok:false,reason:'method'});
      }
      // Dedicated bounded history stream, with an installation identity separate
      // from device ids. All enrolled phones can read, only the current master
      // may append; reauthenticate after the body arrives.
      // Graph data for phones: the same averaged series the page draws, so a phone never asks the inverter service for a chart.
      if (req.method === 'GET' && req.url === '/api/device/usage') return send(res, 200, { now: (now || Date.now)(), ...loadUsage(loadLog.points, (now || Date.now)()) });
      if (req.method === 'GET' && req.url === '/api/device/events') return send(res, 200, { now: (now || Date.now)(), switches: breaker && breaker.events ? breaker.events(50) : [], outages: gridOutages(loadLog.points) });
      if (req.method === 'POST' && req.url === '/api/device/bill-read') {
        if (!billReader) return send(res, 404, { ok: false, reason: 'bill_reader_unavailable' });
        let b; try { b = JSON.parse(await readBody(req, 1_500_000)); } catch (_) { return send(res, 400, { ok: false, reason: 'invalid' }); }
        if (authority.authenticate(credential) !== me) return send(res, 401, { ok: false, reason: 'unknown_device' });
        const r = await billReader.read(b && b.jpegBase64);
        return send(res, r.ok ? 200 : (r.status || 409), r.ok ? r : { ok: false, reason: r.reason });
      }
      if (req.method === 'GET' && req.url.startsWith('/api/device/series')) {
        const q = new URL(req.url, 'http://x').searchParams, nowMs = (now || Date.now)();
        const mins = Math.min(1440, Math.max(5, Number(q.get('minutes')) || 60));
        const pts = loadLog.between(nowMs - mins * 60000, nowMs);
        return send(res, 200, { from: nowMs - mins * 60000, to: nowMs, samples: pts.length, series: loadSeries(pts, 200) });
      }
      if (req.url.startsWith('/api/device/history')) {
        if(!history)return send(res,404,{ok:false,reason:'history_unavailable'});
        const u=new URL(req.url,'http://localhost');
        if(req.method==='GET'&&u.pathname==='/api/device/history'){
          const q=u.searchParams;
          if([...q.keys()].some(k=>!['after','limit','streamId'].includes(k)||q.getAll(k).length!==1))
            return send(res,400,{ok:false,reason:'invalid'});
          const num=(k,fallback)=>q.has(k)?(/^\d+$/.test(q.get(k))?Number(q.get(k)):NaN):fallback;
          const r=history.read({after:num('after',0),limit:num('limit',120),streamId:q.get('streamId')});
          return send(res,r.ok?200:r.reason==='invalid'?400:409,r);
        }
        if(req.method==='POST'&&u.pathname==='/api/device/history/batch'&&!u.search){
          let b;try{b=JSON.parse(await readBody(req,64*1024));}catch(_){return send(res,400,{ok:false,reason:'invalid'});}
          if(authority.authenticate(credential)!==me)return send(res,401,{ok:false,reason:'unknown_device'});
          const r=history.append(me,b);
          if(r.ok && r.accepted>0)observeIntensive(me,credential);
          return send(res,r.ok?200:r.reason==='invalid'?400:r.reason==='not_controller'?403:409,r);
        }
        return send(res,404,{ok:false,reason:'not_found'});
      }
      if (req.url.startsWith('/api/device/shared/')) {
        if (!shared) return send(res, 404, { error: 'Shared state is not configured' });
        if (req.method === 'GET' && req.url.startsWith('/api/device/shared/state')) {
          const q = new URL(req.url, 'http://x').searchParams;
          const since = Number(q.get('since') || 0);
          const types = q.get('types') ? q.get('types').split(',').filter((t) => /^[a-z]+\.[a-z]+$/.test(t)).slice(0, 8) : null;
          const r = shared.read(since, types); return send(res, r.ok ? 200 : 409, r);
        }
        if (req.method === 'POST') {
          let b; try { b = JSON.parse(await readBody(req, 16384)) || {}; } catch (e) { return send(res, 400, { error: 'Bad request' }); }
          if (authority.authenticate(credential) !== me) return send(res, 401, { error: 'Unknown device' });
          if (req.url === '/api/device/shared/dispatch') {
            const r = shared.consumeDispatch(me, b);
            return send(res, r.allowed ? 200 : r.reason === 'invalid' ? 400 : 409, r);
          }
          const r = req.url === '/api/device/shared/event'
            ? shared.write({ deviceId: me, generation: b.generation, opId: b.opId, type: b.type, expectedRev: b.expectedRev === undefined ? null : b.expectedRev, payload: b.payload })
            : req.url === '/api/device/shared/telemetry' ? shared.putTelemetry(me, b.generation, b.snapshot) : null;
          if (r?.ok && req.url === '/api/device/shared/telemetry')observeIntensive(me,credential);
          if (r) return send(res, r.ok ? 200 : r.reason === 'invalid' ? 400 : 409, r);
        }
        return send(res, 404, { error: 'Not found' });
      }
      // Non-secret settings (versioned, journaled). The phone reads them and writes with the version it saw; a stale write gets 409.
      if (req.url === '/api/device/config') {
        if (!configSync) return send(res, 404, { error: 'Settings sync is not configured' });
        if (req.method === 'GET') return send(res, 200, configSync.get());
        if (req.method === 'POST') {
          let b; try { b = JSON.parse(await readBody(req)) || {}; } catch (e) { return send(res, 400, { error: 'Bad request' }); }
          if (authority.authenticate(credential) !== me) return send(res, 401, { error: 'Unknown device' });
          const r = configSync.propose(b.expectedVersion, b.patch || {}, me);
          if (r.status === 'ok') return send(res, 200, { version: r.version, values: r.values });
          if (r.status === 'conflict') return send(res, 409, { version: r.version, values: r.values, ownerMustSet: configSync.get().ownerMustSet });
          return send(res, r.status === 'invalid' ? 400 : 503, { reason: r.reason || r.status });
        }
      }
      if (req.method === 'GET' && req.url === '/api/device/meter') {
        if (!meter) return send(res, 404, { error: 'Meter tracking is not configured' });
        try { return send(res, 200, meter.status()); } catch (err) { return send(res, 503, { error: 'Meter data unavailable' }); }
      }
      if (req.method === 'GET' && req.url === '/api/device/playbook') {
        if (!playbook) return send(res, 404, { error: 'Playbook is not configured' });
        try { return send(res, 200, playbook.status()); } catch (err) { return send(res, 503, { error: 'Playbook unavailable' }); }
      }
      if (req.method === 'GET' && req.url === '/api/device/backup-status') return send(res, backup ? 200 : 404, backup ? backup.status() : { error: 'Backup is not enabled' });
      if (req.method === 'GET' && req.url === '/api/device/status') return send(res, 200, { ...authority.status(), you: me, youAreController: me === authority.controllerId, vendorWaitMs: shared ? shared.vendorWaitMs() : 0, ...(tls ? { installation: tls.installation } : {}) });
      if (req.method === 'POST') {
        let b; try { b = JSON.parse(await readBody(req)) || {}; } catch (e) { return send(res, 400, { error: 'Bad request' }); }
        // The credential is checked again after the body arrives: rotation or revocation while a request was in flight wins.
        if (authority.authenticate(credential) !== me) return send(res, 401, { error: 'Unknown device' });
        if (req.url === '/api/device/meter-reading') {
          if (!meter) return send(res, 404, { error: 'Meter tracking is not configured' });
          try { return send(res, 200, meter.addReading(String(b.date || ''), b.reading)); } catch (err) { return send(res, 400, { error: String(err.message).slice(0, 160) }); }
        }
        if (req.url === '/api/device/work-lease') {
          if (!Number.isSafeInteger(b.generation) || b.generation < 1 || Object.keys(b).some(k => k !== 'generation'))
            return send(res, 400, { ok: false, reason: 'invalid' });
          const r = authority.workLease(me, b.generation);
          // Existing installation cooldown remains additive. Missing shared state
          // cannot grant vendor collection permission in linked mode.
          if (r.ok) r.vendorWaitMs = Math.max(r.vendorWaitMs, shared ? shared.vendorWaitMs() : 3_900_000);
          return send(res, r.ok ? 200 : 409, r);
        }
        if (req.url === '/api/device/authorize') {
          const r = authority.authorizeAutomatic({ deviceId: me, controllerGeneration: b.controllerGeneration, intentGen: b.intentGen });
          return send(res, r.allowed ? 200 : 409, r);
        }
        const routes = {
          '/api/device/heartbeat': () => authority.heartbeat(me, b.generation),
          '/api/device/transfer/begin': () => authority.beginTransfer(me, b.to),
          '/api/device/transfer/accept': () => authority.acceptTransfer(me, b.nonce),
          '/api/device/transfer/cancel': () => authority.cancelTransfer(me),
          '/api/device/intent': () => authority.submitIntent({ deviceId: me, opId: b.opId, mode: b.mode, expectedGen: b.expectedGen }),
        };
        if (routes[req.url]) { const r = routes[req.url](); return send(res, r.ok ? 200 : 409, r); }
      }
      return send(res, 404, { error: 'Not found' });
    }
    const readOnlyOk = req.method === 'GET' && /^\/api\/(status|summary|history|series|loads|usage|events)(\?|$)/.test(req.url) && sessions.validReadOnly(tokenOf(req));
    if (req.url.startsWith('/api/') && !readOnlyOk && !sessions.valid(tokenOf(req))) return send(res, 401, { error: 'Sign in first' });
    if (req.method === 'GET' && req.url === '/api/status')
      return send(res, 200, { status: poller.latest, error: poller.error, pausedUntil: poller.pausedUntil, live: poller.live, breaker: breaker ? breaker.status() : null });
    if (req.method === 'GET' && req.url === '/api/summary') return send(res, 200, summary(poller.history, (now || Date.now)()));
    if (req.method === 'GET' && req.url === '/api/history') return send(res, 200, poller.history);
    if (req.method === 'GET' && req.url.startsWith('/api/series')) {
      const q = new URL(req.url, 'http://x').searchParams, nowMs = (now || Date.now)();
      const mins = Math.min(14 * 1440, Math.max(5, Number(q.get('minutes')) || 60));
      let to = Number(q.get('to')) || nowMs, from = Number(q.get('from')) || to - mins * 60000;
      if (!(from < to) || to - from > 14 * 86400000) { from = nowMs - mins * 60000; to = nowMs; }
      const pts = loadLog.between(from, to);
      return send(res, 200, { from, to, samples: pts.length, firstAt: loadLog.points.length ? loadLog.points[0].t : null, series: loadSeries(pts) });
    }
    if (req.method === 'GET' && req.url === '/api/usage') return send(res, 200, { now: (now || Date.now)(), ...loadUsage(loadLog.points, (now || Date.now)()) });
    if (req.method === 'GET' && req.url === '/api/events') return send(res, 200, { now: (now || Date.now)(), switches: breaker && breaker.events ? breaker.events(50) : [], outages: gridOutages(loadLog.points) });
    if (req.method === 'GET' && req.url.startsWith('/api/loads')) {
      const q = new URL(req.url, 'http://x').searchParams;
      return send(res, 200, loadReport(loadLog, { hours: q.get('hours'), thresholdW: q.get('threshold'), bucketMin: q.get('bucket') }));
    }
    if (req.url.startsWith('/api/authority/')) {
      // Owner-only (passcode session): enrollment, credential rotation, revocation and takeover. Never device-callable.
      if (!authority) return send(res, 404, { error: 'Authority is not configured' });
      if (req.method === 'GET' && req.url === '/api/authority/status') return send(res, 200, authority.status());
      if (req.method === 'GET' && req.url === '/api/authority/devices') return send(res, 200, { devices: authority.listDevices() });
      if (req.method === 'POST') {
        let b; try { b = JSON.parse(await readBody(req)) || {}; } catch (e) { return send(res, 400, { error: 'Bad request' }); }
        const routes = {
          '/api/authority/enroll': () => authority.enroll(b.deviceId, b.name),
          '/api/authority/rotate': () => authority.rotate(b.deviceId),
          '/api/authority/revoke': () => authority.revoke(b.deviceId),
          '/api/authority/pair': () => (pairing ? linkFor(pairing.create({ createdBy: 'owner', replace: b.replace === undefined ? null : b.replace, name: b.name })) : { ok: false, reason: 'pairing_unconfigured' }),
          '/api/authority/pair/cancel': () => (pairing ? pairing.cancelAll() : { ok: true }),
          '/api/authority/takeover': () => authority.takeover(b.to, { acknowledged: b.acknowledged }),
        };
        if (routes[req.url]) { const r = routes[req.url](); return send(res, r.ok ? 200 : 409, r); }
      }
      return send(res, 404, { error: 'Not found' });
    }
    if (req.url === '/api/owner/isetting-password' || req.url === '/api/owner/isetting-id') {
      // Owner passcode session only (read-only tokens never reach here). Write-only: the value is never returned or logged.
      const box = req.url.endsWith('-id') ? idBox : secretBox;
      const field = req.url.endsWith('-id') ? 'deviceId' : 'password';
      if (!box) return send(res, 404, { error: 'Not configured' });
      if (req.method === 'GET') return send(res, 200, box.status());
      if (req.method === 'POST') {
        let b; try { b = JSON.parse(await readBody(req)) || {}; } catch (_) { return send(res, 400, { error: 'Bad request' }); }
        if (b.clear === true) return send(res, 200, box.clear());
        const r = box.save(typeof b[field] === 'string' ? b[field].trim() : b[field]);
        return send(res, r.ok ? 200 : 400, r.ok ? { saved: true } : { error: 'That cannot be saved (1 to 64 characters, one line).' });
      }
      return send(res, 405, { error: 'Not allowed' });
    }
    if (req.url.startsWith('/api/ai/intensive/')) {
      // Owner session already authenticated above. Devices have no route to authorize or stop spending.
      if (!intensive) return send(res,404,{status:'not_configured'});
      if (req.method==='GET' && req.url==='/api/ai/intensive/status')return send(res,200,intensive.ownerStatus());
      if (req.method==='POST' && req.url==='/api/ai/intensive/authorize') {
        try {const b=JSON.parse(await readBody(req));return send(res,200,intensive.authorize(b));}
        catch (_) {return send(res,409,{status:'authorization_refused'});}
      }
      if (req.method==='POST' && req.url==='/api/ai/intensive/stop') {
        try {return send(res,200,intensive.stop());}catch(_){return send(res,409,{status:'campaign_unavailable'});}
      }
      return send(res,404,{status:'not_found'});
    }
    if (req.url.startsWith('/api/ai/')) {
      // Optional, read-only advisor. It never receives or returns anything that can drive equipment.
      if (!ai && !intensive) return send(res, 404, { error: 'AI advisor is not configured' });
      if (req.method === 'GET' && req.url === '/api/ai/status')return send(res,200,{...aiStatus(),note:'Application ledger, not the provider balance.'});
      if (!ai) return send(res,409,{status:'disabled'});
      if (req.method === 'POST' && req.url === '/api/ai/report') {
        if (!normalAiAllowed())return send(res,409,{status:'campaign_reports_not_yet_available'});
        let body; try { body = JSON.parse(await readBody(req)); } catch (e) { return send(res, 400, { error: 'Bad request' }); }
        const r = await ai.advisor.report({ kind: body && body.kind, period: body && body.period, evidence: body && body.evidence });
        return send(res, r.status === 'ok' || r.status === 'cached' ? 200 : r.status === 'invalid_request' || r.status === 'no_evidence' || r.status === 'period_incomplete' || r.status === 'insufficient_coverage' ? 400 : 409, r);
      }
      if (req.method === 'POST' && req.url === '/api/ai/resume') {
        // Owner-only (passcode session, like the cap): lifts a spending suspension.
        try { ai.budget.resume(); return send(res, 200, { suspended: ai.budget.suspended }); } catch (e) { return send(res, 503, { error: 'Ledger unavailable' }); }
      }
      if (req.method === 'POST' && req.url === '/api/ai/cap') {
        try { ai.budget.setCap(JSON.parse(await readBody(req)).capMicroUsd); return send(res, 200, { capMicroUsd: ai.budget.cap }); }
        catch (e) { return send(res, 400, { error: 'Invalid cap' }); }
      }
    }
    return send(res, 404, { error: 'Not found' });
  };
  // Any unexpected failure (for example an unwritable journal) refuses the request instead of acting on it or crashing.
  const listener = (req, res) => {
    handle(req, res).catch(() => { if (!res.headersSent) send(res, 503, { error: 'Temporarily unavailable' }); else res.end(); });
  };
  const server = tls ? https.createServer(tls.serverOptions(), listener) : http.createServer(listener);
  /** One collector at a time: the host asks the vendor only while no master phone has reported recently. */
  const tickVendor = () => (!apiKey || (!hostCollects && authority && authority.generation > 0) ? undefined : poller.tick());   // collector mode: no host polling once a master exists
  const tickLive = () => { if (!live) return undefined; if (!hostCollects && authority && authority.generation > 0) return undefined; return live.tick(); };   // same rule as the key poller: the host collects, or nobody else does
  return { server, poller, sessions, breaker, tickVendor, tickLive, tickHostAi: () => (hostAi ? hostAi.tick() : undefined), hostAi };
}

if (require.main === module) {
  // M05: one private configuration file (chmod 600) holds every server credential; see docs/MAINTENANCE_SETUP.md.
  const envFile = process.env.SOLAR_ENV_FILE || (fs.existsSync('/etc/solar-master/server.env') ? '/etc/solar-master/server.env' : null);
  if (envFile) { try { require('./env-file').load(envFile); } catch (err) { console.error('Configuration file refused: ' + err.message); process.exit(1); } }
  const apiKey = process.env.SOLAR_API_KEY, hash = process.env.PASSCODE_HASH;
  // How often the host asks the vendor. Default one a minute; the owner may lower it (never below 5 seconds). Saved history stays one point a minute.
  const pollMs = Math.max(5_000, Math.min(60_000, Number(process.env.POLL_INTERVAL_MS) || 60_000));
  // SOLAR_API_KEY is optional: without it the host never contacts the vendor and phones rely on the master phone's telemetry.
  if (!hash) { console.error('Set PASSCODE_HASH.'); process.exit(1); }
  const e = process.env;
  let ai;
  if (e.AI_ENABLED === '1') {
    // Fail closed: every value is required and nothing has a default price or model.
    const prices = { inputUsdPerMTok: Number(e.AI_INPUT_USD_PER_MTOK), outputUsdPerMTok: Number(e.AI_OUTPUT_USD_PER_MTOK) };
    if (!e.OPENAI_API_KEY || !e.AI_MODEL || !(prices.inputUsdPerMTok >= 0) || !(prices.outputUsdPerMTok >= 0) || e.AI_INPUT_USD_PER_MTOK === '' || e.AI_OUTPUT_USD_PER_MTOK === '') {
      console.error('AI_ENABLED needs OPENAI_API_KEY, AI_MODEL, AI_INPUT_USD_PER_MTOK and AI_OUTPUT_USD_PER_MTOK.'); process.exit(1);
    }
    // An explicit 0 disables spending; anything that is not a whole number in range stops startup instead of being ignored.
    let cap;
    if (e.AI_CAP_MICRO_USD !== undefined && e.AI_CAP_MICRO_USD !== '') {
      cap = /^\d+$/.test(e.AI_CAP_MICRO_USD) ? Number(e.AI_CAP_MICRO_USD) : NaN;
      if (!validCap(cap)) { console.error('AI_CAP_MICRO_USD must be a whole number from 0 to 100000000.'); process.exit(1); }
    }
    const budget = new AiBudget({ file: e.AI_LEDGER_FILE || path.join(__dirname, 'ai-ledger.jsonl'), capMicroUsd: cap });
    ai = { budget, advisor: Object.assign(new AiAdvisor({ budget, prices, enabled: true, provider: createOpenAiProvider({ apiKey: e.OPENAI_API_KEY, model: e.AI_MODEL }) }), { providerName: 'openai', modelName: e.AI_MODEL }) };
  }
  // Optional controller lease: off unless AUTHORITY_LEASE_MS is a positive whole number of milliseconds.
  const leaseMs = /^[1-9]\d*$/.test(e.AUTHORITY_LEASE_MS || '') ? Number(e.AUTHORITY_LEASE_MS) : null;
  const authority = new Authority({ file: e.AUTHORITY_FILE || path.join(__dirname, 'authority.jsonl'), leaseMs });
  const { ConfigSync } = require('./config-sync');
  const configSync = new ConfigSync({ file: e.CONFIG_FILE || path.join(__dirname, 'config.jsonl') });
  const shared = new SharedLog({ file: e.SHARED_FILE || path.join(__dirname, 'shared.jsonl'), generation: () => authority.generation, intentGen: () => authority.intent.gen, isController: (id, gen) => id === authority.controllerId && gen === authority.generation && authority.status().controllerHealthy , accountOf: (m) => (typeof billing !== 'undefined' && billing ? billing.accountOf(m) : null) });
  const pairing = new Pairing({ authority });
  const hostRef = {};   // filled by create() when HOST_AI=1, so the history can accept the server's own rows
  const history = new MinuteHistory({file:e.MINUTE_HISTORY_FILE || path.join(__dirname,'minute-history.jsonl'),
    isController:(id,gen)=>(id===authority.controllerId&&gen===authority.generation&&authority.status().controllerHealthy)||!!hostRef.ai?.isHost(id,gen)});
  const billing=history.reason()?null:new BillingRegistry({
    file:e.BILLING_EVIDENCE_FILE||path.join(__dirname,'billing-evidence.jsonl'),streamId:history.streamId,
    isController:(id,gen)=>id===authority.controllerId&&gen===authority.generation&&authority.status().controllerHealthy&&authority.status().state==='active',
    lookupBill:(meter,date,account)=>shared.latestBillEvidence(meter,date,account)});
  const tuya = e.TUYA_DEVICE_ID && /^[\x21-\x7e]{16}$/.test(e.TUYA_LOCAL_KEY || '') ? { id: e.TUYA_DEVICE_ID, key: e.TUYA_LOCAL_KEY } : null;
  // Transport (CP1 HTTPS amendments): exactly one explicit mode, never a silent plain-HTTP default.
  //  local: HTTPS with this host's own pinned certificate for HOST_NAMES (LAN), the default for a private installation.
  //  proxy: an existing public HTTPS installation behind a reverse proxy; plain HTTP is bound to 127.0.0.1 only.
  let tls = null, bind = undefined, publicUrl = e.PUBLIC_URL || null;
  if (e.TLS_MODE === 'local') {
    const { TlsIdentity } = require('./tls');
    const names = (e.HOST_NAMES || '').split(',').map((x) => x.trim()).filter(Boolean);
    try { tls = new TlsIdentity({ dir: e.TLS_DIR || path.join(__dirname, 'tls'), names, openssl: e.OPENSSL || 'openssl' }); }
    catch (err) { console.error('Local HTTPS could not start: ' + err.message + '. OpenSSL must be installed on the host.'); process.exit(1); }
    publicUrl = `https://${names[0]}:${process.env.PORT || 8443}`;
    console.log('Host fingerprint (compare on the phone): ' + tls.hello().fingerprint);
  } else if (e.TLS_MODE === 'proxy') {
    if (!/^https:\/\//.test(publicUrl || '')) { console.error('TLS_MODE=proxy needs PUBLIC_URL=https://...'); process.exit(1); }
    bind = '127.0.0.1';
  } else { console.error('Set TLS_MODE=local (with HOST_NAMES) or TLS_MODE=proxy (with an https PUBLIC_URL).'); process.exit(1); }
  // Audit item 3: the server seals its own configuration into the vault (after `node vault.js init`), now and once a day.
  const { VaultState, installationOf, stateFile: vaultStateFile } = require('./vault');
  const vaultState = new VaultState(vaultStateFile(e));
  let vaultCurrent = null;
  const resealVault = () => { try { vaultCurrent = vaultState.refresh(process.env, installationOf({ tlsInstallation: tls && tls.installation, publicUrl })); }
    catch (err) { console.error('Vault: ' + err.message); vaultCurrent = null; } };
  // Hourly: a vault initialised after start-up, or a changed configuration, is sealed within the hour (unchanged = no new copy).
  resealVault(); setInterval(resealVault, 3_600_000);
  const vault = { current: () => vaultCurrent };
  const { createIntensiveRuntime } = require('./intensive-runtime');
  const intensive = createIntensiveRuntime({env:e,installation:installationOf({tlsInstallation:tls && tls.installation,publicUrl}),history,shared,vaultState,openAiConfigured:!!ai?.advisor.enabled,
    defaultFile:path.join(path.dirname(e.AUTHORITY_FILE || path.join(__dirname,'authority.jsonl')),'intensive-campaign.jsonl'),
    markerFile:vaultStateFile(e)+'.intensive-authorized'});
  const { buildBackup } = require('./backup-wiring');
  const backup = buildBackup(e, { installation: installationOf({ tlsInstallation: tls && tls.installation, publicUrl }), vaultStateFile: vaultStateFile(e), createUploader: require('./drive-uploader').createUploader });
  if (backup) setInterval(() => { backup.runner.tick().catch(() => {}); }, 10 * 60_000);
  const { buildMeter, buildPlaybook } = require('./insights-wiring');
  let meter = null, playbook = null;
  try { meter = buildMeter(e); } catch (err) { console.error('Meter tracker not started: ' + String(err.message).slice(0, 120)); }
  try { playbook = buildPlaybook(e); } catch (err) { console.error('Playbook not started: ' + String(err.message).slice(0, 120)); }
  // Live page (read only): the page id is private and lives in a file next to the other state, never in the repository.
  let liveOptions = null;
  try {
    const stateDir = path.dirname(e.AUTHORITY_FILE || path.join(__dirname, 'authority.jsonl'));
    const idFile = e.LIVE_PAGE_ID_FILE || path.join(stateDir, 'live-page-id');
    const deviceId = e.LIVE_PAGE_ID || (fs.existsSync(idFile) ? fs.readFileSync(idFile, 'utf8').trim() : '');
    if (deviceId && e.LIVE_PAGE !== '0') {
      let ai = null;
      if (e.ANTHROPIC_API_KEY && e.CLAUDE_MODEL) { try { ai = createRepairAi(require('./ai-claude').createClaudeProvider({ apiKey: e.ANTHROPIC_API_KEY, model: e.CLAUDE_MODEL })); } catch (_) { ai = null; } }
      liveOptions = { deviceId, origin: liveOrigin(e), msp: Number(e.LIVE_PAGE_MSP) || 3200, intervalMs: Math.max(5_000, Math.min(60_000, Number(e.LIVE_PAGE_INTERVAL_MS) || 10_000)),
        mapFile: path.join(stateDir, 'live-page-map.json'), repairLog: path.join(stateDir, 'live-page-repairs.jsonl'), ai };
    }
  } catch (err) { console.error('Live page not started: ' + String(err.message).slice(0, 100)); }
  // Read-only look at the inverter iSetting page, on demand only: creating <state>/isetting-read-now makes the server read the page
  // once with the owner-saved device ID (no password, nothing changed) and write <state>/isetting-snapshot.json (secrets hidden).
  try {
    const stateDirIs = path.dirname(e.AUTHORITY_FILE || path.join(__dirname, 'authority.jsonl'));
    const idBoxIs = require('./secret-box').createSecretBox({ file: e.ISETTING_ID_FILE || path.join(stateDirIs, 'isetting-id') });
    const trigger = path.join(stateDirIs, 'isetting-read-now'), outFile = path.join(stateDirIs, 'isetting-snapshot.json');
    let busy = false;
    setInterval(async () => {
      if (busy || !fs.existsSync(trigger)) return;
      busy = true;
      try {
        try { fs.unlinkSync(trigger); } catch (_) { /* gone */ }
        const snap = await require('./isetting-reader').readSettings({ deviceId: idBoxIs.read() });
        fs.writeFileSync(outFile, JSON.stringify(snap, null, 1), { mode: 0o600 });
        console.log('isetting read: ' + (snap.ok ? 'ok' : 'not ok (' + (snap.reason || snap.status) + ')'));
      } catch (err) { console.error('isetting read failed: ' + String(err.message).slice(0, 80)); } finally { busy = false; }
    }, 10_000);
  } catch (err) { console.error('isetting reader not started: ' + String(err.message).slice(0, 80)); }
  const breakerHolder = { status: () => null };
  const billReader = (() => { try { return require('./bill-reader').createBillReader({ apiKey: e.ANTHROPIC_API_KEY, model: e.CLAUDE_MODEL, inUsdPerMTok: Number(e.CLAUDE_INPUT_USD_PER_MTOK), outUsdPerMTok: Number(e.CLAUDE_OUTPUT_USD_PER_MTOK), capUsd: Number(e.BILL_READER_CAP_USD) > 0 ? Number(e.BILL_READER_CAP_USD) : 3, file: path.join(path.dirname(e.AUTHORITY_FILE || path.join(__dirname, 'authority.jsonl')), 'bill-reader.jsonl') }); } catch (_) { return null; } })();
  const { server, poller, tickVendor, tickLive, tickHostAi } = create({ billReader, pollMs, apiKey, liveOptions, passcodeHash: hash, ai, authority, shared, pairing, history, billing, publicUrl, tuya, tls, vault, intensive, configSync, backup, meter, playbook, loadLog: new LoadLog({ file: e.LOAD_LOG_FILE || null }) , hostAiEnabled: e.HOST_AI === '1' && e.HOST_COLLECTS === '1', hostRef, breaker: breakerHolder, secretBox: require('./secret-box').createSecretBox({ file: e.ISETTING_PASS_FILE || path.join(path.dirname(e.AUTHORITY_FILE || path.join(__dirname, 'authority.jsonl')), 'isetting-pass') }) , idBox: require('./secret-box').createSecretBox({ file: e.ISETTING_ID_FILE || path.join(path.dirname(e.AUTHORITY_FILE || path.join(__dirname, 'authority.jsonl')), 'isetting-id') }) });
  // Grid breaker decision loop. It always runs as a dry run (records what it WOULD do). It can switch only when BREAKER_SENDER=1, a Tuya
  // cloud login file exists, and all of BREAKER_ENABLED, BREAKER_APPROVED, BREAKER_COMMANDS are "1" and BREAKER_DRYRUN is "0".
  if (e.BREAKER_RUNTIME !== '0') {
    try {
      const stateDir = path.dirname(e.AUTHORITY_FILE || path.join(__dirname, 'authority.jsonl'));
      const flags = { enabled: e.BREAKER_ENABLED === '1', breakerSwitchingApproved: e.BREAKER_APPROVED === '1' };
      let sender = null, tuyaConnector = null;
      const alertSink = { fn: (a) => console.error('breaker ' + a.level + ' ' + a.code + ': ' + a.message) };
      if (e.BREAKER_SENDER === '1') {
        try {
          const { loadTuyaConfig, createTuyaTransport } = require('./tuya-transport');
          const { createConnector } = require('./tuya-connector');
          const { createCommandSender } = require('./command-sender');
          const { createVendorReadBreaker } = require('./breaker-readback');
          const cfg = loadTuyaConfig(path.join(stateDir, 'tuya-login.json'), { ...e, TUYA_CLIENT_ID: e.TUYA_CLIENT_ID || 'HA_3y9q4ak7g4ephrvke' });   // a COPY of the monitor's login; tuya-state.json is the connector's own
          const transportForPush = createTuyaTransport({ endpoint: cfg.endpoint, clientId: cfg.clientId, deviceId: cfg.deviceId,
            // The transport's own safety lock: it throws unless these are set. Both follow the owner's flags (BREAKER_COMMANDS and BREAKER_APPROVED), so closed gates stay closed.
            allowCommands: e.BREAKER_COMMANDS === '1', allowBreakerSwitch: e.BREAKER_COMMANDS === '1' && e.BREAKER_APPROVED === '1' });
          const connector = createConnector({ transport: transportForPush, stateDir,
            commandsEnabled: e.BREAKER_COMMANDS === '1', breakerSwitchingApproved: flags.breakerSwitchingApproved, initialTokenInfo: cfg.tokenInfo, maxAgeMs: 45_000 });
          tuyaConnector = connector;
          try { require('./tuya-connector').attachPush(transportForPush, connector, (m) => console.log(m)); } catch (_) { /* push is optional; REST polling continues */ }
          setInterval(() => { Promise.resolve(connector.poll()).catch(() => {}); }, 20_000);   // read only: keeps the token fresh and shows Tuya health
          sender = createCommandSender({ connector, fence: connector.acquireFence(), readBreaker: createVendorReadBreaker({ getLatest: () => poller.latest }),
            alert: (a) => alertSink.fn(a), enabled: flags.enabled, breakerSwitchingApproved: flags.breakerSwitchingApproved,
            commandsEnabled: e.BREAKER_COMMANDS === '1', dryRun: e.BREAKER_DRYRUN !== '0', readbackTimeoutMs: 180_000, readbackPollMs: 5_000, maxAgeMs: 30_000,
            armTestMaxLoadW: Number(e.BREAKER_ARMTEST_MAX_LOAD_W) || 500 });
        } catch (err) { console.error('Breaker sender not started: ' + String(err.message).slice(0, 100)); }
      }
      const createVendorReadBreakerLazy = () => require('./breaker-readback').createVendorReadBreaker({ getLatest: () => poller.latest });
      const { createBreakerRuntime } = require('./breaker-runtime');
      const rt = createBreakerRuntime({ getLatest: () => poller.latest, getSettings: () => configSync.get().values, stateFile: path.join(stateDir, 'breaker-runtime.json'),
        logFile: path.join(stateDir, 'breaker-decisions.jsonl'), armTestFile: path.join(stateDir, 'breaker-armtest-now'), clearFaultFile: path.join(stateDir, 'breaker-clear-fault'), sender, flags,
        // Owner facts: 2 x 12 V Phoenix TX-2500, 230 Ah each, in series = 24 V 230 Ah = 5520 Wh (nominal). The rules apply their own floor to it.
        bankWh: Number(e.BANK_WH) || 5520,
        extra: () => {
          const out = {};
          // Keep ON / Keep OFF chosen by the owner: the automatic loop stands aside until he picks Auto again.
          try { if (authority.intent && authority.intent.mode !== 'AUTO') out.manualOverride = true; } catch (_) { /* unknown stays automatic */ }
          // Grid-only load (the ~2500 W pump): what passes the breaker minus what the inverter takes from the grid. A fresh Tuya power reading is needed
          // to call the pump CLEAR; if it is old or missing, the pump state is unknown and the rules hold.
          try {
            const lt = tuyaConnector ? tuyaConnector.getLatest() : null, pa = lt && lt.values && lt.values.phase_a;
            const inv = poller.latest && poller.latest.data, gridW = inv ? Number(inv.AC_Watt) : NaN;
            if (pa && pa.fresh && pa.decoded && Number.isFinite(pa.decoded.powerW) && Number.isFinite(gridW)) {
              out.externalLoadW = Math.max(0, pa.decoded.powerW - gridW);
              out.pumpEvidence = out.externalLoadW < 300 ? 'CLEAR' : 'RUNNING';
            }
          } catch (_) { /* unknown stays unknown */ }
          // Billing is the lowest priority: reconnecting is blocked only when the meter is over its limit AND the battery is not near its floor.
          try {
            const m = meter ? meter.status() : null, bat = poller.latest && poller.latest.data ? Number(poller.latest.data.Batt_Status) : NaN;
            const overLimit = m && typeof m.remaining === 'number' && m.remaining <= 0;
            out.meterReconnectAllowed = !overLimit || (Number.isFinite(bat) && bat <= configSync.get().values.reservePct);   // reserve first, billing last
          } catch (_) { out.meterReconnectAllowed = true; }
          return out;
        } });
      // The owner's "Request grid ON/OFF" from the phone is answered here, by the one controller, with the same gates as the loop.
      if (hostRef.ai && shared) {
        const { createGridRequestHandler } = require('./grid-requests');
        const { HOST_ID } = require('./host-ai');
        const gh = createGridRequestHandler({ shared, authority, hostId: HOST_ID, sender, snapshot: () => rt.snapshot(), extra: () => (rt.snapshot().state ? { pumpEvidence: rt.snapshot().state.pumpEvidence } : {}),
          readBreaker: createVendorReadBreakerLazy(), onSwitched: (on) => rt.noteManual(on), faulted: () => rt.faulted(), markCut: (v) => rt.markCut(v), afterManual: () => rt.afterManual(), log: (m) => console.log(m) });
        setInterval(() => { gh.tick().catch(() => {}); }, 3_000);
        // A failed restore or a latched fault reaches every phone as an alert (not only a log line).
        const { createBreakerAlerter } = require('./breaker-alerts');
        const alerter = createBreakerAlerter({ shared, authority, hostId: HOST_ID, log: (m) => console.error(m) });
        alertSink.fn = alerter.fromSender;
        setInterval(() => { try { alerter.watch(rt.status()); } catch (_) { /* alerts must never stop the loop */ } }, 10_000);
      }
      breakerHolder.status = () => ({ ...rt.status(), tuya: tuyaConnector ? tuyaConnector.health() : null });
      breakerHolder.events = (n) => rt.events(n);
      setInterval(() => { rt.tick().catch(() => {}); }, 10_000);
      // One short line every 5 minutes so the engineer can see the loop and Tuya without a passcode (no secrets in it).
      const brief = () => { try { const st = breakerHolder.status(); const t = st.tuya;
        console.log('breaker: ' + st.mode + ' | ' + st.last.action + ' (' + String(st.last.reason).slice(0, 60) + ')' + (t ? ' | tuya ' + t.state + ' fails=' + t.consecutiveFailures + (t.lastError ? ' err=' + String(t.lastError).slice(0, 60) : '') + ' lastOk=' + (t.lastOkAt ? new Date(t.lastOkAt).toISOString() : 'never') + ' pwrAgeS=' + (() => { try { const p = tuyaConnector.getLatest().values.phase_a; return p ? Math.round(p.ageMs / 1000) + '/' + p.source : 'none'; } catch (_) { return '?'; } })() : '')); } catch (_) { /* logging only */ } };
      setTimeout(brief, 30_000); setInterval(brief, 300_000);
    } catch (err) { console.error('Breaker loop not started: ' + String(err.message).slice(0, 100)); }
  }
  if(intensive) setInterval(()=>{try{intensive.status();}catch(_){/* paid requests fail closed; monitoring continues */}},15_000);
  if (tls) setInterval(() => {
    // Daily: renew before expiry (same key, same pin) and complete a due rotation; new connections get the new context.
    try { tls.completeRotationIfDue(); tls.ensureCertificate(); server.setSecureContext(tls.serverOptions()); }
    catch (err) { console.error('TLS maintenance failed: ' + err.message); }
  }, 86_400_000);
  setInterval(tickVendor, Math.min(15_000, pollMs)); // the poller itself keeps to one request a minute, and stands aside while the master phone collects
  tickVendor();
  if (liveOptions) { setInterval(() => { Promise.resolve(tickLive()).catch(() => {}); }, 2_000); }   // the reader keeps its own pace (about 10 s) and backs off on trouble
  if (e.HOST_AI === '1') setInterval(() => { tickHostAi(); }, 60_000);   // never throws; one step a minute
  server.listen(process.env.PORT || (tls ? 8443 : 8080), bind, () => console.log('Solar Master server listening'));
}

module.exports = { create };
