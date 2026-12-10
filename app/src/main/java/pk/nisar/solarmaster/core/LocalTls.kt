package pk.nisar.solarmaster.core

import okhttp3.ConnectionSpec
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.security.PublicKey
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.Date
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.X509TrustManager

/**
 * Local HTTPS for one installation (AUD-06, GAP-03; design approved with amendments at Checkpoint 1).
 *
 * The host is its own trust anchor: the phone trusts exactly the key whose full SHA-256 SPKI pin the owner confirmed at pairing,
 * bound to one origin and one installation id. Hostname verification, validity dates and "no redirects" stay on. The credential is
 * sent only after the installation id was read over the pinned channel and matched. A refusal at the TLS layer is reported as
 * [TransportRefused]: nothing reached the server. Any other I/O failure may have reached it.
 */
object TlsPins {
    private val PIN = Regex("^sha256/[A-Za-z0-9+/]{43}=$")
    fun valid(pin: String?) = pin != null && PIN.matches(pin)
    fun of(key: PublicKey): String = "sha256/" + Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(key.encoded))
    fun of(cert: X509Certificate): String = of(cert.publicKey)
    /** The complete fingerprint, as the host shows it: 64 hex characters in groups of four. Nothing is truncated. */
    fun fingerprint(pin: String): String = Base64.getDecoder().decode(pin.removePrefix("sha256/"))
        .joinToString("") { "%02X".format(it) }.chunked(4).joinToString("-")
    fun validInstallation(id: String?) = id != null && Regex("^[a-f0-9]{32}$").matches(id)
}

/** What a phone keeps for its installation's host. All of it is one identity with the origin and the credential. */
data class TlsAnchor(val origin: String, val pin: String, val installation: String,
                     val nextPin: String? = null, val nextNotBefore: Long? = null, val seq: Long = 0) {
    fun pins(nowMs: Long): List<String> = listOfNotNull(pin, nextPin?.takeIf { nextNotBefore != null && nowMs >= nextNotBefore })
    fun encode(): String = JSONObject().put("origin", origin).put("pin", pin).put("installation", installation)
        .put("nextPin", nextPin ?: JSONObject.NULL).put("nextNotBefore", nextNotBefore ?: JSONObject.NULL).put("seq", seq).toString()
    companion object {
        fun decode(text: String): TlsAnchor? = runCatching {
            val j = JSONObject(text)
            TlsAnchor(j.getString("origin"), j.getString("pin"), j.getString("installation"),
                j.optString("nextPin", "").ifEmpty { null }?.takeIf { it != "null" }, if (j.isNull("nextNotBefore")) null else j.getLong("nextNotBefore"),
                j.optLong("seq", 0)).takeIf { TlsPins.valid(it.pin) && TlsPins.validInstallation(it.installation) && (it.nextPin == null || TlsPins.valid(it.nextPin)) }
        }.getOrNull()
    }
}

/** Nothing reached the server: the host's identity did not match, or the installation is not this phone's. */
class TransportRefused(message: String) : IOException(message)

/** Trusts exactly the pinned keys, never the platform store; checks the leaf's validity dates against [now]. */
class PinnedTrust(private val pins: () -> List<String>, private val now: () -> Long = System::currentTimeMillis) : X509TrustManager {
    @Volatile var lastLeaf: X509Certificate? = null; private set
    override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {
        val leaf = chain?.firstOrNull() ?: throw CertificateException("no certificate")
        try { leaf.checkValidity(Date(now())) } catch (e: Exception) { throw CertificateException("certificate not valid now") }
        if (TlsPins.of(leaf) !in pins()) throw CertificateException("host key does not match this installation")
        lastLeaf = leaf
    }
    override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) = throw CertificateException("not a client")
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

/**
 * A signed rotation announcement from the host: accepted only for this installation, with a strictly greater sequence number, and
 * when the signature verifies with the key the phone is pinned to right now. Anything else is ignored (no unsigned pin update).
 */
object TlsRotation {
    fun statement(installation: String, seq: Long, nextPin: String, notBefore: Long) =
        "solar-master:tls-rotation:v1|$installation|$seq|$nextPin|$notBefore"

    fun accept(anchor: TlsAnchor, announcement: JSONObject?, currentKey: PublicKey?): TlsAnchor? {
        if (announcement == null || currentKey == null || TlsPins.of(currentKey) != anchor.pin) return null
        val seq = announcement.optLong("seq", -1); val next = announcement.optString("nextPin", "")
        val notBefore = announcement.optLong("notBefore", -1); val sig = announcement.optString("sig", "")
        if (announcement.optString("installation") != anchor.installation || seq <= anchor.seq || !TlsPins.valid(next) || next == anchor.pin || notBefore < 0) return null
        val ok = runCatching {
            val v = java.security.Signature.getInstance("SHA256withECDSA")
            v.initVerify(currentKey); v.update(statement(anchor.installation, seq, next, notBefore).toByteArray(Charsets.UTF_8))
            v.verify(Base64.getDecoder().decode(sig))
        }.getOrDefault(false)
        return if (ok) anchor.copy(nextPin = next, nextNotBefore = notBefore, seq = seq) else null
    }

    /** After a successful handshake with the next key, it becomes the pin; the old key is never trusted again. */
    fun promote(anchor: TlsAnchor, servedPin: String): TlsAnchor =
        if (anchor.nextPin != null && servedPin == anchor.nextPin) anchor.copy(pin = servedPin, nextPin = null, nextNotBefore = null) else anchor
}

/** The transport for a pinned local host. [anchor] and [save] keep the anchor in the phone's private storage. */
class PinnedTransport(private val base: String, private val anchor: () -> TlsAnchor?, private val save: (TlsAnchor) -> Unit,
                      private val now: () -> Long = System::currentTimeMillis) : Transport {
    private val trust = PinnedTrust({ anchor()?.takeIf { it.origin == base }?.pins(now()) ?: emptyList() }, now)
    private val client = OkHttpClient.Builder().connectTimeout(6, TimeUnit.SECONDS).readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false)
        .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
        .sslSocketFactory(SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }.socketFactory, trust).build()
    private val json = "application/json".toMediaType()
    @Volatile private var verifiedAt: Long? = null

    private fun execute(method: String, path: String, deviceToken: String?, body: String?): HttpReply {
        val b = Request.Builder().url(base + path)
        if (deviceToken != null) b.header("X-Device-Token", deviceToken)
        if (method == "GET") b.get() else b.method(method, (body ?: "{}").toRequestBody(json))
        return try {
            client.newCall(b.build()).execute().use { r ->
                if (r.isRedirect) throw TransportRefused("redirect refused")
                HttpReply(r.code, r.body?.source()?.let { src -> src.request(256 * 1024); src.buffer.snapshot().utf8() } ?: "")
            }
        } catch (e: SSLPeerUnverifiedException) { throw TransportRefused("host name not covered by the host certificate") }
        catch (e: SSLHandshakeException) { throw TransportRefused("host identity does not match this installation") }
    }

    /** Reads the installation id over the pinned channel; refuses if it is not this phone's. Applies a signed rotation announcement. */
    private fun verifyInstallation() {
        val a = anchor()?.takeIf { it.origin == base } ?: throw TransportRefused("no pinned identity for this host")
        val t = now(); val v = verifiedAt
        if (v != null && t - v in 0..600_000L) return
        val reply = execute("GET", "/api/hello", null, null)
        val j = runCatching { JSONObject(reply.body) }.getOrNull()
        if (reply.code != 200 || j == null || j.optString("installation") != a.installation) throw TransportRefused("another installation answered at this address")
        val served = trust.lastLeaf?.let { TlsPins.of(it) }
        var next = if (served != null) TlsRotation.promote(a, served) else a
        TlsRotation.accept(next, j.optJSONObject("rotation"), trust.lastLeaf?.publicKey)?.let { next = it }
        if (next != a) save(next)
        verifiedAt = t
    }

    override fun call(method: String, path: String, deviceToken: String?, jsonBody: String?): HttpReply {
        // The credential leaves the phone only after the pinned host proved it is this installation (amendment 3).
        if (deviceToken != null || path == "/api/pair/redeem") verifyInstallation()
        return execute(method, path, deviceToken, jsonBody)
    }
}
