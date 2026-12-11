'use strict';
// Local HTTPS identity (CP1 HTTPS amendments): OpenSSL certificates, full SPKI pin, installation binding, renewal keeps the pin,
// signed replay-protected rotation, HTTPS-only serving with an unauthenticated hello and the pin in the pairing link.
const test = require('node:test');
const assert = require('node:assert');
const fs = require('fs');
const os = require('os');
const path = require('path');
const https = require('https');
const crypto = require('crypto');
const { TlsIdentity, pinOfCert, fingerprint } = require('../tls');
const { create } = require('../server');
const { Authority } = require('../authority');
const { Pairing } = require('../pairing');
const { hashPasscode } = require('../auth');

const tmp = () => fs.mkdtempSync(path.join(os.tmpdir(), 'tls-'));
const DAY = 86_400_000;

test('the host identity is an OpenSSL P-256 certificate for exactly the configured names, with a full SHA-256 pin', () => {
  const id = new TlsIdentity({ dir: tmp(), names: ['solar-host.local', '127.0.0.1'] });
  const c = new crypto.X509Certificate(id.cert);
  assert.strictEqual(c.publicKey.asymmetricKeyDetails.namedCurve, 'prime256v1');
  assert.match(c.subjectAltName, /DNS:solar-host\.local/); assert.match(c.subjectAltName, /IP Address:127\.0\.0\.1/);
  assert.match(id.pin, /^sha256\/[A-Za-z0-9+/]{43}=$/);
  assert.strictEqual(fingerprint(id.pin).replace(/-/g, '').length, 64, 'the owner compares the complete fingerprint');
  assert.match(id.installation, /^[a-f0-9]{32}$/);
  assert.ok(c.subject.includes('OU=installation-' + id.installation), 'the certificate names its installation');
  assert.strictEqual((fs.statSync(id.keyFile).mode & 0o077), 0, 'the private key is owner-only');
  assert.throws(() => new TlsIdentity({ dir: tmp(), names: ['bad name!'] }));
  assert.throws(() => new TlsIdentity({ dir: tmp(), names: [] }));
});

test('restart keeps identity; renewal near expiry keeps the key and the pin; a changed name set re-issues with the same pin', () => {
  const dir = tmp(); let now = Date.now();
  const a = new TlsIdentity({ dir, names: ['solar-host.local'], now: () => now });
  const b = new TlsIdentity({ dir, names: ['solar-host.local'], now: () => now });
  assert.strictEqual(b.pin, a.pin); assert.strictEqual(b.installation, a.installation);
  assert.ok(b.cert.equals(a.cert), 'no needless re-issue');
  now += 800 * DAY;
  const c = new TlsIdentity({ dir, names: ['solar-host.local'], now: () => now });
  assert.ok(!c.cert.equals(a.cert), 'renewed'); assert.strictEqual(c.pin, a.pin, 'same key, same pin');
  const d = new TlsIdentity({ dir, names: ['solar-host.local', '192.168.1.20'], now: () => now });
  assert.strictEqual(d.pin, a.pin); assert.match(new crypto.X509Certificate(d.cert).subjectAltName, /192\.168\.1\.20/);
});

test('rotation is announced with an increasing sequence, signed by the current key, and completes atomically at notBefore', () => {
  const dir = tmp(); let now = Date.now();
  const id = new TlsIdentity({ dir, names: ['solar-host.local'], now: () => now });
  const oldPin = id.pin, oldCert = id.cert;
  const r = id.startRotation(DAY);
  assert.ok(r.ok); assert.strictEqual(r.seq, 1); assert.notStrictEqual(r.nextPin, oldPin);
  assert.strictEqual(id.startRotation().reason, 'rotation_pending', 'one rotation at a time');
  const a = id.hello().rotation;
  const statement = Buffer.from(TlsIdentity.statement(id.installation, a.seq, a.nextPin, a.notBefore));
  assert.ok(crypto.verify('sha256', statement, new crypto.X509Certificate(oldCert).publicKey, Buffer.from(a.sig, 'base64')));
  assert.ok(!crypto.verify('sha256', Buffer.from(TlsIdentity.statement(id.installation, a.seq - 1, a.nextPin, a.notBefore)),
    new crypto.X509Certificate(oldCert).publicKey, Buffer.from(a.sig, 'base64')), 'a replayed or altered sequence does not verify');
  assert.strictEqual(id.completeRotationIfDue(), false, 'not before notBefore');
  now += DAY + 1;
  assert.strictEqual(id.completeRotationIfDue(), true);
  assert.strictEqual(id.pin, r.nextPin); assert.strictEqual(id.hello().rotation, null);
  const again = id.startRotation(0); assert.strictEqual(again.seq, 2, 'the sequence is never reused');
  const restarted = new TlsIdentity({ dir, names: ['solar-host.local'], now: () => now });
  assert.strictEqual(restarted.pin, again.nextPin, 'a due rotation completes at start-up');
});

test('the server speaks HTTPS with this certificate only, answers hello without a credential, and puts the pin in the pairing link', async () => {
  const dir = tmp();
  const tls = new TlsIdentity({ dir, names: ['localhost', '127.0.0.1'] });
  const authority = new Authority({ file: path.join(dir, 'authority.jsonl') });
  const pairing = new Pairing({ authority });
  const { server } = create({ passcodeHash: hashPasscode('abcdef'), authority, pairing, publicUrl: 'https://localhost:1', tls });
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  const port = server.address().port;
  const get = (p, ca, servername = 'localhost') => new Promise((resolve, reject) => {
    https.get({ host: '127.0.0.1', port, path: p, ca, servername, agent: false, timeout: 5000, checkServerIdentity: (h, cert) => {
      const pin = 'sha256/' + crypto.createHash('sha256').update(new crypto.X509Certificate(cert.raw).publicKey.export({ type: 'spki', format: 'der' })).digest('base64');
      return pin === tls.pin ? undefined : new Error('pin');
    } }, (res) => { let d = ''; res.on('data', (x) => { d += x; }); res.on('end', () => resolve({ code: res.statusCode, body: d, cert: res.socket.getPeerCertificate() })); })
      .on('error', reject);
  });
  try {
    const h = await get('/api/hello', tls.cert);
    assert.strictEqual(h.code, 200);
    const body = JSON.parse(h.body);
    assert.strictEqual(body.installation, tls.installation); assert.strictEqual(body.pin, tls.pin);
    assert.strictEqual(pinOfCert(tls.cert), tls.pin);
    await assert.rejects(get('/api/hello', undefined), 'not trusted without the host certificate');
    const status = await get('/api/device/status', tls.cert);
    assert.strictEqual(status.code, 401, 'device routes still need a credential');
    const plain = await new Promise((resolve) => {
      const rq = require('http').get({ host: '127.0.0.1', port, path: '/api/hello', agent: false, timeout: 2000 }, (res) => { res.resume(); resolve(res.statusCode); });
      rq.on('timeout', () => { rq.destroy(); resolve('no answer'); }); rq.on('error', () => resolve('refused'));
    });
    assert.notStrictEqual(plain, 200, 'no plain HTTP on the TLS port');
  } finally { server.closeAllConnections(); server.close(); authority.close(); }
});
