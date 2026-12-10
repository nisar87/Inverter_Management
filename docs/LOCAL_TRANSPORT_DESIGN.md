# Local HTTPS pairing and transport — design for review (AUD-06, GAP-03)

Status: **design only, for external review before implementation.** No transport code has changed.

## Problem

The Android client accepts only `https://` origins and the platform trust store; the Node host speaks plain HTTP. A home host has
no publicly trusted certificate, so multi-phone operation currently needs a public domain and reverse proxy, which conflicts with
local-first operation. Certificate pinning on top of the platform trust store does not help: a self-signed certificate never passes
the platform check in the first place.

## Trust model

The host is its own trust anchor for one installation. Trust is established once, by the owner, at pairing, and is bound to that
installation and origin. No public CA, no domain, no internet exposure, no paid service.

### Host identity

- On first start the host generates an **ECDSA P-256 key pair** and a **self-signed certificate** (validity 825 days) whose subject
  alternative names are the host's configured LAN names/addresses (`HOST_NAMES`, e.g. `solar-host.local, 192.168.1.20`).
- The private key is stored in the host's data directory with file mode 0600 (owner-only), never logged, never sent.
- The **installation trust anchor** is the SHA-256 of the certificate's SubjectPublicKeyInfo (SPKI pin). Rotating the certificate
  while keeping the key does not change the pin; changing the key does.
- `https.createServer` serves only TLS 1.2+ with this certificate. Plain HTTP is not served in production (it remains only inside
  the CI test harness, behind an explicit test-only flag that the production entry point refuses).

### Pairing (explicit owner confirmation)

1. The owner, signed in to the host (passcode), creates a pairing code. The host shows a QR containing
   `solarmaster://pair?server=https://<name>:<port>&code=<one-time code>&pin=sha256/<base64 SPKI>&inst=<installation id>`.
   The QR already carries the pairing code today; the new fields are `pin` and `inst`.
2. The phone parses the link. It accepts it only if: the origin is `https`, has no path or credentials, and the pin is a well-formed
   SHA-256.
3. The phone shows the host name and the **first 8 characters of the pin in groups** ("Host fingerprint: 3F2A-91C0") and asks the
   owner to compare them with the same fingerprint shown on the host screen. Pairing proceeds only after the owner confirms.
4. The phone stores `{origin, pin, installation id}` in encrypted preferences together with its device credential. All three are one
   identity: changing any of them is a new enrolment, never a silent update.

### Connection verification (every request)

- OkHttp client with a **custom X509TrustManager that trusts exactly one key**: the certificate chain must be a single self-signed
  leaf whose SPKI hash equals the stored pin. It does not consult or extend the platform trust store, and it does not trust any other
  certificate. Expiry and validity dates are checked (an expired host certificate fails until the host renews it with the same key).
- **Hostname verification stays on.** The certificate's SANs must contain the stored origin's host. There is no "accept any host".
- Redirects stay disabled (already the case). A response from another origin is never followed.
- The device credential is sent only after the TLS handshake has verified the pin, and only to the stored origin.
- A pin mismatch, a missing SAN, an expired certificate or any other TLS failure is shown as "The host's identity does not match
  this installation. Nothing was sent." The phone stays a member (AUD-01) and holds; it never falls back to HTTP or to the platform
  trust store.

### Rotation and revocation

- **Certificate renewal, same key:** automatic on the host before expiry; pin unchanged; phones unaffected.
- **Key rotation (planned):** the owner starts rotation on the host. The host generates the next key and publishes
  `{nextPin, notBefore}` signed by the current key on an authenticated route. Phones that are online store the next pin; at
  `notBefore` the host switches. A phone that missed the window must re-pair (owner confirmation again). There is no unsigned
  pin update path.
- **Key compromise:** the owner re-keys the host and re-pairs every phone; the old pin is never trusted again.
- **Phone revocation:** unchanged — the host revokes the device credential; TLS does not replace credential revocation.

### Installation binding

- `inst` (a random 128-bit id the host generates once) is returned by the host in every authenticated status reply. A phone that
  sees a different installation id at the pinned origin treats it as a different installation and refuses (protects against a
  reinstalled or replaced host reusing the same address with a fresh key the owner did not pair).

### Open implementation choice (for the reviewer)

Node can generate the key pair (`crypto.generateKeyPairSync`) but has no API to create an X.509 certificate. Options:
(a) a small, audited DER encoder for one self-signed leaf inside `server/` (keeps the host dependency-free; needs its own tests
against `crypto.X509Certificate` parsing); (b) the `openssl` command when present on the host; (c) a pinned npm dependency.
Recommended: (a), with (b) accepted as an alternative the owner can choose. No option fetches anything at runtime.

## What this does not claim

- It does not protect against a compromised host or a compromised phone.
- It does not fence phones that never consult the host (see `OWNERSHIP_AND_ENROLLMENT.md`).
- LAN names (`.local`) depend on the phone resolving them; a fixed address can be configured instead.

## Test plan

Node (no network beyond loopback):
- TLS server starts with the generated key; plain HTTP refused in production mode.
- Status reply carries the installation id; pairing QR contains pin and inst.
- Renewal with the same key keeps the pin; key rotation publishes a signed next pin.

Android JVM (local TLS server in-process, synthetic keys):
- Correct pin and SAN: request succeeds; credential header sent once.
- Wrong pin (different key), right SAN: refused before any credential is sent.
- Right key, SAN does not cover the origin host: refused (hostname verification on).
- Expired certificate: refused.
- A CA-signed certificate for the same host but a different key (interception): refused.
- Redirect to another origin: not followed.
- `http://` origin or a link without a pin: refused at pairing.
- Installation id changes at the same origin: refused, membership kept.

Emulator (Room↔Node integration): the existing eight isolated Room/Node tests run over HTTPS against the real host with a generated
test key, replacing the plain-HTTP harness.

## Owner impact

One extra step at pairing: compare a short fingerprint shown on both screens. No accounts, domains or fees.

## Implementation (after review at Checkpoint 1)

The eleven approved amendments, and where each is implemented:

1. **No custom DER encoder.** Certificates come from the host's OpenSSL (`server/tls.js`, `execFileSync`, no shell). If OpenSSL is missing, the server refuses to start in local mode and says why.
2. **Full pin.** The pin is the full SHA-256 of the SPKI. The owner sees the complete 64-character fingerprint, in groups, on the host (start-up log and pairing reply) and on the phone (pairing screen). Pairing is enabled only after the owner ticks "every group matches". The QR or link carries the full pin (`p`) and the installation id (`i`).
3. **One bound identity.** Certificate, installation, origin and credential are bound together. The phone stores the anchor (origin, pin, installation) before redeeming a code, and removes it if the redemption fails. Before any credential leaves the phone (including the pairing redemption), `PinnedTransport` reads `/api/hello` over the pinned channel and checks the installation id. An anchor counts only for its own origin.
4. **Certificate and redirect checks.**
   - Validity dates are checked against the phone's clock.
   - Hostname verification stays on (OkHttp's verifier, SAN against the origin host).
   - Redirects are disabled and refused.
   - Only TLS 1.2 or newer is accepted (`ConnectionSpec.MODERN_TLS` on the phone; `minVersion` on the host).
5. **Rotation.** Rotation is atomic and replay-protected.
   - The host generates the next key and announces `{seq, nextPin, notBefore}`. The announcement is signed by the current key, with the sequence strictly increasing and never reused.
   - The phone accepts an announcement only if all of these hold:
     - it verifies with the key the phone is pinned to now;
     - it is for this installation;
     - its sequence number is greater than any accepted before.
   - The next key is trusted only from `notBefore`.
   - After the first handshake with the next key, that key becomes the pin and the old key is never trusted again.
   - On the host, the key replacement is a single rename.
6. **Refused versus possibly reached.** A TLS-layer refusal (wrong key, uncovered name, expired certificate, untrusted certificate, wrong installation, redirect) is `TransportRefused` (`LinkResult.refused`, code -2): nothing reached the server. Any other I/O failure (`unreachable`, code 0) may have reached it.
7. **Pairing codes.** Pairing codes are single-use and live for 5 minutes (unchanged, `server/pairing.js`).
8. **Compatible mode.** An existing public HTTPS installation uses `TLS_MODE=proxy`: plain HTTP is bound to 127.0.0.1 behind the owner's HTTPS proxy, and phones use the platform's normal certificate checks (no anchor). The host now refuses to start without an explicit `TLS_MODE`.
9. **Credential custody.** Unchanged in this step. Credentials still live in each phone's encrypted storage and on the host. Moving custody (for example to hardware-backed keys or end-to-end encrypted provisioning) is an architectural change for separate approval.
10. **No standalone exit.** A TLS refusal is a refusal: the phone stays a member and holds. It never falls back to plain HTTP, to the platform trust store for a pinned origin, or to standalone operation.
11. **Tests.**
    - Node `tls.test.js` (4): certificate, names, pin and private key mode; restart and renewal keep the pin; signed rotation with sequence and atomic completion; HTTPS-only serving with an unauthenticated hello.
    - JVM `LocalHttpsTest`: pins and fingerprints; pairing links; rotation acceptance (signature, sequence, installation, current key, `notBefore`, promotion); the trust manager (pinned key, expiry, empty chain); against the real host over HTTPS, pairing and authenticated calls work, while another key, another installation, another origin and the platform trust store are all refused.

Host configuration in local mode:

```
TLS_MODE=local
HOST_NAMES=solar-host.local,192.168.1.20
PORT=8443
```

`TLS_DIR` defaults to `server/tls`. Nothing is fetched or paid for.
