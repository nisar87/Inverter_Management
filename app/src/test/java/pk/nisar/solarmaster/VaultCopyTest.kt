package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.io.File

/** Audit item 3: the controller keeps the server's vault in Drive; only newer vaults of its own installation, never half-written. */
class VaultCopyTest {
    private val inst = "inst-" + "a".repeat(32)
    private fun v(seq: Long, installation: String = inst, pad: String = "") =
        """{"v":2,"kind":"solar-master-vault","installation":"$installation","seq":$seq,"created":1,"data":"$pad"}"""
    private fun copies(d: MemDrive) = d.files.values.filter { it.name.endsWith(".smv") }.map { it.name }.sorted()

    @Test fun theServerMadeVectorIsRecognised() {
        val text = listOf(File("../server/test/fixtures/vault-vector.json"), File("server/test/fixtures/vault-vector.json")).first { it.exists() }.readText()
        assertEquals(VaultCopy.Outline(inst, 1_765_400_000), VaultCopy.outline(text))
        assertNull(VaultCopy.outline("""{"v":1,"kind":"solar-master-vault"}"""))
        assertNull(VaultCopy.outline(v(1, installation = "anything")))
    }

    @Test fun onlyANewerVaultOfThisInstallationIsStored() {
        val d = MemDrive()
        assertEquals(VaultCopy.Result.Stored, VaultCopy.store(d, inst, v(100)))
        assertEquals(VaultCopy.Result.AlreadyStored, VaultCopy.store(d, inst, v(100)))
        assertTrue(VaultCopy.store(d, inst, v(99)) is VaultCopy.Result.Refused)                     // a stale controller
        assertTrue(VaultCopy.store(d, inst, v(100, pad = "different")) is VaultCopy.Result.Refused)  // same number, other content
        assertTrue(VaultCopy.store(d, inst, v(200, installation = "inst-" + "b".repeat(32))) is VaultCopy.Result.Refused)
        assertTrue("no authenticated installation, nothing stored", VaultCopy.store(d, "standalone", v(300)) is VaultCopy.Result.Refused)
        assertEquals(listOf(VaultCopy.fileName(100)), copies(d))
    }

    @Test fun anInterruptedUploadLeavesTheOldVaultAndTheNewestFewAreKept() {
        val d = MemDrive()
        VaultCopy.store(d, inst, v(100), sleep = {})
        d.offline = 1000
        assertThrows(DriveTransient::class.java) { VaultCopy.store(d, inst, v(101), sleep = {}) }
        d.offline = 0
        assertEquals("the old vault is untouched", listOf(VaultCopy.fileName(100)), copies(d))
        for (s in 101L..105L) assertEquals(VaultCopy.Result.Stored, VaultCopy.store(d, inst, v(s), sleep = {}))
        assertEquals((103L..105L).map { VaultCopy.fileName(it) }, copies(d))
    }
}
