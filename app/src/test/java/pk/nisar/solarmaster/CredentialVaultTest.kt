package pk.nisar.solarmaster

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.io.File

/** M06: the phone vault, in the format the server's vault.js reads and writes. */
class CredentialVaultTest {
    private val vectorKey = "ABCD-EFGH-JKLM-NPQR-STUV-WXYZ-23"
    private fun vector(): String = listOf(File("../server/test/fixtures/vault-vector.json"), File("server/test/fixtures/vault-vector.json")).first { it.exists() }.readText()

    @Test fun theServerMadeVectorOpensOnThePhone() {
        val c = CredentialVault.Contents.of(CredentialVault.open(vector(), vectorKey.lowercase())!!)
        assertEquals("vector-inverter-key", c.inverterKey); assertEquals("vector-tuya-id", c.tuyaId); assertEquals("vector-tuya-key0", c.tuyaKey)
        assertNull(CredentialVault.open(vector(), ArchiveKeys.newRecoveryKey()))
    }

    @Test fun roundTripWrongKeyAndTampering() {
        val recovery = ArchiveKeys.newRecoveryKey(); val data = CredentialVault.newDataKey()
        val w = CredentialVault.wrap(data, recovery, iterations = 100_000)
        val c = CredentialVault.Contents("inverter-key-value-123", "tuya-id-value", "tuya-key-value00", "https://host:8443")
        val sealed = CredentialVault.seal(c.json(), data, w, 1)
        listOf("inverter-key-value-123", "tuya-id-value", "tuya-key-value00").forEach { assertFalse(sealed.contains(it)) }
        assertEquals(c, CredentialVault.Contents.of(CredentialVault.open(sealed, ArchiveKeys.format(recovery))!!))
        assertNull(CredentialVault.open(sealed, ArchiveKeys.newRecoveryKey()))
        val o = JSONObject(sealed); val b = java.util.Base64.getDecoder().decode(o.getString("data")); b[2] = (b[2] + 1).toByte()
        assertNull(CredentialVault.open(o.put("data", java.util.Base64.getEncoder().encodeToString(b)).toString(), recovery))
        // Re-sealing with the kept data key needs no recovery key and opens with the same one.
        val again = CredentialVault.seal(c.copy(inverterKey = "rotated-inverter-key-9").json(), data, w, 2)
        assertEquals("rotated-inverter-key-9", CredentialVault.Contents.of(CredentialVault.open(again, recovery)!!).inverterKey)
    }

    @Test fun aVaultNeverCarriesOrRestoresAuthorityCommandsOrApprovals() {
        val r = ArchiveKeys.newRecoveryKey(); val d = CredentialVault.newDataKey(); val w = CredentialVault.wrap(d, r, iterations = 100_000)
        for (f in listOf("authority", "deviceToken", "pendingCommands", "commissioning", "controller"))
            assertThrows(IllegalArgumentException::class.java) { CredentialVault.seal(JSONObject().put("v", 1).put(f, "x"), d, w, 1) }
        val extra = JSONObject().put("v", 1).put("inverterKey", "k-123456789").put("server", JSONObject().put("AUTHORITY_FILE", "/x").put("controllerId", "c"))
        assertEquals(CredentialVault.Contents("k-123456789", null, null, null), CredentialVault.Contents.of(extra))
        assertNull("plain-http server addresses are not restored", CredentialVault.Contents.of(JSONObject().put("serverUrl", "http://h")).serverUrl)
    }

    @Test fun aServerMadeVaultGivesThePhoneItsInverterAndBreakerCredentials() {
        val j = JSONObject().put("v", 1).put("source", "server").put("server", JSONObject().put("SOLAR_API_KEY", "srv-key-1234").put("TUYA_DEVICE_ID", "tid")
            .put("TUYA_LOCAL_KEY", "tkey").put("OPENAI_API_KEY", "never-on-phone").put("PUBLIC_URL", "https://h"))
        val c = CredentialVault.Contents.of(j)
        assertEquals(CredentialVault.Contents("srv-key-1234", "tid", "tkey", "https://h"), c)
        assertFalse("the AI key stays server-side", c.json().toString().contains("never-on-phone"))
    }
}
