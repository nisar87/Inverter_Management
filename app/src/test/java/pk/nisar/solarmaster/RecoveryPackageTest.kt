package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.RecoveryPackage
import pk.nisar.solarmaster.data.DayUsage

/** GAP-15 / AUD-12: the encrypted recovery package. */
class RecoveryPackageTest {
    private val eq = "a".repeat(32)
    private val content = RecoveryPackage.Content(1_800_000_000_000L, eq,
        mapOf("meter_name_0" to "Upstairs", "limit" to 170f, "api_key" to "SECRET-KEY", "device_token" to "SECRET-TOKEN"),
        listOf(DayUsage("2026-12-01", 12.5, 1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 7.0)), mapOf("2026-12-01" to eq),
        listOf(RecoveryPackage.Bill(0, 1, 1L, "confirmed_entry", mapOf("readingDate" to "2026-12-01", "units" to 412, "amount" to 1825050))))
    private val phrase = "correct horse battery".toCharArray()

    @Test fun aSealedPackageOpensOnlyWithItsPassphraseAndRoundTripsWithoutSecrets() {
        val file = RecoveryPackage.seal(RecoveryPackage.encode(content), phrase, content.createdAtMs)
        assertTrue(RecoveryPackage.isPackage(file))
        assertFalse("never contains a secret", file.contains("SECRET") || String(RecoveryPackage.encode(content)).contains("SECRET"))
        val back = RecoveryPackage.decode(RecoveryPackage.open(file, phrase)!!)!!
        assertEquals("Upstairs", back.prefs["meter_name_0"]); assertNull(back.prefs["api_key"]); assertNull(back.prefs["device_token"])
        assertEquals(content.days, back.days); assertEquals(content.dayTags, back.dayTags); assertEquals(1, back.bills.size)
        assertEquals("2026-12-01", back.bills.single().details["readingDate"])
        assertNull("wrong passphrase", RecoveryPackage.open(file, "wrong passphrase".toCharArray()))
    }

    @Test fun anyChangeToTheHeaderOrBodyIsDetected() {
        val file = RecoveryPackage.seal(RecoveryPackage.encode(content), phrase, 1L).trim().lines()
        val metaChanged = listOf(file[0], file[1].replace("\"createdAtMs\":1", "\"createdAtMs\":2"), file[2]).joinToString("\n")
        assertNull(RecoveryPackage.open(metaChanged, phrase))
        val body = file[2].toCharArray(); body[10] = if (body[10] == 'A') 'B' else 'A'
        assertNull(RecoveryPackage.open(listOf(file[0], file[1], String(body)).joinToString("\n"), phrase))
        assertNull(RecoveryPackage.open("SOLARMASTER-BACKUP 1\nP", phrase))
    }

    @Test fun shortPassphrasesAreRefusedAndTagsAreKeptOnlyForTheSameInverter() {
        assertThrows(IllegalArgumentException::class.java) { RecoveryPackage.seal(ByteArray(1), "short".toCharArray(), 1L) }
        assertEquals(content.dayTags, RecoveryPackage.restoredTags(content, eq))
        assertTrue("another inverter: the days come back untagged", RecoveryPackage.restoredTags(content, "b".repeat(32)).isEmpty())
        assertTrue(RecoveryPackage.restoredTags(content, null).isEmpty())
    }
}
