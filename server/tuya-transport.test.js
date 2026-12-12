'use strict';
// Offline tests. Everything is fake: fake token text, fake ids, fake servers on localhost or in memory.
// The signing vectors were computed with the Python SDK (tuya-device-sharing-sdk 0.2.15, customerapi.py)
// for the fake inputs below (nonce fixed to "AbCdEfGhJkMn").
const test = require('node:test');
const assert = require('node:assert');
const net = require('node:net');
const os = require('node:os');
const fs = require('node:fs');
const path = require('node:path');
const { EventEmitter } = require('node:events');
const X = require('./tuya-transport');

const TOK = { t: 1000000, uid: 'fake-uid', expire_time: 7200, access_token: 'FAKE_ACCESS_TOKEN_0000', refresh_token: 'FAKE_REFRESH_TOKEN_0000' };
const V = {
  rid: '11111111-2222-3333-4444-555555555555',
  hashKey: '4b613c7c02ab3a67fdf021b65b420d70',
  secret: '9cf8477c5dea8f61',
  query: 'QWJDZEVmR2hKa01umD7ud3aK4d7k+/w0MyVkD7eqQHh9JtIW4ai/cTQuDyzJy4c=',
  body: 'QWJDZEVmR2hKa01umD7ld3aCydSisvw/Wm1yWe7sWHQXlxgFLjBu2q4YfRV+SAsnE+wqMT2V7mlwUovPLS+oYedb2YM=',
  signGet: 'f67d0ff89cb26f025eb405048c70dc3f943ba65ea44c75163b927f832147dd15',
  signPost: '4eab209a17fb40bcb2f85d9677f5ac65d076ce35f0790d3c6bd7ce9a6db14288',
  signBoth: '6b64f7aaa443e73cfe0f96d9326139b003fb422ccc02c8d1c5e0bf446150c428',
  signNoToken: 'ab73b7774da3eab4cccb6811a34cdea05d00a2ed6431ead83f38c5ccdb098fe4',
  cipherResult: 'QWJDZEVmR2hKa01umD7pcznVmZbkrbd2dTRqYbCkDwtQwXRd7umBNBbG2kn/GUfOhw==',
  plain: '{"ok":1,"list":[1,2]}',
};
const HEADERS = { 'X-appKey': 'FAKE_APP_KEY', 'X-requestId': V.rid, 'X-sid': '', 'X-time': '1700000000000', 'X-token': TOK.access_token };
const flush = async () => { for (let i = 0; i < 8; i++) await new Promise((r) => setImmediate(r)); };

// ---------------------------------------------------------------- fake timers
function fakeTimers() {
  let now = 0, seq = 0;
  const list = new Map();
  return {
    now: () => now,
    setTimeout(fn, ms) { const id = ++seq; list.set(id, { at: now + ms, fn }); return id; },
    clearTimeout(id) { list.delete(id); },
    pending: () => list.size,
    async advance(ms) {
      const end = now + ms;
      for (;;) {
        let best = null;
        for (const [id, t] of list) if (t.at <= end && (!best || t.at < best.t.at)) best = { id, t };
        if (!best) break;
        list.delete(best.id); now = Math.max(now, best.t.at); best.t.fn(); await flush();
      }
      now = end;
    },
  };
}

// ---------------------------------------------------------------- 1. signing and encryption vs the Python SDK
test('secret, encryption and signatures match the Python SDK vectors', () => {
  assert.equal(X.md5Hex(V.rid + TOK.refresh_token), V.hashKey);
  assert.equal(X.makeSecret(V.rid, V.hashKey), V.secret);
  assert.equal(X.aesGcmEncrypt('{"homeId":"123456"}', V.secret, 'AbCdEfGhJkMn'), V.query);
  assert.equal(X.aesGcmEncrypt('{"commands":[{"code":"x","value":true}]}', V.secret, 'AbCdEfGhJkMn'), V.body);
  assert.equal(X.restfulSign(V.hashKey, V.query, '', HEADERS), V.signGet);
  assert.equal(X.restfulSign(V.hashKey, '', V.body, HEADERS), V.signPost);
  assert.equal(X.restfulSign(V.hashKey, V.query, V.body, HEADERS), V.signBoth);
  const noTok = { ...HEADERS }; delete noTok['X-token'];
  assert.equal(X.restfulSign(V.hashKey, '', '', noTok), V.signNoToken);
});

test('decrypts a Python-encrypted result and round-trips random nonces', () => {
  assert.equal(X.aesGcmDecrypt(V.cipherResult, V.secret), V.plain);
  const c = X.aesGcmEncrypt('hello', V.secret);
  assert.equal(X.aesGcmDecrypt(c, V.secret), 'hello');
  assert.throws(() => X.aesGcmDecrypt(c, '0000000000000000'));
});

test('buildRequest gives the same URL, headers and signature as the SDK would', () => {
  const r = X.buildRequest('FAKE_APP_KEY', TOK, 'GET', '/v1.0/m/life/ha/home/devices', { homeId: '123456' }, null,
    { rid: V.rid, nowMs: 1700000000000, nonce: 'AbCdEfGhJkMn' });
  assert.equal(r.url, '/v1.0/m/life/ha/home/devices?encdata=' + encodeURIComponent(V.query));
  assert.ok(r.url.includes('%2B') && r.url.includes('%2F') && r.url.includes('%3D')); // + / = are percent-encoded like requests does
  assert.equal(r.headers['X-sign'], V.signGet);
  assert.equal(r.headers['X-sid'], '');
  assert.equal(r.headers['X-token'], TOK.access_token);
  assert.equal(r.bodyText, null);
  const p = X.buildRequest('FAKE_APP_KEY', TOK, 'POST', '/x', null, { commands: [{ code: 'x', value: true }] },
    { rid: V.rid, nowMs: 1700000000000, nonce: 'AbCdEfGhJkMn' });
  assert.equal(p.headers['X-sign'], V.signPost);
  assert.deepEqual(JSON.parse(p.bodyText), { encdata: V.body });
  // no token yet: header left out
  const n = X.buildRequest('FAKE_APP_KEY', { refresh_token: TOK.refresh_token }, 'GET', '/y', null, null, { rid: V.rid, nowMs: 1700000000000 });
  assert.equal(n.headers['X-token'], undefined);
  assert.equal(n.headers['X-sign'], V.signNoToken);
});

test('parseResponse decrypts, keeps non-JSON text, and raises API errors', () => {
  const ok = X.parseResponse(JSON.stringify({ success: true, t: 5, result: V.cipherResult }), V.secret);
  assert.deepEqual(ok.result, { ok: 1, list: [1, 2] });
  assert.equal(ok.t, 5);
  const txt = X.parseResponse(JSON.stringify({ success: true, result: X.aesGcmEncrypt('plain words', V.secret) }), V.secret);
  assert.equal(txt.result, 'plain words');
  assert.throws(() => X.parseResponse(JSON.stringify({ success: false, code: 1010, msg: 'token invalid' }), V.secret), (e) => e.code === 1010);
  assert.throws(() => X.parseResponse('<html>', V.secret), /tuya_bad_response/);
  assert.throws(() => X.parseResponse(JSON.stringify({ success: true, result: 'AAAA' }), V.secret), /tuya_decrypt_failed/);
});

// ---------------------------------------------------------------- fake Tuya REST service (in memory, checks the signature)
function fakeApi(over) {
  const st = { calls: [], mqttConfigs: 0, failNext: 0, status: 200, ...(over || {}) };
  async function http(req) {
    const u = new URL(req.url);
    const h = req.headers;
    const rid = h['X-requestId'];
    const hashKey = X.md5Hex(rid + (st.refreshToken || TOK.refresh_token));
    const secret = X.makeSecret(rid, hashKey);
    const queryEnc = u.searchParams.get('encdata') || '';
    const bodyEnc = req.bodyText ? JSON.parse(req.bodyText).encdata : '';
    const bad = h['X-sign'] !== X.restfulSign(hashKey, queryEnc, bodyEnc, h) || h['X-appKey'] !== 'FAKE_APP_KEY';
    const params = queryEnc ? JSON.parse(X.aesGcmDecrypt(queryEnc, secret)) : null;
    const body = bodyEnc ? JSON.parse(X.aesGcmDecrypt(bodyEnc, secret)) : null;
    st.calls.push({ method: req.method, path: u.pathname, params, body, token: h['X-token'] });
    if (st.failNext > 0) { st.failNext--; return { status: 500, text: 'oops ' + h['X-token'] }; }
    if (bad) return { status: 200, text: JSON.stringify({ success: false, code: 1004, msg: 'sign invalid' }) };
    const ok = (result) => ({ status: st.status, text: JSON.stringify({ success: true, t: 1700000000000, result: result === undefined ? undefined : X.aesGcmEncrypt(JSON.stringify(result), secret) }) });
    const p = u.pathname;
    if (p === '/v1.0/m/token/' + (st.refreshToken || TOK.refresh_token)) { if (st.followTokens) st.refreshToken = 'FAKE_NEW_REFRESH_TOKEN'; return ok({ uid: 'fake-uid', expireTime: 7200, accessToken: 'FAKE_NEW_ACCESS_TOKEN', refreshToken: 'FAKE_NEW_REFRESH_TOKEN' }); }
    if (p === '/v1.0/m/life/users/homes') return ok([{ ownerId: 4242, name: 'fake home' }]);
    if (p === '/v1.0/m/life/ha/home/devices') {
      assert.deepEqual(params, { homeId: '4242' });
      return ok([{ id: 'fakedev1', product_id: 'fakeprod', online: true, status: [{ code: 'phase_a', value: 'CXYACKwAAdU=' }, { code: 'switch', value: true }] },
        { id: 'otherdev', product_id: 'otherprod', online: false, status: [] }]);
    }
    if (p === '/v1.0/m/life/ha/access/config') {
      st.mqttConfigs++;
      assert.ok(/^tuya-device-sharing-sdk-python\./.test(body.linkId));
      return ok({ url: 'ssl://mq.fake.invalid:8883', clientId: 'fake-mq-client-' + st.mqttConfigs, username: 'fake-mq-user', password: 'fake-mq-pass', expireTime: st.mqExpire || 7200,
        topic: { ownerId: { sub: 'fake/own/{ownerId}' }, devId: { sub: 'fake/dev/{devId}' } } });
    }
    if (p === '/v1.1/m/thing/fakedev1/commands') return ok(true);
    return { status: 404, text: 'nope' };
  }
  return { http, st };
}
const mk = (api, extra) => X.createTuyaTransport({ endpoint: 'https://fake.invalid', clientId: 'FAKE_APP_KEY', deviceId: 'fakedev1', http: api.http, ...(extra || {}) });

test('refreshToken calls the SDK token endpoint and maps the answer', async () => {
  const api = fakeApi();
  const r = await mk(api).refreshToken(TOK);
  assert.deepEqual(r, { t: 1700000000000, uid: 'fake-uid', expire_time: 7200, access_token: 'FAKE_NEW_ACCESS_TOKEN', refresh_token: 'FAKE_NEW_REFRESH_TOKEN' });
  assert.equal(api.st.calls[0].method, 'GET');
  assert.equal(api.st.calls[0].token, TOK.access_token); // signed with the old token
});

test('fetchStatus walks homes then devices and returns the status map', async () => {
  const api = fakeApi();
  const r = await mk(api).fetchStatus(TOK);
  assert.deepEqual(r, { online: true, status: { phase_a: 'CXYACKwAAdU=', switch: true } });
  assert.deepEqual(api.st.calls.map((c) => c.path), ['/v1.0/m/life/users/homes', '/v1.0/m/life/ha/home/devices']);
  await assert.rejects(mk(api, { deviceId: 'nope' }).fetchStatus(TOK), /tuya_device_not_found/);
  const byProduct = await mk(api, { deviceId: undefined, productId: 'otherprod' }).fetchStatus(TOK);
  assert.equal(byProduct.online, false);
});

test('errors never contain tokens', async () => {
  const api = fakeApi({ failNext: 1 });
  try { await mk(api).fetchStatus(TOK); assert.fail('should throw'); } catch (e) {
    assert.equal(e.message, 'tuya_http_500');
    assert.ok(!e.message.includes('FAKE_ACCESS'));
  }
  const bad = fakeApi({ refreshToken: 'something_else' });
  await assert.rejects(mk(bad).fetchStatus(TOK), (e) => /tuya_api_error 1004/.test(e.message) && !e.message.includes(TOK.access_token));
});

test('sendCommand is refused by default and for breaker codes unless both flags are given', async () => {
  const api = fakeApi();
  await assert.rejects(mk(api).sendCommand(TOK, { code: 'x', value: 1 }), /commands_not_implemented_for_safety/);
  await assert.rejects(mk(api, { allowCommands: false }).sendCommand(TOK, { code: 'x', value: 1 }), /commands_not_implemented_for_safety/);
  await assert.rejects(mk(api, { allowCommands: 'yes' }).sendCommand(TOK, { code: 'x', value: 1 }), /commands_not_implemented_for_safety/);
  assert.equal(api.st.calls.length, 0);
  const allowed = mk(api, { allowCommands: true });
  await assert.rejects(allowed.sendCommand(TOK, { code: 'switch', value: false }), /breaker_switch_not_implemented_for_safety/);
  await assert.rejects(allowed.sendCommand(TOK, { code: 'switch_1', value: false }), /breaker_switch_not_implemented_for_safety/);
  assert.equal(api.st.calls.length, 0);
  const r = await allowed.sendCommand(TOK, { code: 'some_setting', value: 5 });
  assert.equal(r.success, true);
  assert.deepEqual(api.st.calls[0].body, { commands: [{ code: 'some_setting', value: 5 }] });
  assert.equal(api.st.calls[0].path, '/v1.1/m/thing/fakedev1/commands');
});

test('constructor demands an https endpoint and an app key', () => {
  assert.throws(() => X.createTuyaTransport({ clientId: 'a' }), /endpoint/);
  assert.throws(() => X.createTuyaTransport({ endpoint: 'http://x', clientId: 'a' }), /endpoint/);
  assert.throws(() => X.createTuyaTransport({ endpoint: 'https://x' }), /clientId/);
});

// ---------------------------------------------------------------- MQTT packets
test('packet length encoding round trips (1 to 4 byte lengths)', () => {
  assert.deepEqual([...X.encodeLength(0)], [0]);
  assert.deepEqual([...X.encodeLength(127)], [127]);
  assert.deepEqual([...X.encodeLength(128)], [0x80, 1]);
  assert.deepEqual([...X.encodeLength(16383)], [0xff, 0x7f]);
  assert.deepEqual([...X.encodeLength(16384)], [0x80, 0x80, 1]);
  assert.deepEqual([...X.encodeLength(2097152)], [0x80, 0x80, 0x80, 1]);
  for (const n of [0, 5, 127, 128, 300, 16383, 16384, 70000]) {
    const out = new X.PacketParser().push(Buffer.concat([Buffer.from([0x30]), X.encodeLength(n), Buffer.alloc(n, 7)]));
    assert.equal(out.length, 1); assert.equal(out[0].body.length, n);
  }
});

test('CONNECT packet bytes', () => {
  const b = X.encodeConnect({ clientId: 'cid', username: 'usr', password: 'pw', keepAliveSec: 60 });
  const want = Buffer.concat([Buffer.from([0x10, 0x18, 0, 4]), Buffer.from('MQTT'), Buffer.from([4, 0xc2, 0, 60, 0, 3]), Buffer.from('cid'),
    Buffer.from([0, 3]), Buffer.from('usr'), Buffer.from([0, 2]), Buffer.from('pw')]);
  assert.deepEqual(b, want);
  const noAuth = X.encodeConnect({ clientId: 'c' });
  assert.equal(noAuth[9], 0x02);
});

test('SUBSCRIBE, PINGREQ, DISCONNECT, PUBACK bytes', () => {
  const s = X.encodeSubscribe(7, ['a/b', 'c']);
  assert.deepEqual([...s], [0x82, 2 + 2 + 3 + 1 + 2 + 1 + 1, 0, 7, 0, 3, 97, 47, 98, 0, 0, 1, 99, 0]);
  assert.deepEqual([...X.encodePingReq()], [0xc0, 0]);
  assert.deepEqual([...X.encodeDisconnect()], [0xe0, 0]);
  assert.deepEqual([...X.encodePuback(0x0102)], [0x40, 2, 1, 2]);
});

test('PUBLISH decode, split chunks, several packets in one chunk, QoS 1', () => {
  const big = JSON.stringify({ pad: 'x'.repeat(300) });
  const p1 = X.encodePublish('t/one', big, 0);
  const p2 = X.encodePublish('t/two', 'hello', 1, 513);
  const stream = Buffer.concat([X.encodeConnack(0), p1, p2, X.encodeSuback(1, 2)]);
  const parser = new X.PacketParser();
  const got = [];
  for (let i = 0; i < stream.length; i += 5) got.push(...parser.push(stream.subarray(i, i + 5))); // 5 byte chunks
  assert.deepEqual(got.map((p) => p.type), [2, 3, 3, 9]);
  const m1 = X.decodePublish(got[1]); const m2 = X.decodePublish(got[2]);
  assert.equal(m1.topic, 't/one'); assert.equal(m1.payload.toString(), big); assert.equal(m1.qos, 0);
  assert.equal(m2.topic, 't/two'); assert.equal(m2.payload.toString(), 'hello'); assert.equal(m2.qos, 1); assert.equal(m2.packetId, 513);
  const all = new X.PacketParser().push(stream);
  assert.equal(all.length, 4);
  assert.throws(() => new X.PacketParser().push(Buffer.from([0x30, 0xff, 0xff, 0xff, 0xff, 0x01])), /mqtt_bad_length/);
});

// ---------------------------------------------------------------- MQTT client with a fake socket and fake timers
function fakeSocket() {
  const s = new EventEmitter();
  s.written = [];
  s.destroyed = false;
  s.write = (b) => { s.written.push(Buffer.from(b)); return true; };
  s.destroy = () => { if (!s.destroyed) { s.destroyed = true; process.nextTick(() => s.emit('close')); } };
  s.types = () => s.written.map((b) => b[0] >> 4);
  return s;
}
function newClient(timers, over) {
  const sock = fakeSocket();
  const ev = { closed: [], msgs: [], ready: 0 };
  const c = new X.MqttClient({ connect: async () => sock, clientId: 'cid', username: 'u', password: 'p', keepAliveSec: 60, topics: ['fake/a', 'fake/b'], timers,
    onReady: () => ev.ready++, onClose: (r) => ev.closed.push(r), onMessage: (t, p) => ev.msgs.push([t, p.toString()]), ...(over || {}) });
  return { c, sock, ev };
}

test('client: CONNECT, then SUBSCRIBE after CONNACK, messages, pings', async () => {
  const tm = fakeTimers();
  const { c, sock, ev } = newClient(tm);
  await c.open();
  assert.deepEqual(sock.types(), [1]);
  sock.emit('data', X.encodeConnack(0));
  assert.deepEqual(sock.types(), [1, 8]);
  assert.equal(ev.ready, 1);
  sock.emit('data', Buffer.concat([X.encodePublish('fake/a', '{"n":1}', 0), X.encodePublish('fake/b', 'two', 1, 9)]));
  assert.deepEqual(ev.msgs, [['fake/a', '{"n":1}'], ['fake/b', 'two']]);
  assert.deepEqual(sock.types(), [1, 8, 4]); // PUBACK for the QoS 1 message
  await tm.advance(30000);
  assert.equal(sock.types().filter((t) => t === 12).length, 1); // PINGREQ at half the keepalive
  sock.emit('data', Buffer.from([0xd0, 0]));
  await tm.advance(30000);
  assert.equal(sock.types().filter((t) => t === 12).length, 2);
  assert.deepEqual(ev.closed, []);
});

test('client: no traffic for 1.5 x keepalive closes with keepalive_timeout', async () => {
  const tm = fakeTimers();
  const { c, sock, ev } = newClient(tm);
  await c.open(); sock.emit('data', X.encodeConnack(0));
  await tm.advance(30000); await tm.advance(30000); await tm.advance(30000); await tm.advance(30000);
  assert.deepEqual(ev.closed, ['keepalive_timeout']);
  assert.ok(sock.destroyed);
});

test('client: not authorised, connack timeout, connect failure, socket close, stop() are each reported once', async () => {
  let tm = fakeTimers();
  let t = newClient(tm); await t.c.open(); t.sock.emit('data', X.encodeConnack(5));
  assert.deepEqual(t.ev.closed, ['connack_5']);
  tm = fakeTimers(); t = newClient(tm); await t.c.open(); await tm.advance(15000);
  assert.deepEqual(t.ev.closed, ['connack_timeout']);
  tm = fakeTimers(); t = newClient(tm, { connect: async () => { throw new Error('boom'); } }); await t.c.open();
  assert.deepEqual(t.ev.closed, ['connect_failed']);
  tm = fakeTimers(); t = newClient(tm); await t.c.open(); t.sock.emit('data', X.encodeConnack(0)); t.sock.emit('close'); t.sock.emit('error', new Error('x'));
  assert.deepEqual(t.ev.closed, ['socket_closed']);
  tm = fakeTimers(); t = newClient(tm); await t.c.open(); t.sock.emit('data', X.encodeConnack(0)); t.c.stop(); await flush();
  assert.deepEqual(t.ev.closed, []); // closing on purpose is silent
  assert.equal(t.sock.written[t.sock.written.length - 1][0] >> 4, 14); // DISCONNECT sent
  assert.equal(tm.pending(), 0);
  tm = fakeTimers(); t = newClient(tm); await t.c.open(); t.sock.emit('data', Buffer.from([0x30, 0xff, 0xff, 0xff, 0xff, 1]));
  assert.deepEqual(t.ev.closed, ['bad_packet']);
});

// ---------------------------------------------------------------- push manager: reconnect logic with fake timers
function pushHarness(over) {
  const tm = fakeTimers();
  const api = fakeApi(over && over.api);
  const socks = [];
  let failConnect = 0;
  const tr = mk(api, { timers: tm, mqttConnect: async (url) => {
    assert.equal(url, 'ssl://mq.fake.invalid:8883');
    if (failConnect > 0) { failConnect--; throw new Error('down'); }
    const s = fakeSocket(); socks.push(s); return s;
  }, ...(over && over.tr) });
  const pushes = [], states = [];
  const handle = tr.startPush({ getTokenInfo: async () => TOK, onPush: (m) => pushes.push(m), onState: (s) => states.push(s) });
  return { tm, api, socks, pushes, states, handle, failConnects: (n) => { failConnect = n; } };
}

test('push: connects with fresh credentials, subscribes to owner and device topics, delivers status reports', async () => {
  const h = pushHarness();
  await flush();
  assert.equal(h.socks.length, 1);
  const conn = h.socks[0].written[0];
  assert.equal(conn[0] >> 4, 1);
  assert.ok(conn.includes(Buffer.from('fake-mq-client-1')) && conn.includes(Buffer.from('fake-mq-user')));
  h.socks[0].emit('data', X.encodeConnack(0));
  const sub = h.socks[0].written[1].toString();
  for (const t of ['fake/own/4242', 'fake/dev/fakedev1/pen', 'fake/dev/fakedev1/sta']) assert.ok(sub.includes(t), t);
  const msg = (devId, status) => X.encodePublish('fake/dev/fakedev1/sta', JSON.stringify({ protocol: 4, data: { devId, status } }));
  h.socks[0].emit('data', Buffer.concat([
    msg('fakedev1', [{ code: 'phase_a', value: 'AAAA', t: 1700000005000 }, { code: 'switch', value: true, t: 1700000004000 }]),
    msg('otherdev', [{ code: 'phase_a', value: 'BBBB' }]),                       // other device: ignored
    X.encodePublish('x', 'not json'),                                              // junk: ignored
    X.encodePublish('x', JSON.stringify({ protocol: 20, data: { bizCode: 'online' } })), // not a status report: ignored
  ]));
  assert.deepEqual(h.pushes, [{ status: { phase_a: 'AAAA', switch: true }, ts: 1700000005000, devId: 'fakedev1' }]);
  assert.ok(h.states.includes('connected'));
  h.handle.stop();
});

test('push: dpId-only items are mapped only with the caller map', async () => {
  const h = pushHarness({ tr: { dpCodes: { 6: 'phase_a' } } });
  await flush();
  h.socks[0].emit('data', X.encodeConnack(0));
  h.socks[0].emit('data', X.encodePublish('t', JSON.stringify({ protocol: 4, data: { devId: 'fakedev1', status: [{ dpId: 6, value: 'CCCC', t: 5 }, { dpId: 9, value: 1 }] } })));
  assert.deepEqual(h.pushes, [{ status: { phase_a: 'CCCC' }, ts: 5, devId: 'fakedev1' }]);
  h.handle.stop();
});

test('push: after a drop it waits 1, 2, 4 ... seconds and fetches new credentials each time', async () => {
  const h = pushHarness();
  await flush();
  h.socks[0].emit('data', X.encodeConnack(0));
  h.socks[0].emit('close');                          // drop 1
  await flush();
  assert.equal(h.socks.length, 1);
  await h.tm.advance(999); assert.equal(h.socks.length, 1);
  await h.tm.advance(1); await flush(); assert.equal(h.socks.length, 2);   // after 1 s
  assert.equal(h.api.st.mqttConfigs, 2);                                    // new credentials
  assert.ok(h.socks[1].written[0].includes(Buffer.from('fake-mq-client-2')));
  h.socks[1].emit('close');                          // drop 2 (the wait is now 2 s)
  await flush();
  await h.tm.advance(1999); assert.equal(h.socks.length, 2);
  await h.tm.advance(1); await flush(); assert.equal(h.socks.length, 3);
  h.socks[2].emit('data', X.encodeConnack(5));       // not authorised: wait 4 s, then retry
  await flush();
  await h.tm.advance(3999); assert.equal(h.socks.length, 3);
  await h.tm.advance(1); await flush(); assert.equal(h.socks.length, 4);
  h.handle.stop();
  await h.tm.advance(120000); assert.equal(h.socks.length, 4); // stopped: nothing more happens
  assert.equal(h.tm.pending(), 0);
});

test('push: wait grows to 60 s at most, also when connecting or the REST call fails', async () => {
  const h = pushHarness();
  h.failConnects(20);
  await flush();
  const waits = [1, 2, 4, 8, 16, 32, 60, 60];
  for (const w of waits) {
    const before = h.api.st.mqttConfigs;
    await h.tm.advance(w * 1000 - 1); assert.equal(h.api.st.mqttConfigs, before, 'too early at ' + w);
    await h.tm.advance(1); await flush(); assert.equal(h.api.st.mqttConfigs, before + 1, 'retry at ' + w);
  }
  h.api.st.failNext = 1;                                   // the REST call fails once
  await h.tm.advance(60000); await flush();
  assert.ok(h.states.some((s) => s.startsWith('error:tuya_http_500')));
  assert.ok(h.states.every((s) => !s.includes('FAKE_ACCESS')));
  h.handle.stop();
});

test('push: renews 60 s before the credentials expire and the wait goes back to 1 s', async () => {
  const h = pushHarness({ api: { mqExpire: 600 } });
  await flush();
  h.socks[0].emit('data', X.encodeConnack(0));
  h.socks[0].emit('close'); await flush();                   // a drop first (wait 1 s, next would be 2 s)
  await h.tm.advance(1000); await flush();
  assert.equal(h.socks.length, 2);
  h.socks[1].emit('data', X.encodeConnack(0));
  for (let i = 0; i < 17; i++) { await h.tm.advance(30000); h.socks[1].emit('data', Buffer.from([0xd0, 0])); } // broker keeps answering pings (510 s)
  await h.tm.advance(29999); assert.equal(h.socks.length, 2);
  await h.tm.advance(1); await flush();                      // 540 s after the connect: planned renewal
  assert.equal(h.socks.length, 3);
  assert.ok(h.socks[1].destroyed);                           // old link closed
  h.socks[2].emit('data', X.encodeConnack(0)); h.socks[2].emit('close'); await flush();
  await h.tm.advance(1000); await flush();
  assert.equal(h.socks.length, 4);                           // wait was reset to 1 s by the renewal
  h.handle.stop();
});

test('push: a device that is not found is retried, not thrown', async () => {
  const h = pushHarness({ tr: { deviceId: 'missing' } });
  await flush();
  assert.equal(h.socks.length, 0);
  assert.ok(h.states.includes('error:tuya_device_not_found'));
  h.handle.stop();
});

// ---------------------------------------------------------------- one real socket test: fake broker on localhost
test('push over a real local TCP socket against a fake broker', async () => {
  const received = [];
  const server = net.createServer((sock) => {
    const parser = new X.PacketParser();
    sock.on('data', (d) => {
      for (const p of parser.push(d)) {
        received.push(p.type);
        if (p.type === 1) sock.write(X.encodeConnack(0));
        if (p.type === 8) {
          sock.write(X.encodeSuback(1, 3));
          sock.write(X.encodePublish('fake/dev/fakedev1/sta', JSON.stringify({ protocol: 4, data: { devId: 'fakedev1', status: [{ code: 'phase_a', value: 'ZZZZ', t: 42 }] } })));
        }
      }
    });
  });
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  const api = fakeApi();
  const tr = mk(api, { mqttConnect: () => new Promise((resolve, reject) => { const s = net.connect(server.address().port, '127.0.0.1', () => resolve(s)); s.once('error', reject); }) });
  const got = await new Promise((resolve) => {
    const h = tr.startPush({ getTokenInfo: () => TOK, onPush: (m) => { h.stop(); resolve(m); } });
  });
  assert.deepEqual(got, { status: { phase_a: 'ZZZZ' }, ts: 42, devId: 'fakedev1' });
  assert.deepEqual(received.slice(0, 2), [1, 8]);
  await new Promise((r) => server.close(r));
});

// ---------------------------------------------------------------- the real https layer against a local fake server
test('default https layer sends method, headers and body and returns status and text', async () => {
  const http = require('node:http');
  const seen = {};
  const srv = http.createServer((req, res) => { let b = ''; req.on('data', (d) => { b += d; }); req.on('end', () => { seen.m = req.method; seen.u = req.url; seen.b = b; seen.h = req.headers['x-appkey']; res.end('hi'); }); });
  await new Promise((r) => srv.listen(0, '127.0.0.1', r));
  // The transport insists on https for real endpoints, so the plain http server is reached through the http layer option of node:https' sibling.
  const https = require('node:https');
  const orig = https.request;
  https.request = (url, opts, cb) => http.request(url.replace('https://', 'http://'), opts, cb);
  try {
    const tr = X.createTuyaTransport({ endpoint: 'https://127.0.0.1:' + srv.address().port, clientId: 'FAKE_APP_KEY', deviceId: 'd' });
    await assert.rejects(tr._call(TOK, 'POST', '/p', null, { a: 1 }), /tuya_bad_response/); // 'hi' is not JSON: proves the request got through
  } finally { https.request = orig; }
  assert.equal(seen.m, 'POST'); assert.equal(seen.u, '/p'); assert.equal(seen.h, 'FAKE_APP_KEY');
  assert.deepEqual(Object.keys(JSON.parse(seen.b)), ['encdata']);
  await new Promise((r) => srv.close(r));
});

// ---------------------------------------------------------------- config loading
test('loadTuyaConfig reads a state file and environment overrides, and reports what is missing by name', () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'tuya-cfg-'));
  const f = path.join(dir, 'state.json');
  fs.writeFileSync(f, JSON.stringify({ endpoint: 'https://fake.invalid', client_id: 'FAKE_APP_KEY', product_id: 'fakeprod', token_info: TOK }));
  const c = X.loadTuyaConfig(f, {});
  assert.deepEqual([c.endpoint, c.clientId, c.productId, c.deviceId], ['https://fake.invalid', 'FAKE_APP_KEY', 'fakeprod', undefined]);
  assert.deepEqual(c.tokenInfo, TOK);
  const e = X.loadTuyaConfig(f, { TUYA_DEVICE_ID: 'fakedev1', TUYA_ENDPOINT: 'https://other.invalid' });
  assert.equal(e.deviceId, 'fakedev1'); assert.equal(e.endpoint, 'https://other.invalid');
  assert.throws(() => X.loadTuyaConfig(null, {}), /endpoint, clientId, deviceId or productId/);
  assert.throws(() => X.loadTuyaConfig(path.join(dir, 'missing.json'), {}), /tuya_config_unreadable/);
  fs.rmSync(dir, { recursive: true });
});

// ---------------------------------------------------------------- works with the real connector
test('plugs into createConnector: token refresh and polling through the fake service', async () => {
  const { createConnector } = require('./tuya-connector');
  const api = fakeApi({ followTokens: true });
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'tuya-conn-'));
  const now = { v: 1000000 + 7200 * 1000 - 60000 }; // token ends in 1 minute: renewal due
  const c = createConnector({ stateDir: dir, transport: mk(api), clock: { now: () => now.v }, initialTokenInfo: TOK, random: () => 0.5 });
  const r = await c.poll();
  assert.equal(r.ok, true);
  assert.equal(c.health().tokenRefreshes, 1);
  assert.equal(c.getLatest().values.phase_a.value, 'CXYACKwAAdU=');
  assert.ok(api.st.calls.slice(1).every((x) => x.token === 'FAKE_NEW_ACCESS_TOKEN')); // later calls use the new token
  fs.rmSync(dir, { recursive: true });
});
