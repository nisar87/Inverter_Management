package pk.nisar.solarmaster.core

import org.json.JSONArray
import org.json.JSONObject
import pk.nisar.solarmaster.data.DayUsage
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * GAP-15 / AUD-12: an encrypted, versioned recovery package the owner keeps outside the phone.
 *
 * - Sealed with AES-256-GCM under a key derived from the owner's passphrase (PBKDF2-HMAC-SHA256, 210 000 iterations, random salt);
 *   the header is authenticated, so a wrong passphrase, a changed header or any tampering is detected and nothing is restored.
 * - Never contains a secret: no API key, device credential, Tuya key, passcode, pin, account identifiers or account digests.
 * - Contents: portable settings, daily totals with the inverter identity that measured them, confirmed bills.
 */
object RecoveryPackage {
    const val HEADER = "SOLARMASTER-RECOVERY 2"
    const val ITERATIONS = 210_000
    const val MIN_PASSPHRASE = 10
    private val random = SecureRandom()

    data class Bill(val meter: Int, val revision: Int, val savedAt: Long, val provenance: String, val details: Map<String, Any?>)
    data class Content(val createdAtMs: Long, val inverterIdentity: String?, val prefs: Map<String, Any>, val days: List<DayUsage>,
                       val dayTags: Map<String, String>, val bills: List<Bill>)

    private fun key(passphrase: CharArray, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(passphrase, salt, iterations, 256)
        try { return SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded, "AES") } finally { spec.clearPassword() }
    }

    fun encode(c: Content): ByteArray {
        val j = JSONObject().put("version", 2).put("createdAtMs", c.createdAtMs).put("inverterIdentity", c.inverterIdentity ?: JSONObject.NULL)
        j.put("backup", Backup.encode(c.prefs, c.days))
        j.put("dayTags", JSONObject().apply { c.dayTags.forEach { (k, v) -> put(k, v) } })
        j.put("bills", JSONArray().apply { c.bills.forEach { b ->
            put(JSONObject().put("meter", b.meter).put("revision", b.revision).put("savedAt", b.savedAt).put("provenance", b.provenance)
                .put("details", JSONObject(b.details.mapValues { it.value ?: JSONObject.NULL }))) } })
        return j.toString().toByteArray(Charsets.UTF_8)
    }

    fun decode(bytes: ByteArray): Content? = runCatching {
        val j = JSONObject(String(bytes, Charsets.UTF_8))
        require(j.getInt("version") == 2)
        val legacy = Backup.decode(j.getString("backup")) ?: error("no settings")
        val tags = j.getJSONObject("dayTags").let { o -> o.keys().asSequence().associateWith { o.getString(it) } }
            .filter { (k, v) -> Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(k) && Regex("^[a-f0-9]{32}$").matches(v) }
        val bills = j.getJSONArray("bills").let { a -> (0 until a.length()).map { a.getJSONObject(it) }.map { b ->
            Bill(b.getInt("meter").also { require(it in 0..1) }, b.getInt("revision").also { require(it in 1..100_000) }, b.getLong("savedAt"),
                b.getString("provenance"), b.getJSONObject("details").let { d -> d.keys().asSequence().associateWith { k -> d.get(k).takeIf { it != JSONObject.NULL } } })
        } }
        Content(j.getLong("createdAtMs"), j.optString("inverterIdentity", "").takeIf { Regex("^[a-f0-9]{32}$").matches(it) },
            legacy.prefs, legacy.days, tags, bills)
    }.getOrNull()

    /** Seals [plain]. Returns the text file content. Refuses a short passphrase. */
    fun seal(plain: ByteArray, passphrase: CharArray, createdAtMs: Long): String {
        require(passphrase.size >= MIN_PASSPHRASE) { "Use a passphrase of at least $MIN_PASSPHRASE characters." }
        val salt = ByteArray(16).also(random::nextBytes); val iv = ByteArray(12).also(random::nextBytes)
        val meta = JSONObject().put("kdf", "PBKDF2-HMAC-SHA256").put("iter", ITERATIONS).put("salt", b64(salt)).put("iv", b64(iv))
            .put("cipher", "AES-256-GCM").put("createdAtMs", createdAtMs).toString()
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key(passphrase, salt, ITERATIONS), GCMParameterSpec(128, iv))
        c.updateAAD((HEADER + "\n" + meta).toByteArray(Charsets.UTF_8))
        return HEADER + "\n" + meta + "\n" + b64(c.doFinal(plain)) + "\n"
    }

    /** Opens a sealed package; null for a wrong passphrase, any change to the header or body, or anything that is not a package. */
    fun open(text: String, passphrase: CharArray): ByteArray? = runCatching {
        val lines = text.trim().lines()
        require(lines.size == 3 && lines[0] == HEADER)
        val meta = JSONObject(lines[1])
        require(meta.getString("kdf") == "PBKDF2-HMAC-SHA256" && meta.getString("cipher") == "AES-256-GCM")
        val iter = meta.getInt("iter").also { require(it in 100_000..5_000_000) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(passphrase, unb64(meta.getString("salt")), iter), GCMParameterSpec(128, unb64(meta.getString("iv"))))
        c.updateAAD((HEADER + "\n" + lines[1]).toByteArray(Charsets.UTF_8))
        c.doFinal(unb64(lines[2]))
    }.getOrNull()

    fun isPackage(text: String) = text.trimStart().startsWith(HEADER)

    /** Days keep their inverter tag only when the package was made for the inverter installed now; otherwise they are untagged. */
    fun restoredTags(c: Content, currentInverter: String?): Map<String, String> =
        if (currentInverter != null && c.inverterIdentity == currentInverter) c.dayTags.filterValues { it == currentInverter } else emptyMap()

    private fun b64(b: ByteArray) = Base64.getEncoder().encodeToString(b)
    private fun unb64(s: String) = Base64.getDecoder().decode(s)
}
