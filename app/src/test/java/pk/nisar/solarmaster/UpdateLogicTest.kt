package pk.nisar.solarmaster

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import pk.nisar.solarmaster.data.UpdateLogic

class UpdateLogicTest {
    @Test fun parsesBuildNumberFromTag() {
        assertEquals(17, UpdateLogic.parseBuild("v1.0.17"))
        assertEquals(3, UpdateLogic.parseBuild(" 1.0.3 "))
        assertNull(UpdateLogic.parseBuild("latest"))
    }

    @Test fun newerMeansHigherBuild() {
        assertTrue(UpdateLogic.isNewer(18, 17))
        assertFalse(UpdateLogic.isNewer(17, 17))
        assertFalse(UpdateLogic.isNewer(16, 17))
    }

    @Test fun readsChecksumFromReleaseNotes() {
        val sha = "a".repeat(64)
        assertEquals(sha, UpdateLogic.parseSha("Solar Master 1.0.5\nsha256: $sha\n"))
        assertEquals(sha, UpdateLogic.parseSha("SHA256: ${sha.uppercase()}"))
        assertNull(UpdateLogic.parseSha("no checksum here"))
    }

    @Test fun sha256OfKnownText() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", UpdateLogic.sha256("abc".toByteArray()))
    }
}
