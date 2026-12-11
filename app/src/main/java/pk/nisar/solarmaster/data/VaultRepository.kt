package pk.nisar.solarmaster.data

import org.json.JSONObject
import pk.nisar.solarmaster.core.*

/**
 * Audit item 3: the controlling phone keeps the SERVER's sealed credential vault in the owner's Drive, once a day when it changed.
 * The phone cannot read the vault, never restores credentials from it and never shares the folder: recovery is done on a new server
 * (`node vault.js open`), after which phones are enrolled and receive their credentials from the server as usual. A viewer phone,
 * a phone of another installation or a stale controller cannot replace a newer vault (the server answers only the healthy
 * controller, and [VaultCopy.store] checks installation and sequence).
 */
object VaultRepository {
    data class Status(val seq: Long, val storedAt: Long, val problem: String?)
    fun status() = Status(Store.l("vault_stored_seq", 0), Store.l("vault_stored_at", 0), Store.s("vault_problem", "").ifEmpty { null })

    private fun progress(): ResumableUpload.Progress? = runCatching { JSONObject(Store.s("vault_progress", "")).let {
        ResumableUpload.Progress(it.getString("name"), it.optString("session").ifEmpty { null }, it.getLong("offset"), it.getLong("total")) } }.getOrNull()
    private fun saveProgress(p: ResumableUpload.Progress?) = Store.quiet("vault_progress", p?.let {
        JSONObject().put("name", it.name).put("session", it.session ?: "").put("offset", it.offset).put("total", it.total).toString() } ?: "")

    /** One attempt (on the experience worker). Only the controller of an installation with a pinned identity does anything. */
    fun sync(svc: DriveService, now: Long) {
        if (!DeviceLinkRepository.mayDecide()) return
        val link = DeviceLinkRepository.liveSession()?.link ?: return
        val r = link.vault()
        val text = r.value ?: run { if (r.code != 404) Store.quiet("vault_problem", r.reason ?: "unavailable"); return }
        val result = VaultCopy.store(svc, DeviceLinkRepository.installationScope(), text, progress(), ::saveProgress)
        when (result) {
            VaultCopy.Result.Stored, VaultCopy.Result.AlreadyStored -> {
                Store.quiet("vault_stored_seq", VaultCopy.outline(text)?.seq ?: 0); Store.quiet("vault_stored_at", now); Store.quiet("vault_problem", "")
            }
            is VaultCopy.Result.Refused -> Store.quiet("vault_problem", result.why)
        }
        Diag.info(DiagCat.BACKUP, "vault.sync", ctx = mapOf("result" to result.javaClass.simpleName))
    }
}
