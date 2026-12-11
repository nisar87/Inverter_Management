package pk.nisar.solarmaster

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume
import org.junit.Test
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.OkHttpTransport
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import javax.net.ssl.SSLContext

/**
 * Local HTTPS (CP1 HTTPS amendments), phone side: pins, pairing links, rotation and the trust manager as units, and the whole path
 * against the REAL Node host over HTTPS (harness in HTTPS mode, its own OpenSSL identity).
 */
class LocalHttpsTest {
    private var proc: Process? = null
    @After fun stop() { proc?.outputStream?.close(); proc?.waitFor(); proc = null }

    // ---------- units
    @Test fun pinsAndFingerprintsAreTheFullSha256() {
        val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val pin = TlsPins.of(kp.public)
        assertTrue(TlsPins.valid(pin)); assertEquals(64, TlsPins.fingerprint(pin).replace("-", "").length)
        assertFalse(TlsPins.valid("sha256/short")); assertFalse(TlsPins.valid(null))
        assertTrue(TlsPins.validInstallation("a".repeat(32))); assertFalse(TlsPins.validInstallation("A".repeat(32)))
    }

    @Test fun pairingLinksCarryPinAndInstallationTogetherAndOnlyWithAnHttpsServer() {
        val pin = "sha256/" + Base64.getEncoder().encodeToString(ByteArray(32) { 7 })
        val inst = "b".repeat(32); val code = "C".repeat(24)
        val link = PairingLink("https://solar-host.local:8443", code, pin, inst)
        assertEquals(link, PairingLinks.parse(link.toUri()))
        assertNull("a pin without an installation", PairingLinks.parse("solarmaster://pair?s=https%3A%2F%2Fh.local&c=$code&p=${java.net.URLEncoder.encode(pin, "UTF-8")}"))
        assertNull("a malformed pin", PairingLinks.parse("solarmaster://pair?s=https%3A%2F%2Fh.local&c=$code&p=sha256%2Fx&i=$inst"))
        assertNull("a pin without a server", PairingLinks.parse("solarmaster://pair?c=$code&p=${java.net.URLEncoder.encode(pin, "UTF-8")}&i=$inst"))
        assertEquals("an older link without a pin still parses (public HTTPS mode)", PairingLink("https://h.local", code), PairingLinks.parse("solarmaster://pair?s=https%3A%2F%2Fh.local&c=$code"))
    }

    @Test fun rotationIsAcceptedOnlyWhenSignedByTheCurrentKeyForThisInstallationWithAGreaterSequence() {
        val g = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
        val current = g.generateKeyPair(); val next = g.generateKeyPair(); val stranger = g.generateKeyPair()
        val inst = "c".repeat(32)
        val anchor = TlsAnchor("https://h.local:8443", TlsPins.of(current.public), inst, seq = 3)
        fun announce(seq: Long, signer: java.security.PrivateKey = current.private, installation: String = inst, nextPin: String = TlsPins.of(next.public)): JSONObject {
            val s = Signature.getInstance("SHA256withECDSA").apply { initSign(signer); update(TlsRotation.statement(installation, seq, nextPin, 1_000).toByteArray()) }
            return JSONObject().put("seq", seq).put("nextPin", nextPin).put("notBefore", 1_000).put("installation", installation).put("sig", Base64.getEncoder().encodeToString(s.sign()))
        }
        val ok = TlsRotation.accept(anchor, announce(4), current.public)!!
        assertEquals(TlsPins.of(next.public), ok.nextPin); assertEquals(4L, ok.seq)
        assertNull("a replayed sequence", TlsRotation.accept(anchor, announce(3), current.public))
        assertNull("signed by another key", TlsRotation.accept(anchor, announce(4, stranger.private), current.public))
        assertNull("for another installation", TlsRotation.accept(anchor, announce(4, installation = "d".repeat(32)), current.public))
        assertNull("verified with a key that is not the pinned one", TlsRotation.accept(anchor, announce(4), stranger.public))
        assertEquals("not trusted before notBefore", listOf(anchor.pin), ok.pins(999)); assertEquals(2, ok.pins(1_000).size)
        val promoted = TlsRotation.promote(ok, ok.nextPin!!)
        assertEquals(TlsPins.of(next.public), promoted.pin); assertNull(promoted.nextPin)
        assertEquals("the old key is never trusted again", listOf(promoted.pin), promoted.pins(5_000))
        assertEquals(promoted, TlsAnchor.decode(promoted.encode()))
    }

    private fun openssl(vararg args: String): Boolean =
        runCatching { ProcessBuilder("openssl", *args).redirectErrorStream(true).start().let { it.inputStream.readBytes(); it.waitFor() == 0 } }.getOrDefault(false)

    @Test fun theTrustManagerAcceptsOnlyThePinnedKeyWhileTheCertificateIsValid() {
        val dir = createTempDir("pin")
        val made = openssl("req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes", "-keyout", File(dir, "k.pem").path,
            "-out", File(dir, "c.pem").path, "-days", "2", "-subj", "/CN=t", "-addext", "subjectAltName=DNS:localhost")
        if (!made) { if (System.getenv("CI") != null) fail("openssl is required in CI"); Assume.assumeTrue(false) }
        val cert = File(dir, "c.pem").inputStream().use { CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate }
        val now = System.currentTimeMillis()
        PinnedTrust({ listOf(TlsPins.of(cert)) }, { now }).checkServerTrusted(arrayOf(cert), "ECDHE_ECDSA")
        assertThrows(CertificateException::class.java) { PinnedTrust({ listOf("sha256/" + Base64.getEncoder().encodeToString(ByteArray(32))) }, { now }).checkServerTrusted(arrayOf(cert), "x") }
        assertThrows("expired", CertificateException::class.java) { PinnedTrust({ listOf(TlsPins.of(cert)) }, { now + 5 * 86_400_000L }).checkServerTrusted(arrayOf(cert), "x") }
        assertThrows(CertificateException::class.java) { PinnedTrust({ listOf(TlsPins.of(cert)) }).checkServerTrusted(emptyArray(), "x") }
    }

    // ---------- against the real host over HTTPS
    private data class Host(val port: Int, val pin: String, val installation: String, val passcode: String, val dir: String = "")

    private fun start(dir: String? = null, port: Int = 0, rotate: Boolean = false): Host {
        val node = listOf("node", "nodejs").firstOrNull { runCatching { ProcessBuilder(it, "--version").start().waitFor() == 0 }.getOrDefault(false) }
        val harness = listOf("../server/test/harness.js", "server/test/harness.js").map { File(it) }.firstOrNull { it.exists() }
        if (node == null || harness == null || !openssl("version")) { if (System.getenv("CI") != null) fail("node, harness and openssl are required in CI"); Assume.assumeTrue(false) }
        val cmd = mutableListOf(node!!, harness!!.path); if (dir != null) { cmd += dir; cmd += port.toString() }
        proc = ProcessBuilder(cmd).also { it.environment()["HARNESS_TLS"] = "1"; if (rotate) it.environment()["HARNESS_TLS_ROTATE"] = "1" }.start()
        val j = JSONObject(BufferedReader(InputStreamReader(proc!!.inputStream)).readLine())
        return Host(j.getInt("port"), j.getString("pin"), j.getString("installation"), j.getString("passcode"), j.getString("dir"))
    }

    /** The owner's own calls, over a client that also trusts only the host's pinned key. */
    private fun ownerPairingCode(h: Host): String {
        val trust = PinnedTrust({ listOf(h.pin) })
        val c = OkHttpClient.Builder().sslSocketFactory(SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }.socketFactory, trust).build()
        fun post(path: String, body: JSONObject, bearer: String? = null): JSONObject {
            val r = Request.Builder().url("https://127.0.0.1:${h.port}$path").post(body.toString().toRequestBody("application/json".toMediaType()))
            bearer?.let { r.header("Authorization", "Bearer $it") }
            return c.newCall(r.build()).execute().use { JSONObject(it.body!!.string()) }
        }
        val token = post("/api/login", JSONObject().put("passcode", h.passcode)).getString("token")
        return post("/api/authority/pair", JSONObject().put("name", "test"), token).getString("code")
    }

    @Test fun aPhonePairsAndWorksOverTheHostsPinnedHttpsAndNothingElseIsTrusted() {
        val h = start(); val base = "https://127.0.0.1:${h.port}"
        var stored = TlsAnchor(base, h.pin, h.installation)
        val transport = PinnedTransport(base, { stored }, { stored = it })
        val paired = DeviceLink.redeem(transport, ownerPairingCode(h), "phone-https-0001", "Phone")
        assertTrue(paired.reason, paired.ok)
        val link = DeviceLink(transport, token = { paired.value!!.token })
        assertTrue("authenticated calls work over the pinned channel", link.status().ok)

        val wrongKey = TlsAnchor(base, "sha256/" + Base64.getEncoder().encodeToString(ByteArray(32) { 1 }), h.installation)
        val r1 = DeviceLink(PinnedTransport(base, { wrongKey }, {}), token = { paired.value!!.token }).status()
        assertTrue("another key: refused, nothing sent", r1.refused)

        val wrongInstallation = TlsAnchor(base, h.pin, "e".repeat(32))
        val r2 = DeviceLink(PinnedTransport(base, { wrongInstallation }, {}), token = { paired.value!!.token }).status()
        assertTrue("another installation at the same address: refused before the credential is sent", r2.refused)

        val other = "https://localhost:${h.port}"            // covered by the certificate, but not the origin this anchor is for
        val r3 = DeviceLink(PinnedTransport(other, { stored }, {}), token = { paired.value!!.token }).status()
        assertTrue("an anchor counts only for its own origin", r3.refused)

        val r4 = DeviceLink(OkHttpTransport(base), token = { paired.value!!.token }).status()
        assertTrue("the platform trust store never trusts the local host: refused, not 'maybe sent'", r4.refused)
    }

    @Test fun aNameTheCertificateDoesNotCoverIsRefused() {
        val h = start()
        val base = "https://127.0.0.2:${h.port}"                 // loopback, same key, but not in the certificate's names
        val anchor = TlsAnchor(base, h.pin, h.installation)
        val r = runCatching { PinnedTransport(base, { anchor }, {}).call("GET", "/api/hello", null, null) }
        val e = r.exceptionOrNull()
        assertTrue("refused at the TLS layer: ${e?.javaClass}", e is TransportRefused || e is java.net.ConnectException)
    }

    /** FINAL-04 through the real host: signed announcement, restart, the next key trusted from notBefore, promotion, retirement. */
    @Test fun aKeyRotationCompletesAcrossRestartsAndTheOldKeyIsNeverTrustedAgain() {
        val h = start(); val base = "https://127.0.0.1:${h.port}"
        var stored = TlsAnchor(base, h.pin, h.installation)
        val token = DeviceLink.redeem(PinnedTransport(base, { stored }, { stored = it }), ownerPairingCode(h), "phone-rot-0001", "Phone").value!!.token
        stop()
        val announcing = start(h.dir, h.port, rotate = true)
        assertEquals("the announcement does not change the key in use", h.pin, announcing.pin)
        assertTrue(DeviceLink(PinnedTransport(base, { stored }, { stored = it }), token = { token }).status().ok)
        val next = stored.nextPin
        assertNotNull("the signed announcement was accepted", next); assertEquals(1L, stored.seq)
        stop()
        val rotated = start(h.dir, h.port)
        assertEquals("the restart completed the rotation", next, rotated.pin)
        assertTrue("the next key is trusted from notBefore", DeviceLink(PinnedTransport(base, { stored }, { stored = it }), token = { token }).status().ok)
        assertEquals(next, stored.pin); assertTrue("the old key is retired", h.pin in stored.retired); assertNull(stored.nextPin)
        val oldOnly = stored.copy(pin = h.pin, retired = emptyList())
        assertTrue("an anchor holding only the old key is refused", DeviceLink(PinnedTransport(base, { oldOnly }, {}), token = { token }).status().refused)
    }

    @Test fun aMissingOrDamagedPinnedIdentityRefusesInsteadOfFallingBack() {
        val r = DeviceLink(RefusingTransport("missing"), token = { "t" }).status()
        assertTrue(r.refused); assertFalse(r.unreachable)
    }
}
