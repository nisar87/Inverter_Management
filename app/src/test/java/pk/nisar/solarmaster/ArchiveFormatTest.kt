package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*

/** LAI-FINAL-04: the restore plan follows the chain from the newest manifest present; damage and ambiguity refuse, never guess. */
class ArchiveFormatTest {
    private val key = ByteArray(32) { it.toByte() }
    private fun m(seq: Int, kind: String, prev: String?, tag: String = "") = ArchiveManifest("a", seq, seq * 1000L, seq * 1000L,
        listOf(ArchiveFileEntry("$kind-$seq$tag.sma", "sha$seq$tag", 10, kind)), prev).let { it to ArchiveFormat.seal(it, key) }
    private fun d(p: Pair<ArchiveManifest, String>) = ArchiveFormat.sha256(p.second.toByteArray())

    @Test fun theChainFromTheNewestSnapshotIsRestoredInOrder() {
        val a = m(1, "snapshot", null); val b = m(2, "delta", d(a)); val c = m(3, "delta", d(b))
        assertEquals(listOf("snapshot-1.sma", "delta-2.sma", "delta-3.sma"), ArchiveFormat.restorePlan(listOf(c, a, b))!!.map { it.name })
        val s4 = m(4, "snapshot", d(c)); val d5 = m(5, "delta", d(s4))
        assertEquals("only from the newest snapshot", listOf("snapshot-4.sma", "delta-5.sma"), ArchiveFormat.restorePlan(listOf(a, b, c, s4, d5))!!.map { it.name })
    }

    @Test fun aMissingOrDamagedNewestRecordRefusesInsteadOfRestoringAnOlderState() {
        val a = m(1, "snapshot", null); val b = m(2, "delta", d(a))
        assertNull("manifest 3 exists but could not be verified", ArchiveFormat.restorePlan(listOf(a, b), highestNamedSeq = 3))
        assertNull("a gap", ArchiveFormat.restorePlan(listOf(a, m(3, "delta", "x"))))
        assertNull("a substituted predecessor", ArchiveFormat.restorePlan(listOf(a, m(2, "delta", "not-the-digest"))))
        // A damaged record before the newest snapshot does not matter.
        val s3 = m(3, "snapshot", null)
        assertEquals(listOf("snapshot-3.sma"), ArchiveFormat.restorePlan(listOf(a, s3), highestNamedSeq = 3)!!.map { it.name })
    }

    @Test fun twoWritersAreResolvedByTheChainOrRefused() {
        val a = m(1, "snapshot", null); val b1 = m(2, "delta", d(a), "x"); val b2 = m(2, "delta", d(a), "y")
        assertNull("two different records at the top cannot be chosen between", ArchiveFormat.restorePlan(listOf(a, b1, b2)))
        val c = m(3, "delta", d(b2))
        assertEquals("the successor names which one is real", listOf("snapshot-1.sma", "delta-2y.sma", "delta-3.sma"), ArchiveFormat.restorePlan(listOf(a, b1, b2, c))!!.map { it.name })
        assertEquals("an identical duplicate is one record", 2, ArchiveFormat.restorePlan(listOf(a, b1, b1))!!.size)
    }

    @Test fun manifestsAreAuthenticatedAndUploadsSendBoundedSlices() {
        val (mm, text) = m(1, "snapshot", null)
        assertEquals(mm, ArchiveFormat.open(text, key))
        assertNull(ArchiveFormat.open(text, ByteArray(32)))
        assertNull(ArchiveFormat.open(text.replace("snapshot-1", "snapshot-9"), key))
        assertEquals(7, ArchiveFormat.manifestSeq("manifest-000007.json")); assertNull(ArchiveFormat.manifestSeq("manifest-7.json"))
        val big = ByteArray(3 * ArchiveFormat.CHUNK + 17) { (it * 31).toByte() }
        val src = BytesSource(big)
        assertArrayEquals(big.copyOfRange(ArchiveFormat.CHUNK, 2 * ArchiveFormat.CHUNK), src.read(ArchiveFormat.CHUNK.toLong(), ArchiveFormat.CHUNK))
        val h = HashingOutputStream(null).apply { write(big) }
        assertEquals(ArchiveFormat.sha256(big), h.sha256()); assertEquals(ArchiveFormat.md5(big), h.md5())
        assertThrows(BoundedBuffer.TooLarge::class.java) { BoundedBuffer(10).write(ByteArray(11)) }
    }
}
