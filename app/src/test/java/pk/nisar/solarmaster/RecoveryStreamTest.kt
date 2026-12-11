package pk.nisar.solarmaster

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.RecoveryStream
import java.io.*

/** FINAL-03: the streamed recovery format detects every kind of damage and never yields a partial package. */
class RecoveryStreamTest {
    private val pass = "correct horse battery".toCharArray()

    private fun make(rows: Int, pad: Int = 0): String {
        val sw = StringWriter()
        RecoveryStream.RecordWriter(RecoveryStream.SealOutput(sw, pass, 1L, 100_000)).use { w ->
            w.write("manifest", JSONObject().put("format", 3))
            repeat(rows) { w.write("row", JSONObject().put("table", "telemetry").put("i", it).put("pad", "x".repeat(pad))) }
        }
        return sw.toString()
    }
    private fun read(text: String, p: CharArray = pass): Pair<Map<String, Long>, Int> {
        var n = 0
        val counts = RecoveryStream.RecordReader(RecoveryStream.OpenInput(BufferedReader(StringReader(text)), p)).forEach { t, j -> if (t == "row") { assertEquals(n, j.getInt("i")); n++ } }
        return counts to n
    }
    private fun fails(text: String, p: CharArray = pass) = assertTrue(runCatching { read(text, p) }.isFailure)

    @Test fun roundTripsSmallAndMultiChunkPackages() {
        assertEquals(mapOf("row" to 3L) to 3, read(make(3)))
        val big = make(4000, 400)                              // well over several 256 KB chunks before compression of random-free padding
        assertEquals(4000, read(big).second)
        val many = StringWriter().also { sw -> RecoveryStream.RecordWriter(RecoveryStream.SealOutput(sw, pass, 1L, 100_000)).use { w ->
            w.write("manifest", JSONObject()); repeat(6000) { w.write("row", JSONObject().put("i", it).put("r", (1..8).joinToString("") { java.util.UUID.randomUUID().toString() })) } } }.toString()
        assertTrue("several encrypted chunks", many.lines().size > 4)
        assertEquals(6000, read(many).second)
    }

    @Test fun aWrongPassphraseIsRefused() = fails(make(3), "another passphrase".toCharArray())

    @Test fun anyChangedByteIsRefused() {
        val t = make(50).lines().toMutableList()
        val body = t[2].toCharArray(); body[10] = if (body[10] == 'A') 'B' else 'A'; t[2] = String(body)
        fails(t.joinToString("\n"))
        fails(make(50).replace("\"iter\":100000", "\"iter\":100001"))
    }

    @Test fun truncationReorderingAndRepetitionAreRefused() {
        val sw = StringWriter()
        RecoveryStream.RecordWriter(RecoveryStream.SealOutput(sw, pass, 1L, 100_000)).use { w ->
            w.write("manifest", JSONObject()); repeat(6000) { w.write("row", JSONObject().put("i", it).put("r", (1..8).joinToString("") { java.util.UUID.randomUUID().toString() })) } }
        val lines = sw.toString().trimEnd().lines()
        assertTrue(lines.size >= 5)
        fails(lines.dropLast(1).joinToString("\n"))                                       // final chunk missing
        fails((lines.take(2) + lines[3] + lines[2] + lines.drop(4)).joinToString("\n"))   // reordered
        fails((lines.take(3) + lines[2] + lines.drop(3)).joinToString("\n"))              // repeated
        fails((lines + lines.last()).joinToString("\n"))                                  // data after the end
    }

    @Test fun anOverlongLineIsRefusedWithoutReadingItWhole() {
        val r = BufferedReader(StringReader("x".repeat(10_000)))
        assertTrue(runCatching { RecoveryStream.readBounded(r, 100) }.isFailure)
    }

    @Test fun aShortPassphraseIsRefused() {
        assertTrue(runCatching { RecoveryStream.SealOutput(StringWriter(), "short".toCharArray(), 1L) }.isFailure)
    }
}
