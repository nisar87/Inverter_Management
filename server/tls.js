'use strict';
// Local HTTPS identity of one installation host (AUD-06, GAP-03; design approved with amendments at Checkpoint 1).
//
// - Certificates come from the host's OpenSSL (`openssl` command), never from a hand-written encoder. No network, no paid service.
// - The trust anchor is the full SHA-256 of the certificate's SubjectPublicKeyInfo ("pin"), shown to the owner as a QR and as the
//   complete fingerprint in groups. Renewal with the same key keeps the pin; a new key is a rotation.
// - The installation id binds certificate, origin and credential: phones check it over the pinned channel before sending a credential.
// - Rotation is atomic and replay-protected: the next pin is announced with a strictly increasing sequence number and signed by the
//   current key; the switch replaces key and certificate in one rename.
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const { execFileSync } = require('child_process');

const DAY = 86_400_000;
const VALID_DAYS = 825;
const RENEW_BEFORE_DAYS = 30;

const pinOfCert = (pem) => 'sha256/' + crypto.createHash('sha256')
  .update(new crypto.X509Certificate(pem).publicKey.export({ type: 'spki', format: 'der' })).digest('base64');
const pinOfKey = (keyPem) => 'sha256/' + crypto.createHash('sha256')
  .update(crypto.createPublicKey(keyPem).export({ type: 'spki', format: 'der' })).digest('base64');
/** The complete fingerprint for the owner to compare, in groups of four hex characters (64 characters, nothing truncated). */
const fingerprint = (pin) => Buffer.from(pin.replace(/^sha256\//, ''), 'base64').toString('hex').toUpperCase().match(/.{4}/g).join('-');

function validNames(names) {
  if (!Array.isArray(names) || names.length === 0 || names.length > 8) return false;
  return names.every((n) => typeof n === 'string' && (/^[A-Za-z0-9]([A-Za-z0-9-]{0,62}[A-Za-z0-9])?(\.[A-Za-z0-9]([A-Za-z0-9-]{0,62}[A-Za-z0-9])?)*$/.test(n) || isIp(n)));
}
const isIp = (n) => /^(25[0-5]|2[0-4]\d|1?\d?\d)(\.(25[0-5]|2[0-4]\d|1?\d?\d)){3}$/.test(n);
const san = (names) => names.map((n) => (isIp(n) ? 'IP:' : 'DNS:') + n).join(',');

function openssl(args, opensslBin) {
  return execFileSync(opensslBin, args, { stdio: ['ignore', 'pipe', 'pipe'], timeout: 30_000 });
}
function writePrivate(file, data) {
  const tmp = file + '.tmp';
  fs.writeFileSync(tmp, data, { mode: 0o600 });
  const fd = fs.openSync(tmp, 'r'); try { fs.fsyncSync(fd); } finally { fs.closeSync(fd); }
  fs.renameSync(tmp, file);
}
function newKey(file, opensslBin) {
  openssl(['genpkey', '-algorithm', 'EC', '-pkeyopt', 'ec_paramgen_curve:P-256', '-out', file + '.gen'], opensslBin);
  fs.chmodSync(file + '.gen', 0o600);
  fs.renameSync(file + '.gen', file);
}
// FINAL-04: the certificate names its installation, so every TLS connection itself proves which installation answers.
const subjectFor = (installation) => `/CN=Solar Master host/OU=installation-${installation}`;
function newCert(keyFile, certFile, names, opensslBin, installation, days = VALID_DAYS) {
  const out = certFile + '.gen';
  openssl(['req', '-x509', '-new', '-key', keyFile, '-sha256', '-days', String(days), '-subj', subjectFor(installation),
    '-addext', 'subjectAltName=' + san(names), '-addext', 'basicConstraints=critical,CA:FALSE',
    '-addext', 'keyUsage=critical,digitalSignature', '-addext', 'extendedKeyUsage=serverAuth', '-out', out], opensslBin);
  fs.renameSync(out, certFile);
}

class TlsIdentity {
  /**
   * @param {{dir: string, names: string[], now?: () => number, openssl?: string}} o
   * `names`: the LAN names or addresses phones use to reach the host; they become the certificate's subject alternative names.
   */
  constructor({ dir, names, now = Date.now, openssl: opensslBin = 'openssl' }) {
    if (!validNames(names)) throw Error('HOST_NAMES must list 1 to 8 host names or IPv4 addresses');
    Object.assign(this, { dir, names, now, opensslBin });
    fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
    this.keyFile = path.join(dir, 'host-key.pem'); this.certFile = path.join(dir, 'host-cert.pem');
    this.instFile = path.join(dir, 'installation-id'); this.rotFile = path.join(dir, 'rotation.json');
    if (!fs.existsSync(this.instFile)) writePrivate(this.instFile, crypto.randomBytes(16).toString('hex'));
    this.installation = fs.readFileSync(this.instFile, 'utf8').trim();
    if (!/^[a-f0-9]{32}$/.test(this.installation)) throw Error('installation id is damaged');
    if (!fs.existsSync(this.keyFile)) newKey(this.keyFile, opensslBin);
    this.completeRotationIfDue();
    this.ensureCertificate();
  }

  /** A certificate for the current key that covers the configured names and is not close to expiry; renewal keeps the key (and pin). */
  ensureCertificate() {
    const ok = () => {
      if (!fs.existsSync(this.certFile)) return false;
      const c = new crypto.X509Certificate(fs.readFileSync(this.certFile));
      const names = (c.subjectAltName || '').split(', ');
      return pinOfCert(fs.readFileSync(this.certFile)) === pinOfKey(fs.readFileSync(this.keyFile)) &&
        this.names.every((n) => names.includes((isIp(n) ? 'IP Address:' : 'DNS:') + n)) &&
        c.subject.includes('OU=installation-' + this.installation) &&
        Date.parse(c.validTo) - this.now() > RENEW_BEFORE_DAYS * DAY && Date.parse(c.validFrom) <= this.now() + DAY;
    };
    if (!ok()) newCert(this.keyFile, this.certFile, this.names, this.opensslBin, this.installation);
    this.cert = fs.readFileSync(this.certFile); this.key = fs.readFileSync(this.keyFile);
    this.pin = pinOfCert(this.cert);
    return this.pin;
  }

  /** Options for `https.createServer`: TLS 1.2 or newer, this certificate only. */
  serverOptions() { return { key: this.key, cert: this.cert, minVersion: 'TLSv1.2' }; }

  /** What phones may read without a credential, over the pinned channel, before they send one. */
  hello() { return { installation: this.installation, pin: this.pin, fingerprint: fingerprint(this.pin), rotation: this.rotation() }; }

  readRotation() { try { return JSON.parse(fs.readFileSync(this.rotFile, 'utf8')); } catch (_) { return { seq: 0 }; } }

  /** The pending announcement, if any: `{seq, nextPin, notBefore, sig}`, signed by the CURRENT key. */
  rotation() {
    const r = this.readRotation();
    return r.nextPin ? { seq: r.seq, nextPin: r.nextPin, notBefore: r.notBefore, installation: this.installation, sig: r.sig } : null;
  }

  static statement(installation, seq, nextPin, notBefore) { return `solar-master:tls-rotation:v1|${installation}|${seq}|${nextPin}|${notBefore}`; }

  /**
   * Starts a key rotation, owner-initiated: a new key is generated beside the current one and announced with the next sequence number.
   * Phones that read the announcement over the current pinned channel accept the next key from `notBefore` on. Atomic: the files
   * are written first, the announcement last.
   */
  startRotation(delayMs = 7 * DAY) {
    const r = this.readRotation();
    if (r.nextPin) return { ok: false, reason: 'rotation_pending' };
    const nextKey = this.keyFile + '.next';
    newKey(nextKey, this.opensslBin);
    const seq = (r.seq || 0) + 1, notBefore = this.now() + Math.max(0, delayMs);
    const nextPin = pinOfKey(fs.readFileSync(nextKey));
    const sig = crypto.sign('sha256', Buffer.from(TlsIdentity.statement(this.installation, seq, nextPin, notBefore)), this.key).toString('base64');
    writePrivate(this.rotFile, JSON.stringify({ seq, nextPin, notBefore, sig }));
    return { ok: true, seq, nextPin, notBefore };
  }

  /** At `notBefore`, the next key replaces the current one in a single rename; the sequence number is kept so it is never reused. */
  completeRotationIfDue() {
    const r = this.readRotation();
    const nextKey = this.keyFile + '.next';
    if (!r.nextPin || this.now() < r.notBefore) return false;
    if (!fs.existsSync(nextKey) || pinOfKey(fs.readFileSync(nextKey)) !== r.nextPin) return false;
    fs.renameSync(nextKey, this.keyFile);
    try { fs.unlinkSync(this.certFile); } catch (_) { /* rebuilt below */ }
    writePrivate(this.rotFile, JSON.stringify({ seq: r.seq }));
    if (this.cert) this.ensureCertificate();
    return true;
  }
}

module.exports = { TlsIdentity, pinOfCert, pinOfKey, fingerprint, validNames };
