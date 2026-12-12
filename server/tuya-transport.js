'use strict';
// Tuya Device Sharing transport for server/tuya-connector.js. Plain Node, no npm packages.
// Port of the Python "tuya-device-sharing-sdk" (customerapi.py, mq.py): same request signing, same token refresh
// call, same MQTT handshake. UNVERIFIED against the real Tuya service until a monitored live test on the server.
//
// Credentials are never stored here. The caller passes the token info on every call (the connector owns and saves it),
// and the app key / endpoint / device id come from the caller's options, a JSON file or environment variables.
// Nothing secret is logged: this file has no logging, and errors carry only short codes.
//
//   const t = createTuyaTransport({ endpoint, clientId, deviceId });   // -> { refreshToken, fetchStatus, sendCommand, startPush }
//   const c = createConnector({ transport: t, ... });
//   const push = t.startPush({ getTokenInfo: () => c.ensureToken(false), onPush: (m) => c.handlePush(m) });
const https = require('node:https');
const tls = require('node:tls');
const crypto = require('node:crypto');
const fs = require('node:fs');

// =====================================================================================================================
// 1. Request signing and encryption (matches tuya_sharing/customerapi.py)
// =====================================================================================================================
const NONCE_CHARS = 'ABCDEFGHJKMNPQRSTWXYZabcdefhijkmnprstwxyz2345678';

function randomNonce(n) {
  let s = '';
  for (let i = 0; i < n; i++) s += NONCE_CHARS[crypto.randomInt(NONCE_CHARS.length)];
  return s;
}

const md5Hex = (text) => crypto.createHash('md5').update(text, 'utf8').digest('hex');

// secret = first 16 hex chars of HMAC-SHA256(key = requestId, message = hashKey). (The SDK always uses an empty sid.)
function makeSecret(rid, hashKey) {
  return crypto.createHmac('sha256', rid).update(hashKey, 'utf8').digest('hex').slice(0, 16);
}

// AES-128-GCM, key = the 16 secret characters, nonce = 12 random characters.
// Output text = base64(nonce) + base64(ciphertext + 16 byte tag).
function aesGcmEncrypt(plainText, secret, nonce) {
  const n = nonce || randomNonce(12);
  const cipher = crypto.createCipheriv('aes-128-gcm', Buffer.from(secret, 'utf8'), Buffer.from(n, 'utf8'));
  const body = Buffer.concat([cipher.update(plainText, 'utf8'), cipher.final(), cipher.getAuthTag()]);
  return Buffer.from(n, 'utf8').toString('base64') + body.toString('base64');
}

function aesGcmDecrypt(cipherText, secret) {
  const raw = Buffer.from(cipherText, 'base64');
  const nonce = raw.subarray(0, 12);
  const rest = raw.subarray(12);
  const decipher = crypto.createDecipheriv('aes-128-gcm', Buffer.from(secret, 'utf8'), nonce);
  decipher.setAuthTag(rest.subarray(rest.length - 16));
  return Buffer.concat([decipher.update(rest.subarray(0, rest.length - 16)), decipher.final()]).toString('utf8');
}

// Header part: "X-appKey=..||X-requestId=..||X-sid=..||X-time=..||X-token=.." (empty values are left out),
// then the encrypted query text, then the encrypted body text. Signed with HMAC-SHA256 using hashKey.
function restfulSign(hashKey, queryEnc, bodyEnc, headers) {
  let head = '';
  for (const name of ['X-appKey', 'X-requestId', 'X-sid', 'X-time', 'X-token']) {
    const v = headers[name] || '';
    if (v !== '') head += name + '=' + v + '||';
  }
  const text = head.slice(0, -2) + (queryEnc || '') + (bodyEnc || '');
  return crypto.createHmac('sha256', hashKey).update(text, 'utf8').digest('hex');
}

const isFilled = (obj) => obj && typeof obj === 'object' && Object.keys(obj).length > 0;

// Builds one signed request. tokenInfo = { access_token, refresh_token, ... }.
// opts (tests only): rid, nowMs, nonce.
function buildRequest(clientId, tokenInfo, method, path, params, body, opts) {
  const o = opts || {};
  const rid = o.rid || crypto.randomUUID();
  const hashKey = md5Hex(rid + tokenInfo.refresh_token);
  const secret = makeSecret(rid, hashKey);
  let queryEnc = '';
  let bodyEnc = '';
  let url = path;
  let bodyText = null;
  if (isFilled(params)) {
    queryEnc = aesGcmEncrypt(JSON.stringify(params), secret, o.nonce);
    url += '?encdata=' + encodeURIComponent(queryEnc);
  }
  if (isFilled(body)) {
    bodyEnc = aesGcmEncrypt(JSON.stringify(body), secret, o.nonce);
    bodyText = JSON.stringify({ encdata: bodyEnc });
  }
  const headers = { 'X-appKey': clientId, 'X-requestId': rid, 'X-sid': '', 'X-time': String(o.nowMs || Date.now()) };
  if (tokenInfo.access_token) headers['X-token'] = tokenInfo.access_token;
  headers['X-sign'] = restfulSign(hashKey, queryEnc, bodyEnc, headers);
  if (bodyText !== null) headers['Content-Type'] = 'application/json';
  return { method, url, headers, bodyText, secret, hashKey };
}

class TuyaApiError extends Error {
  constructor(code, msg) { super('tuya_api_error ' + String(code) + ' ' + String(msg || '').slice(0, 80)); this.code = code; }
}

// Turns the response text into the SDK's "ret": result is decrypted (JSON if possible) when present.
function parseResponse(text, secret) {
  let ret;
  try { ret = JSON.parse(text); } catch (e) { throw new Error('tuya_bad_response'); }
  if (!ret || !ret.success) throw new TuyaApiError(ret && ret.code, ret && ret.msg);
  if (ret.result) {
    let plain;
    try { plain = aesGcmDecrypt(ret.result, secret); } catch (e) { throw new Error('tuya_decrypt_failed'); }
    try { ret.result = JSON.parse(plain); } catch (e) { ret.result = plain; }
  }
  return ret;
}

// Default HTTP layer: ({ method, url, headers, bodyText }) -> { status, text }. Tests pass their own.
function defaultHttp(timeoutMs, extraOptions) {
  return (req) => new Promise((resolve, reject) => {
    const r = https.request(req.url, { method: req.method, headers: req.headers, timeout: timeoutMs, ...(extraOptions || {}) }, (res) => {
      const chunks = [];
      res.on('data', (c) => chunks.push(c));
      res.on('end', () => resolve({ status: res.statusCode, text: Buffer.concat(chunks).toString('utf8') }));
      res.on('error', () => reject(new Error('tuya_network_error')));
    });
    r.on('timeout', () => { r.destroy(); reject(new Error('tuya_timeout')); });
    r.on('error', () => reject(new Error('tuya_network_error')));
    if (req.bodyText !== null && req.bodyText !== undefined) r.write(req.bodyText);
    r.end();
  });
}

// =====================================================================================================================
// 2. MQTT 3.1.1 packets (only what Tuya needs: CONNECT, CONNACK, SUBSCRIBE, SUBACK, PUBLISH in, PUBACK, PING, DISCONNECT)
// =====================================================================================================================
const T = { CONNECT: 1, CONNACK: 2, PUBLISH: 3, PUBACK: 4, SUBSCRIBE: 8, SUBACK: 9, PINGREQ: 12, PINGRESP: 13, DISCONNECT: 14 };

function encodeLength(n) {
  const out = [];
  do { let b = n % 128; n = Math.floor(n / 128); if (n > 0) b |= 0x80; out.push(b); } while (n > 0);
  return Buffer.from(out);
}
const mqttStr = (s) => { const b = Buffer.from(s, 'utf8'); const l = Buffer.alloc(2); l.writeUInt16BE(b.length); return Buffer.concat([l, b]); };
const u16 = (n) => { const b = Buffer.alloc(2); b.writeUInt16BE(n); return b; };
const packet = (firstByte, body) => Buffer.concat([Buffer.from([firstByte]), encodeLength(body.length), body]);

function encodeConnect(o) {
  let flags = 0x02; // clean session
  if (o.username != null) flags |= 0x80;
  if (o.password != null) flags |= 0x40;
  const parts = [mqttStr('MQTT'), Buffer.from([4, flags]), u16(o.keepAliveSec || 60), mqttStr(o.clientId)];
  if (o.username != null) parts.push(mqttStr(o.username));
  if (o.password != null) parts.push(mqttStr(o.password));
  return packet(T.CONNECT << 4, Buffer.concat(parts));
}
function encodeSubscribe(packetId, topics) {
  const parts = [u16(packetId)];
  for (const t of topics) parts.push(mqttStr(t), Buffer.from([0])); // QoS 0, like the SDK
  return packet((T.SUBSCRIBE << 4) | 0x02, Buffer.concat(parts));
}
const encodePingReq = () => Buffer.from([T.PINGREQ << 4, 0]);
const encodeDisconnect = () => Buffer.from([T.DISCONNECT << 4, 0]);
const encodePuback = (id) => packet(T.PUBACK << 4, u16(id));
// Used by tests (fake broker) - the real broker sends these.
function encodePublish(topic, payload, qos, packetId) {
  const q = qos || 0;
  const parts = [mqttStr(topic)];
  if (q > 0) parts.push(u16(packetId || 1));
  parts.push(Buffer.isBuffer(payload) ? payload : Buffer.from(payload, 'utf8'));
  return packet((T.PUBLISH << 4) | (q << 1), Buffer.concat(parts));
}
const encodeConnack = (rc) => Buffer.from([T.CONNACK << 4, 2, 0, rc || 0]);
const encodeSuback = (id, n) => packet(T.SUBACK << 4, Buffer.concat([u16(id), Buffer.alloc(n)]));

// Cuts a TCP byte stream into packets: push(chunk) -> [{ type, flags, body }]
class PacketParser {
  constructor() { this.buf = Buffer.alloc(0); }
  push(chunk) {
    this.buf = Buffer.concat([this.buf, chunk]);
    const out = [];
    for (;;) {
      if (this.buf.length < 2) break;
      let len = 0, mult = 1, i = 1, done = false;
      for (; i < Math.min(this.buf.length, 5); i++) {
        len += (this.buf[i] & 0x7f) * mult;
        mult *= 128;
        if (!(this.buf[i] & 0x80)) { done = true; i++; break; }
      }
      if (!done) { if (this.buf.length >= 5) throw new Error('mqtt_bad_length'); break; }
      if (this.buf.length < i + len) break;
      out.push({ type: this.buf[0] >> 4, flags: this.buf[0] & 0x0f, body: this.buf.subarray(i, i + len) });
      this.buf = this.buf.subarray(i + len);
    }
    return out;
  }
}

function decodePublish(p) {
  const topicLen = p.body.readUInt16BE(0);
  const topic = p.body.subarray(2, 2 + topicLen).toString('utf8');
  const qos = (p.flags >> 1) & 3;
  let at = 2 + topicLen, packetId = null;
  if (qos > 0) { packetId = p.body.readUInt16BE(at); at += 2; }
  return { topic, qos, packetId, payload: p.body.subarray(at) };
}

// One MQTT connection. connect() returns a Promise of an already connected socket (TLS for Tuya).
// Everything ends in onClose(reason) exactly once; open() never rejects.
class MqttClient {
  constructor(o) {
    this.o = o;
    this.timers = o.timers || { setTimeout, clearTimeout, now: () => Date.now() };
    this.keepAliveMs = (o.keepAliveSec || 60) * 1000;
    this.socket = null; this.parser = new PacketParser();
    this.closed = false; this.quiet = false; this.lastRx = 0; this.pingTimer = null; this.connackTimer = null; this.nextId = 1;
  }
  async open() {
    try { this.socket = await this.o.connect(); } catch (e) { return this._close('connect_failed'); }
    if (this.closed) { try { this.socket.destroy(); } catch (e) { /* ignore */ } return undefined; }
    const s = this.socket;
    this.lastRx = this.timers.now();
    s.on('data', (d) => this._onData(d));
    s.on('error', () => this._close('socket_error'));
    s.on('close', () => this._close('socket_closed'));
    s.write(encodeConnect({ clientId: this.o.clientId, username: this.o.username, password: this.o.password, keepAliveSec: this.o.keepAliveSec || 60 }));
    this.connackTimer = this.timers.setTimeout(() => this._close('connack_timeout'), 15000);
    return undefined;
  }
  _onData(chunk) {
    this.lastRx = this.timers.now();
    let packets;
    try { packets = this.parser.push(chunk); } catch (e) { return this._close('bad_packet'); }
    for (const p of packets) {
      if (this.closed) return undefined;
      if (p.type === T.CONNACK) this._onConnack(p.body[1]);
      else if (p.type === T.PUBLISH) this._onPublish(p);
      // SUBACK and PINGRESP need no action: receiving them already refreshed lastRx
    }
    return undefined;
  }
  _onConnack(rc) {
    this.timers.clearTimeout(this.connackTimer);
    if (rc !== 0) return this._close('connack_' + rc); // 5 = not authorised: the caller fetches fresh credentials
    const topics = this.o.topics || [];
    for (let i = 0; i < topics.length; i += 20) this.socket.write(encodeSubscribe(this.nextId++, topics.slice(i, i + 20))); // 20 per packet like the SDK
    this._armPing();
    if (this.o.onReady) this.o.onReady();
    return undefined;
  }
  _onPublish(p) {
    let m;
    try { m = decodePublish(p); } catch (e) { return this._close('bad_packet'); }
    if (m.qos === 1) this.socket.write(encodePuback(m.packetId));
    if (this.o.onMessage) { try { this.o.onMessage(m.topic, m.payload); } catch (e) { /* a bad listener must not drop the link */ } }
    return undefined;
  }
  _armPing() {
    this.pingTimer = this.timers.setTimeout(() => {
      if (this.closed) return;
      if (this.timers.now() - this.lastRx > this.keepAliveMs * 1.5) return this._close('keepalive_timeout');
      this.socket.write(encodePingReq());
      this._armPing();
      return undefined;
    }, this.keepAliveMs / 2);
  }
  _close(reason) {
    if (this.closed) return undefined;
    this.closed = true;
    this.timers.clearTimeout(this.pingTimer); this.timers.clearTimeout(this.connackTimer);
    try { if (this.socket) this.socket.destroy(); } catch (e) { /* ignore */ }
    if (!this.quiet && this.o.onClose) this.o.onClose(reason);
    return undefined;
  }
  // Closes on purpose: no onClose call.
  stop() {
    this.quiet = true;
    try { if (this.socket && !this.closed) this.socket.write(encodeDisconnect()); } catch (e) { /* ignore */ }
    this._close('stopped');
  }
}

// =====================================================================================================================
// 3. The transport
// =====================================================================================================================
const BREAKER_CODES = new Set(['switch', 'switch_1']);

function defaultMqttConnect(url) {
  const u = new URL(url); // ssl://host:port from the Tuya MQTT config
  return new Promise((resolve, reject) => {
    const s = tls.connect({ host: u.hostname, port: Number(u.port) || 8883, servername: u.hostname }, () => resolve(s));
    s.once('error', reject);
  });
}

function createTuyaTransport(opts) {
  const o = opts || {};
  if (!o.endpoint || !/^https:\/\//.test(o.endpoint)) throw new Error('tuya_transport: endpoint (https URL) required');
  if (!o.clientId) throw new Error('tuya_transport: clientId required');
  const endpoint = o.endpoint.replace(/\/+$/, '');
  const http = o.http || defaultHttp(o.timeoutMs || 60000, o.httpsOptions);
  const now = o.now || (() => Date.now());
  const timers = o.timers || { setTimeout, clearTimeout, now };
  const mqttConnect = o.mqttConnect || defaultMqttConnect;

  // One signed call. Returns the parsed response (result already decrypted).
  async function call(tokenInfo, method, path, params, body) {
    const req = buildRequest(o.clientId, tokenInfo, method, path, params, body, { nowMs: now() });
    const res = await http({ method, url: endpoint + req.url, headers: req.headers, bodyText: req.bodyText });
    if (!res || res.status < 200 || res.status >= 300) throw new Error('tuya_http_' + (res && res.status));
    return parseResponse(res.text, req.secret);
  }

  // Same call as the SDK: GET /v1.0/m/token/<refresh token>. The answer gives the new "t" at top level.
  async function refreshToken(tokenInfo) {
    const ret = await call(tokenInfo, 'GET', '/v1.0/m/token/' + tokenInfo.refresh_token);
    const r = ret.result || {};
    if (!r.accessToken || !r.refreshToken) throw new Error('tuya_refresh_bad_result');
    return { t: ret.t, uid: r.uid, expire_time: r.expireTime, access_token: r.accessToken, refresh_token: r.refreshToken };
  }

  // homes -> devices per home. Same endpoints as the SDK's update_device_cache (the per-device spec calls are not needed).
  async function discover(tokenInfo) {
    const homes = (await call(tokenInfo, 'GET', '/v1.0/m/life/users/homes')).result || [];
    const ownerIds = homes.map((h) => String(h.ownerId));
    const devices = [];
    for (const h of homes) {
      const list = (await call(tokenInfo, 'GET', '/v1.0/m/life/ha/home/devices', { homeId: String(h.ownerId) })).result || [];
      for (const d of list) {
        const status = {};
        for (const s of d.status || []) if (s && 'code' in s && 'value' in s) status[s.code] = s.value;
        devices.push({ id: d.id, productId: d.product_id, online: d.online, status });
      }
    }
    return { ownerIds, devices };
  }

  function pickDevice(devices) {
    const d = devices.find((x) => (o.deviceId ? x.id === o.deviceId : o.productId ? x.productId === o.productId : false));
    if (!d) throw new Error('tuya_device_not_found');
    return d;
  }

  async function fetchStatus(tokenInfo) {
    const d = pickDevice((await discover(tokenInfo)).devices);
    return { online: d.online === true, status: d.status };
  }

  // Safety: refuses unless the caller passed allowCommands: true. Breaker switch codes need a second explicit flag.
  // The connector's own gates (commandsEnabled, breakerSwitchingApproved, fencing, ledger) still apply before this is called.
  async function sendCommand(tokenInfo, cmd) {
    if (o.allowCommands !== true) throw new Error('commands_not_implemented_for_safety');
    if (!o.deviceId) throw new Error('tuya_device_id_required');
    const code = String((cmd && cmd.code) || '');
    if (!code) throw new Error('tuya_command_code_required');
    if (BREAKER_CODES.has(code) && o.allowBreakerSwitch !== true) throw new Error('breaker_switch_not_implemented_for_safety');
    const ret = await call(tokenInfo, 'POST', '/v1.1/m/thing/' + o.deviceId + '/commands', null, { commands: [{ code, value: cmd.value }] });
    return { success: true, result: ret.result === undefined ? null : ret.result };
  }

  async function getMqttConfig(tokenInfo) {
    const ret = await call(tokenInfo, 'POST', '/v1.0/m/life/ha/access/config', null, { linkId: 'tuya-device-sharing-sdk-python.' + crypto.randomUUID() });
    const r = ret.result || {};
    const topic = r.topic || {};
    if (!r.url || !r.clientId || !topic.ownerId || !topic.devId) throw new Error('tuya_mqtt_config_bad');
    return { url: r.url, clientId: r.clientId, username: r.username, password: r.password, expireTime: r.expireTime || 7200,
      ownerTopic: topic.ownerId.sub, devTopic: topic.devId.sub };
  }

  // Push message -> { status: { code: value }, ts?, devId } or null. Only status reports (protocol 4) of our device.
  function parsePush(payload, devId) {
    let msg;
    try { msg = JSON.parse(Buffer.from(payload).toString('utf8')); } catch (e) { return null; }
    if (!msg || msg.protocol !== 4 || !msg.data || msg.data.devId !== devId || !Array.isArray(msg.data.status)) return null;
    const status = {};
    let ts = null;
    for (const item of msg.data.status) {
      if (!item || !('value' in item)) continue;
      const code = item.code != null ? item.code : (o.dpCodes && o.dpCodes[item.dpId]); // dpId-only items need the caller's map
      if (!code) continue;
      status[code] = item.value;
      if (typeof item.t === 'number') ts = Math.max(ts || 0, item.t);
    }
    if (Object.keys(status).length === 0) return null;
    return { status, ts: ts || undefined, devId };
  }

  // Live push over MQTT. Like the SDK: fresh credentials for every (re)connect, renew 60 s before they expire,
  // wait 1,2,4..60 s between failed attempts (the wait goes back to 1 s after a planned renewal).
  // h = { getTokenInfo() -> tokenInfo | Promise, onPush(msg), onState(text)? }. Returns { stop() }.
  function startPush(h) {
    let stopped = false, client = null, retryTimer = null, renewTimer = null, generation = 0, backoff = 1;
    const say = (s) => { if (h.onState) { try { h.onState(s); } catch (e) { /* ignore */ } } };
    const clearAll = () => { timers.clearTimeout(retryTimer); timers.clearTimeout(renewTimer); if (client) { client.stop(); client = null; } };
    function retryLater() {
      const wait = backoff;
      backoff = Math.min(backoff * 2, 60);
      retryTimer = timers.setTimeout(cycle, wait * 1000);
    }
    async function cycle() {
      if (stopped) return;
      clearAll();
      const gen = ++generation;
      try {
        say('connecting');
        const tok = await h.getTokenInfo();
        const cfg = await getMqttConfig(tok);
        const disc = await discover(tok);
        if (stopped || gen !== generation) return;
        const dev = pickDevice(disc.devices);
        const suffixes = o.supportLocal === true ? ['/pen'] : o.supportLocal === false ? ['/sta'] : ['/pen', '/sta'];
        const topics = disc.ownerIds.map((id) => cfg.ownerTopic.replace('{ownerId}', id))
          .concat(suffixes.map((s) => cfg.devTopic.replace('{devId}', dev.id) + s));
        client = new MqttClient({
          connect: () => mqttConnect(cfg.url), clientId: cfg.clientId, username: cfg.username, password: cfg.password,
          keepAliveSec: o.keepAliveSec || 60, topics, timers,
          onReady: () => { if (gen === generation) say('connected'); },
          onMessage: (_topic, payload) => { const m = gen === generation && parsePush(payload, dev.id); if (m) h.onPush(m); },
          onClose: (reason) => { if (gen !== generation || stopped) return; say('closed:' + reason); timers.clearTimeout(renewTimer); retryLater(); },
        });
        renewTimer = timers.setTimeout(() => { backoff = 1; cycle(); }, Math.max(cfg.expireTime - 60, 1) * 1000);
        await client.open();
      } catch (e) {
        if (stopped || gen !== generation) return;
        say('error:' + String((e && e.message) || e).slice(0, 60));
        retryLater();
      }
    }
    cycle();
    return { stop() { stopped = true; generation++; clearAll(); say('stopped'); } };
  }

  return { refreshToken, fetchStatus, sendCommand, startPush, _call: call, _discover: discover, _getMqttConfig: getMqttConfig, _parsePush: parsePush };
}

// =====================================================================================================================
// 4. Config from a file and/or environment (no values are built in)
// =====================================================================================================================
// file: JSON like the Python monitor's state.json: { endpoint, token_info, client_id?, device_id?, product_id? }.
// env overrides: TUYA_ENDPOINT, TUYA_CLIENT_ID, TUYA_DEVICE_ID, TUYA_PRODUCT_ID.
function loadTuyaConfig(file, env) {
  const e = env || process.env;
  let f = {};
  if (file) { try { f = JSON.parse(fs.readFileSync(file, 'utf8')); } catch (err) { throw new Error('tuya_config_unreadable'); } }
  const cfg = {
    endpoint: e.TUYA_ENDPOINT || f.endpoint,
    clientId: e.TUYA_CLIENT_ID || f.client_id,
    deviceId: e.TUYA_DEVICE_ID || f.device_id,
    productId: e.TUYA_PRODUCT_ID || f.product_id,
    tokenInfo: f.token_info || null,
  };
  const missing = [];
  if (!cfg.endpoint) missing.push('endpoint');
  if (!cfg.clientId) missing.push('clientId');
  if (!cfg.deviceId && !cfg.productId) missing.push('deviceId or productId');
  if (missing.length) throw new Error('tuya_config_missing: ' + missing.join(', '));
  return cfg;
}

module.exports = {
  createTuyaTransport, loadTuyaConfig, TuyaApiError,
  // building blocks (used by the tests)
  buildRequest, restfulSign, makeSecret, aesGcmEncrypt, aesGcmDecrypt, parseResponse, md5Hex,
  encodeConnect, encodeSubscribe, encodePingReq, encodeDisconnect, encodePuback, encodePublish, encodeConnack, encodeSuback,
  encodeLength, PacketParser, decodePublish, MqttClient,
};
