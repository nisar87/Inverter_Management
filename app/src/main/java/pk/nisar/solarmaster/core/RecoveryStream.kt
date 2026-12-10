package pk.nisar.solarmaster.core

import org.json.JSONObject
import java.io.*
import java.security.SecureRandom
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * FINAL-03: the comprehensive recovery package (format 3), streamed so a year of minute telemetry never has to sit in memory.
 *
 * File: a header line, an authenticated metadata line, then one base64 line per encrypted chunk. Each chunk is AES-256-GCM with a
 * nonce of a random 8-byte prefix and the chunk counter, and its associated data binds the header, the metadata, the chunk index and
 * whether it is the last chunk. A wrong passphrase, any changed byte, reordered, repeated or missing chunks, and truncation (no final
 * chunk) are all detected. The key comes from the owner's passphrase (PBKDF2-HMAC-SHA256, 210 000 iterations, random salt).
 *
 * Plain content: gzip of one JSON record per line — a manifest first, the sections, and an end record carrying the counts, so a
 * package cut short or edited before sealing is refused rather than half-applied.
 */
object RecoveryStream {
    const val HEADER = "SOLARMASTER-RECOVERY 3"
    const val CHUNK = 256 * 1024
    const val MAX_LINE = 8 * 1024 * 1024
    private val random = SecureRandom()

    private fun key(passphrase: CharArray, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(passphrase, salt, iterations, 256)
        try { return SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded, "AES") } finally { spec.clearPassword() }
    }
    private fun nonce(prefix: ByteArray, i: Long) = prefix + byteArrayOf((i ushr 24).toByte(), (i ushr 16).toByte(), (i ushr 8).toByte(), i.toByte())
    private fun aad(head: String, i: Long, last: Boolean) = (head + "\n" + i + "\n" + (if (last) "L" else "C")).toByteArray(Charsets.UTF_8)

    fun isPackage(firstLine: String) = firstLine.trim() == HEADER

    /**
     * Encrypting writer: plaintext written here comes out as sealed chunk lines on [out]. Close it to write the final chunk.
     * Two ways to key it: the owner's passphrase (portable recovery file), or a random archive key identified by [keyId] (LAI-09:
     * automatic archives; the key itself is wrapped by the owner's recovery key in the archive keyring, see [ArchiveKeys]).
     */
    class SealOutput private constructor(private val out: Writer, private val k: SecretKeySpec, metaJson: String) : OutputStream() {
        private val prefix = ByteArray(8).also(random::nextBytes)
        private val head: String = HEADER + "\n" + JSONObject(metaJson).put("nonce", b64(prefix)).toString()
        private val buf = ByteArrayOutputStream(CHUNK)
        private var index = 0L
        private var closed = false
        init { out.write(head); out.write("\n") }

        companion object {
            /** Keyed by the owner's passphrase (portable recovery file). */
            operator fun invoke(out: Writer, passphrase: CharArray, createdAtMs: Long, iterations: Int = RecoveryPackage.ITERATIONS): SealOutput {
                require(passphrase.size >= RecoveryPackage.MIN_PASSPHRASE) { "Use a passphrase of at least ${RecoveryPackage.MIN_PASSPHRASE} characters." }
                val salt = ByteArray(16).also(random::nextBytes)
                return SealOutput(out, key(passphrase, salt, iterations), JSONObject().put("kdf", "PBKDF2-HMAC-SHA256").put("iter", iterations).put("salt", b64(salt))
                    .put("cipher", "AES-256-GCM-CHUNKED").put("chunk", CHUNK).put("createdAtMs", createdAtMs).toString())
            }
            /** Keyed by a random 32-byte archive key; [keyId] names it in the keyring. */
            fun withKey(out: Writer, key: ByteArray, keyId: String, createdAtMs: Long): SealOutput {
                require(key.size == 32 && keyId.matches(Regex("[0-9a-f]{16,64}")))
                return SealOutput(out, SecretKeySpec(key, "AES"), JSONObject().put("kdf", "ARCHIVE-KEY").put("keyId", keyId).put("cipher", "AES-256-GCM-CHUNKED")
                    .put("chunk", CHUNK).put("createdAtMs", createdAtMs).toString())
            }
        }
        private fun emit(last: Boolean) {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, k, GCMParameterSpec(128, nonce(prefix, index)))
            c.updateAAD(aad(head, index, last))
            out.write(b64(c.doFinal(buf.toByteArray()))); out.write("\n")
            buf.reset(); index++
        }
        override fun write(b: Int) { check(!closed); buf.write(b); if (buf.size() >= CHUNK) emit(false) }
        override fun write(b: ByteArray, off: Int, len: Int) {
            check(!closed); var o = off; var n = len
            while (n > 0) { val take = minOf(n, CHUNK - buf.size()); buf.write(b, o, take); o += take; n -= take; if (buf.size() >= CHUNK) emit(false) }
        }
        override fun close() { if (closed) return; closed = true; emit(true); out.flush() }
    }

    /**
     * Decrypting reader over sealed lines. Throws [IOException] for a wrong passphrase, tampering, reordering or truncation; the
     * last bytes are only released once the final chunk has authenticated, so nothing from a cut package is ever accepted silently.
     */
    class OpenInput(private val lines: BufferedReader, passphrase: CharArray?, archiveKey: ((String) -> ByteArray?)? = null) : InputStream() {
        private val head: String
        private val prefix: ByteArray
        private val k: SecretKeySpec
        private var index = 0L
        private var current = ByteArray(0); private var pos = 0
        private var done = false
        init {
            val h = readBounded(lines, 64) ?: throw IOException("empty")
            if (h != HEADER) throw IOException("not a package")
            val metaLine = readBounded(lines, 4096) ?: throw IOException("no metadata")
            val meta = runCatching { JSONObject(metaLine) }.getOrElse { throw IOException("metadata") }
            if (meta.optString("cipher") != "AES-256-GCM-CHUNKED" || meta.optInt("chunk") != CHUNK) throw IOException("format")
            head = HEADER + "\n" + metaLine
            prefix = unb64(meta.getString("nonce")).also { if (it.size != 8) throw IOException("nonce") }
            k = when (meta.optString("kdf")) {
                "PBKDF2-HMAC-SHA256" -> {
                    val iter = meta.optInt("iter").takeIf { it in 100_000..5_000_000 } ?: throw IOException("iterations")
                    key(passphrase ?: throw IOException("wrong passphrase or damaged"), unb64(meta.getString("salt")), iter)
                }
                "ARCHIVE-KEY" -> SecretKeySpec(archiveKey?.invoke(meta.optString("keyId"))?.takeIf { it.size == 32 } ?: throw IOException("wrong passphrase or damaged: archive key unavailable"), "AES")
                else -> throw IOException("format")
            }
        }
        private fun next(): Boolean {
            if (done) return false
            val line = readBounded(lines, CHUNK * 2) ?: throw IOException("truncated")
            val bytes = runCatching { unb64(line) }.getOrElse { throw IOException("damaged") }
            // Try as a continuation chunk first, then as the final one; anything else fails authentication.
            for (last in listOf(false, true)) {
                val c = Cipher.getInstance("AES/GCM/NoPadding")
                c.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, nonce(prefix, index)))
                c.updateAAD(aad(head, index, last))
                val plain = runCatching { c.doFinal(bytes) }.getOrNull() ?: continue
                index++; current = plain; pos = 0
                if (last) { done = true; if (readBounded(lines, 16)?.isNotEmpty() == true) throw IOException("data after the end") }
                return true
            }
            throw IOException(if (index == 0L) "wrong passphrase or damaged" else "damaged")
        }
        override fun read(): Int { while (pos >= current.size) if (!next()) return -1; return current[pos++].toInt() and 0xff }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (pos >= current.size) if (!next()) return -1
            val n = minOf(len, current.size - pos); System.arraycopy(current, pos, b, off, n); pos += n; return n
        }
    }

    /** Record writer: gzip + one JSON object per line. */
    class RecordWriter(sealed: OutputStream) : Closeable {
        private val gz = GZIPOutputStream(sealed, 64 * 1024)
        private val w = BufferedWriter(OutputStreamWriter(gz, Charsets.UTF_8), 64 * 1024)
        val counts = LinkedHashMap<String, Long>()
        fun write(type: String, j: JSONObject) {
            val line = j.put("t", type).toString()
            require(line.length <= MAX_LINE) { "record too large" }
            w.write(line); w.write("\n"); if (type != "manifest") counts[type] = (counts[type] ?: 0) + 1
        }
        override fun close() {
            w.write(JSONObject().put("t", "end").put("counts", JSONObject(counts as Map<*, *>)).toString()); w.write("\n")
            w.close()
        }
    }

    /** Record reader with bounded lines; [forEach] fails unless the end record's counts match what was read. */
    class RecordReader(opened: InputStream) {
        private val r = BufferedReader(InputStreamReader(GZIPInputStream(opened, 64 * 1024), Charsets.UTF_8), 64 * 1024)
        fun forEach(f: (String, JSONObject) -> Unit): Map<String, Long> {
            val seen = LinkedHashMap<String, Long>()
            var manifest = false
            while (true) {
                val line = readBounded(r, MAX_LINE) ?: throw IOException("no end record")
                val j = runCatching { JSONObject(line) }.getOrElse { throw IOException("damaged record") }
                val t = j.optString("t")
                if (!manifest) { if (t != "manifest") throw IOException("no manifest"); manifest = true; f(t, j); continue }
                if (t == "end") {
                    val c = j.getJSONObject("counts"); val declared = c.keys().asSequence().associateWith { c.getLong(it) }
                    if (declared != seen) throw IOException("counts differ")
                    if (readBounded(r, 16) != null) throw IOException("data after the end")
                    return seen
                }
                if (t == "manifest") throw IOException("second manifest")
                seen[t] = (seen[t] ?: 0) + 1
                f(t, j)
            }
        }
    }

    /** readLine with a hard limit, so a hostile file cannot exhaust memory with one endless line. */
    fun readBounded(r: BufferedReader, max: Int): String? {
        val sb = StringBuilder()
        while (true) {
            val c = r.read()
            if (c == -1) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString()
            if (c != '\r'.code) { sb.append(c.toChar()); if (sb.length > max) throw IOException("line too long") }
        }
    }

    private fun b64(b: ByteArray) = Base64.getEncoder().encodeToString(b)
    private fun unb64(s: String) = Base64.getDecoder().decode(s)
}
