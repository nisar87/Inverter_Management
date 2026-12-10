package pk.nisar.solarmaster.core

import org.json.JSONObject
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * M06: the optional credential recovery vault. Same format as the server's `vault.js`, so a vault written by the phone restores the
 * server and the other way round (fixed vector shared by both test suites).
 *
 * A random data key encrypts the contents (AES-256-GCM); the data key is wrapped under a key derived (PBKDF2-SHA256) from the VAULT
 * recovery key — 26 characters shown once, different from the archive recovery key, never uploaded and never stored with the vault.
 * The phone keeps only the data key (encrypted storage) so it can refresh the vault when credentials change.
 *
 * Contents are credentials and connection settings only: inverter key, breaker id/key, server address. Never the device credential,
 * authority, controller generation, pending commands or commissioning approvals — [seal] refuses them and [Contents.of] ignores them —
 * so a restore never restores who controls the installation or any approval to switch equipment.
 */
object CredentialVault {
    private val random = SecureRandom()
    const val ITERATIONS = 210_000
    private val AAD_KEY = "solar-master-vault|key|v1".toByteArray()
    private val AAD_DATA = "solar-master-vault|data|v1".toByteArray()
    private val NEVER = listOf("authority", "deviceToken", "device_token", "pendingCommands", "commands", "commissioning", "controller", "AUTHORITY_FILE")

    data class Contents(val inverterKey: String?, val tuyaId: String?, val tuyaKey: String?, val serverUrl: String?) {
        fun json(): JSONObject = JSONObject().put("v", 1).put("source", "phone").apply {
            inverterKey?.let { put("inverterKey", it) }
            if (tuyaId != null && tuyaKey != null) put("tuya", JSONObject().put("id", tuyaId).put("key", tuyaKey))
            serverUrl?.let { put("serverUrl", it) }
        }
        val empty get() = inverterKey == null && tuyaId == null && serverUrl == null
        companion object {
            /** Only the allowlisted fields; a server-made vault contributes its inverter and breaker credentials. */
            fun of(j: JSONObject): Contents {
                val server = j.optJSONObject("server")
                fun s(o: JSONObject?, k: String) = o?.optString(k)?.takeIf { it.isNotBlank() }
                val tuya = j.optJSONObject("tuya")
                return Contents(s(j, "inverterKey") ?: s(server, "SOLAR_API_KEY"),
                    s(tuya, "id") ?: s(server, "TUYA_DEVICE_ID")?.takeIf { s(server, "TUYA_LOCAL_KEY") != null },
                    s(tuya, "key") ?: s(server, "TUYA_LOCAL_KEY")?.takeIf { s(server, "TUYA_DEVICE_ID") != null },
                    s(j, "serverUrl")?.takeIf { it.startsWith("https://") } ?: s(server, "PUBLIC_URL")?.takeIf { it.startsWith("https://") })
            }
        }
    }

    fun newDataKey(): ByteArray = ByteArray(32).also(random::nextBytes)

    private fun kek(recovery: String, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(recovery.toCharArray(), salt, iterations, 256)
        try { return SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded, "AES") } finally { spec.clearPassword() }
    }
    private fun gcm(mode: Int, key: ByteArray, nonce: ByteArray, aad: ByteArray, data: ByteArray): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding").run { init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce)); updateAAD(aad); doFinal(data) }

    /** The data key wrapped for a recovery key (done once, when the owner turns the vault on). */
    data class Wrap(val salt: String, val keyNonce: String, val wrappedKey: String, val iterations: Int)
    fun wrap(dataKey: ByteArray, recovery: String, iterations: Int = ITERATIONS): Wrap {
        val r = ArchiveKeys.normalize(recovery) ?: error("invalid recovery key")
        val salt = ByteArray(16).also(random::nextBytes); val nonce = ByteArray(12).also(random::nextBytes)
        val k = kek(r, salt, iterations).encoded
        val e = Base64.getEncoder()
        return Wrap(e.encodeToString(salt), e.encodeToString(nonce), e.encodeToString(gcm(Cipher.ENCRYPT_MODE, k, nonce, AAD_KEY, dataKey)), iterations).also { k.fill(0) }
    }

    fun seal(c: JSONObject, dataKey: ByteArray, w: Wrap, now: Long): String {
        val text = c.toString()
        NEVER.forEach { require(!text.contains("\"$it\"")) { "a vault never carries $it" } }
        val nonce = ByteArray(12).also(random::nextBytes)
        val e = Base64.getEncoder()
        return JSONObject().put("v", 1).put("kind", "solar-master-vault").put("created", now).put("kdf", "PBKDF2-SHA256").put("iter", w.iterations)
            .put("salt", w.salt).put("keyNonce", w.keyNonce).put("wrappedKey", w.wrappedKey)
            .put("nonce", e.encodeToString(nonce)).put("data", e.encodeToString(gcm(Cipher.ENCRYPT_MODE, dataKey, nonce, AAD_DATA, text.toByteArray()))).toString()
    }

    /** The contents, or null for a wrong recovery key, another format or an altered vault. */
    fun open(text: String, recovery: String): JSONObject? = runCatching {
        val r = ArchiveKeys.normalize(recovery) ?: return null
        val v = JSONObject(text)
        require(v.getInt("v") == 1 && v.getString("kind") == "solar-master-vault")
        val iter = v.getInt("iter").also { require(it in 100_000..5_000_000) }
        val d = Base64.getDecoder()
        val k = kek(r, d.decode(v.getString("salt")), iter).encoded
        val dataKey = gcm(Cipher.DECRYPT_MODE, k, d.decode(v.getString("keyNonce")), AAD_KEY, d.decode(v.getString("wrappedKey"))).also { k.fill(0); require(it.size == 32) }
        JSONObject(String(gcm(Cipher.DECRYPT_MODE, dataKey, d.decode(v.getString("nonce")), AAD_DATA, d.decode(v.getString("data")))))
    }.getOrNull()
}
