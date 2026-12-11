package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.TlsAnchor
import pk.nisar.solarmaster.core.TlsAnchorPolicy

/** Audit item 3: pairing with a rebuilt host of the SAME installation keeps the installation and retires the lost host's keys. */
class TlsAnchorPolicyTest {
    private val inst = "a".repeat(32)
    private fun anchor(pin: String, installation: String = inst, seq: Long = 0, next: String? = null, retired: List<String> = emptyList()) =
        TlsAnchor("https://host:8443", pin, installation, nextPin = next, nextNotBefore = next?.let { 1L }, seq = seq, retired = retired)

    @Test fun aRebuiltHostOfTheSameInstallationRetiresTheOldKeys() {
        val old = anchor("OLDPIN", seq = 3, next = "NEXTPIN", retired = listOf("OLDER"))
        val fresh = TlsAnchorPolicy.onPairing(old, anchor("NEWPIN"))
        assertEquals(inst, fresh.installation); assertEquals("NEWPIN", fresh.pin); assertEquals(0L, fresh.seq)
        assertEquals(listOf("OLDER", "OLDPIN", "NEXTPIN"), fresh.retired)
        assertFalse("the new key is never retired", "NEWPIN" in fresh.retired)
    }

    @Test fun otherCasesAreLeftAlone() {
        assertEquals(anchor("P"), TlsAnchorPolicy.onPairing(null, anchor("P")))
        assertEquals("pairing again with the same host changes nothing", anchor("P"), TlsAnchorPolicy.onPairing(anchor("P", seq = 2), anchor("P")))
        assertEquals("another installation keeps nothing of this one", emptyList<String>(),
            TlsAnchorPolicy.onPairing(anchor("P", installation = "b".repeat(32)), anchor("Q")).retired)
    }
}
