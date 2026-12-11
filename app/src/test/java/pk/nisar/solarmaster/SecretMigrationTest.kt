package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.data.SecretMigration

class SecretMigrationTest {
    @Test fun retryPreservesEncryptedCredentialsAndCopiesOnlyRecognizedLegacyValues() {
        val legacy = mapOf("pin" to "test-old","api_key" to "fixture","other" to "ignored")
        val existing = mapOf("pin" to "test-current")
        val missing = SecretMigration.missing(existing,legacy)
        assertEquals(mapOf("api_key" to "fixture"),missing)
        assertTrue(SecretMigration.missing(existing+missing,legacy).isEmpty())
    }

    @Test(expected=IllegalStateException::class)
    fun corruptLegacyValueCannotBeTreatedAsAnEmptyPasscode() {
        SecretMigration.missing(emptyMap<String,String>(),mapOf("pin" to 12))
    }
}
