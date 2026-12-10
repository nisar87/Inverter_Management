package pk.nisar.solarmaster

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.io.BufferedReader
import java.io.StringReader
import java.io.StringWriter

/** LAI-09: archive keys recoverable with the owner's recovery key only; archives sealed with them open on another phone. */
class ArchiveKeysTest {
    @Test fun theArchiveKeyIsRecoveredOnlyWithTheRecoveryKey() {
        val key = ArchiveKeys.newArchiveKey(); val rec = ArchiveKeys.newRecoveryKey()
        val ring = ArchiveKeys.wrap(key, rec, 100_000)
        assertArrayEquals(key, ArchiveKeys.unwrap(ring, ArchiveKeys.format(rec).lowercase()))
        assertNull(ArchiveKeys.unwrap(ring, ArchiveKeys.newRecoveryKey()))
        assertNull("a changed keyring is refused", ArchiveKeys.unwrap(ring.copy(keyId = "0".repeat(32)), rec))
        assertEquals(ring, ArchiveKeys.Keyring.of(JSONObject(ring.json().toString())))
        assertFalse("the plain key never appears in the keyring", ring.json().toString().contains(java.util.Base64.getEncoder().encodeToString(key)))
        assertNull(ArchiveKeys.normalize("too-short")); assertEquals(26, rec.length); assertTrue(rec.none { it in "01IO" })
    }

    @Test fun anArchiveSealedWithTheKeyOpensWithItAndNothingElse() {
        val key = ArchiveKeys.newArchiveKey(); val id = ArchiveKeys.keyId(key)
        val sw = StringWriter()
        RecoveryStream.RecordWriter(RecoveryStream.SealOutput.withKey(sw, key, id, 1L)).use { w -> w.write("manifest", JSONObject()); repeat(5) { w.write("row", JSONObject().put("i", it)) } }
        var n = 0
        RecoveryStream.RecordReader(RecoveryStream.OpenInput(BufferedReader(StringReader(sw.toString())), null) { if (it == id) key else null }).forEach { t, _ -> if (t == "row") n++ }
        assertEquals(5, n)
        assertTrue(runCatching { RecoveryStream.RecordReader(RecoveryStream.OpenInput(BufferedReader(StringReader(sw.toString())), null) { ArchiveKeys.newArchiveKey() }).forEach { _, _ -> } }.isFailure)
        assertTrue(runCatching { RecoveryStream.RecordReader(RecoveryStream.OpenInput(BufferedReader(StringReader(sw.toString())), "a passphrase only".toCharArray())).forEach { _, _ -> } }.isFailure)
    }
}
