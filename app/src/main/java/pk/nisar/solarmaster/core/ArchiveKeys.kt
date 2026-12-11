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
 * LAI-09: keys for automatic encrypted archives that remain recoverable after the phone is lost.
 *
 * A random 256-bit archive key encrypts every archive chunk. It is kept on the phone in encrypted storage for automatic backups,
 * and it is also WRAPPED (AES-256-GCM) under a key derived from the owner's recovery key — 26 random base-32 characters shown
 * once, to write down. The wrapped key travels in the archive's keyring, so a new phone needs only the archive and the recovery
 * key. Neither the recovery key nor the plain archive key is ever uploaded. Pure; the caller stores the results.
 */
object ArchiveKeys {
    private val random = SecureRandom()
    private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"     // no 0/O, 1/I
    const val RECOVERY_CHARS = 26                                       // 130 bits
    const val ITERATIONS = 210_000

    data class Keyring(val keyId: String, val wrapped: String, val salt: String, val nonce: String, val iterations: Int) {
        fun json(): JSONObject = JSONObject().put("schema", 1).put("keyId", keyId).put("wrapped", wrapped).put("salt", salt).put("nonce", nonce).put("iter", iterations)
        companion object {
            fun of(j: JSONObject): Keyring? = runCatching {
                require(j.getInt("schema") == 1)
                Keyring(j.getString("keyId").also { require(it.matches(Regex("[0-9a-f]{32}"))) }, j.getString("wrapped"), j.getString("salt"), j.getString("nonce"),
                    j.getInt("iter").also { require(it in 100_000..5_000_000) })
            }.getOrNull()
        }
    }

    fun newArchiveKey(): ByteArray = ByteArray(32).also(random::nextBytes)
    fun keyId(key: ByteArray): String = java.security.MessageDigest.getInstance("SHA-256").digest(("archive-key|").toByteArray() + key).take(16).joinToString("") { "%02x".format(it) }

    fun newRecoveryKey(): String = (1..RECOVERY_CHARS).map { ALPHABET[random.nextInt(ALPHABET.length)] }.joinToString("")
    /** As shown to the owner: groups of four. Input is accepted with any spacing, hyphens or case. */
    fun format(recovery: String) = recovery.chunked(4).joinToString("-")
    fun normalize(input: String): String? = input.uppercase().filter { it.isLetterOrDigit() }.takeIf { it.length == RECOVERY_CHARS && it.all { c -> c in ALPHABET } }

    private fun kek(recovery: String, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(recovery.toCharArray(), salt, iterations, 256)
        try { return SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded, "AES") } finally { spec.clearPassword() }
    }

    fun wrap(archiveKey: ByteArray, recovery: String, iterations: Int = ITERATIONS): Keyring {
        val r = normalize(recovery) ?: error("invalid recovery key")
        val salt = ByteArray(16).also(random::nextBytes); val nonce = ByteArray(12).also(random::nextBytes)
        val id = keyId(archiveKey)
        val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE, kek(r, salt, iterations), GCMParameterSpec(128, nonce)); c.updateAAD("solar-master-keyring|$id".toByteArray())
        val e = Base64.getEncoder()
        return Keyring(id, e.encodeToString(c.doFinal(archiveKey)), e.encodeToString(salt), e.encodeToString(nonce), iterations)
    }

    /** The archive key, or null for a wrong recovery key or a changed keyring. */
    fun unwrap(k: Keyring, recovery: String): ByteArray? = runCatching {
        val r = normalize(recovery) ?: return null
        val d = Base64.getDecoder()
        val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.DECRYPT_MODE, kek(r, d.decode(k.salt), k.iterations), GCMParameterSpec(128, d.decode(k.nonce)))
        c.updateAAD("solar-master-keyring|${k.keyId}".toByteArray())
        c.doFinal(d.decode(k.wrapped)).takeIf { it.size == 32 && keyId(it) == k.keyId }
    }.getOrNull()
}
