package pk.nisar.solarmaster.core

import java.io.InputStream

/** FINAL-03: reads at most [limit] bytes while streaming; returns null as soon as the stream proves larger. */
object BoundedRead {
    fun bytes(input: InputStream, limit: Long): ByteArray? {
        val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(64 * 1024); var total = 0L
        while (true) {
            val n = input.read(buf); if (n < 0) break
            total += n; if (total > limit) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
    fun text(input: InputStream, limit: Long): String? = bytes(input, limit)?.toString(Charsets.UTF_8)
}
