package pk.nisar.solarmaster.data

import org.json.JSONObject
import pk.nisar.solarmaster.core.*
import java.util.Base64

/**
 * M06 on the phone: an optional, separate credential recovery vault in the owner's Drive ("SolarMaster-vault" folder — not the
 * archive folder and not the diagnostics folder, which is the only folder ever shared with the maintenance intake).
 *
 * Turning it on shows a new VAULT recovery key once. The phone keeps only the random data key (encrypted storage) and re-seals the
 * vault when the inverter key, breaker credentials or server address change (checked with the daily archive round). A restore
 * fills only EMPTY credential fields, exactly as if the owner typed them in Settings; it never enrolls the phone, never restores
 * authority, commands or commissioning approvals, and never enables switching.
 */
object VaultRepository {
    const val ROOT = "SolarMaster-vault"
    private const val KEEP = 3
    val on get() = Store.secureGet("vault_data_key").isNotEmpty()

    fun contents(): CredentialVault.Contents = CredentialVault.Contents(Store.apiKey.ifEmpty { null },
        Store.tuyaId.ifEmpty { null }?.takeIf { Store.tuyaKey.isNotEmpty() }, Store.tuyaKey.ifEmpty { null }?.takeIf { Store.tuyaId.isNotEmpty() },
        Store.s("server_url", "").ifEmpty { null })

    private fun wrap(): CredentialVault.Wrap? = runCatching { JSONObject(Store.secureGet("vault_wrap")).let {
        CredentialVault.Wrap(it.getString("salt"), it.getString("keyNonce"), it.getString("wrappedKey"), it.getInt("iter")) } }.getOrNull()

    /** Turns the vault on and uploads the first copy; returns the vault recovery key to show once. */
    fun setUp(svc: DriveService, now: Long): String {
        val recovery = ArchiveKeys.newRecoveryKey()
        val key = CredentialVault.newDataKey()
        val w = CredentialVault.wrap(key, recovery)
        check(Store.secureSet("vault_wrap", JSONObject().put("salt", w.salt).put("keyNonce", w.keyNonce).put("wrappedKey", w.wrappedKey).put("iter", w.iterations).toString()))
        check(Store.secureSet("vault_data_key", Base64.getEncoder().encodeToString(key)))
        Store.secureSet("vault_sha", "")
        upload(svc, now)
        return ArchiveKeys.format(recovery)
    }

    /** Re-seals and uploads when the credentials changed since the last copy. */
    fun refreshIfChanged(svc: DriveService, now: Long): Boolean {
        if (!on) return false
        val sha = ArchiveFormat.sha256(contents().json().toString().toByteArray())
        if (Store.secureGet("vault_sha") == sha) return false
        upload(svc, now); return true
    }

    private fun upload(svc: DriveService, now: Long) {
        val key = Base64.getDecoder().decode(Store.secureGet("vault_data_key"))
        val w = wrap() ?: error("vault key material missing")
        val c = contents().json()
        val text = CredentialVault.seal(c, key, w, now).toByteArray(); key.fill(0)
        val folder = svc.folder(ROOT, null)
        val name = "vault-%013d.smv".format(now)
        ResumableUpload.upload(svc, folder, name, text, null, { })
        Store.secureSet("vault_sha", ArchiveFormat.sha256(c.toString().toByteArray()))
        // Older copies beyond the newest few are removed (each is complete on its own).
        svc.list(folder).filter { it.name.matches(Regex("vault-\\d{13}\\.smv")) }.sortedByDescending { it.name }.drop(KEEP).forEach { runCatching { svc.delete(it.id) } }
        Diag.info(DiagCat.BACKUP, "vault.updated")
    }

    data class Restored(val message: String, val applied: List<String>, val serverUrl: String?)

    /** Opens the newest vault the key opens and fills empty credentials only. */
    fun restore(svc: DriveService, recovery: String): Restored {
        if (ArchiveKeys.normalize(recovery) == null) return Restored("That is not a vault recovery key (26 letters and digits).", emptyList(), null)
        val folder = svc.folder(ROOT, null)
        val files = svc.list(folder).filter { it.name.endsWith(".smv") }.sortedByDescending { it.name }
        if (files.isEmpty()) return Restored("No credential vault was found in this Google account.", emptyList(), null)
        val opened = files.asSequence().mapNotNull { f -> runCatching { BoundedBuffer(256 * 1024).also { svc.download(f.id, it) }.bytes() }.getOrNull()
            ?.let { CredentialVault.open(String(it), recovery) } }.firstOrNull()
            ?: return Restored("That key does not open the vault. Nothing changed.", emptyList(), null)
        val c = CredentialVault.Contents.of(opened)
        val applied = ArrayList<String>()
        if (Store.apiKey.isEmpty() && c.inverterKey != null) { Store.apiKey = c.inverterKey; applied += "inverter key" }
        if (Store.tuyaId.isEmpty() && Store.tuyaKey.isEmpty() && c.tuyaId != null && c.tuyaKey != null) { Store.tuyaId = c.tuyaId; Store.tuyaKey = c.tuyaKey; applied += "breaker credentials" }
        Diag.info(DiagCat.BACKUP, "vault.restored", ctx = mapOf("fields" to applied.size))
        val msg = (if (applied.isEmpty()) "Nothing to fill in: this phone already has its credentials." else "Restored: ${applied.joinToString()}.") +
            " Control of the installation is not restored: enroll this phone with the server again, and switching stays as it was commissioned."
        return Restored(msg, applied, c.serverUrl)
    }
}
