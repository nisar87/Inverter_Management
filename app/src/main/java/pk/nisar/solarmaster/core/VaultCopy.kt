package pk.nisar.solarmaster.core

import org.json.JSONObject

/**
 * Audit item 3: keeping the server's sealed credential vault in the owner's Drive. The phone cannot open a vault (it never holds the
 * vault key); it only decides whether a copy may be stored:
 *  - the vault must name this phone's own authenticated installation (the installation scope from the pinned server identity);
 *  - it must be newer than every copy already stored for that installation (a stale phone or an old controller never overwrites a
 *    newer vault);
 *  - each copy is a new file, verified by size and checksum by the resumable upload; older copies are removed only after the new one
 *    is verified, and the newest few are always kept, so an interruption at any point leaves a complete vault.
 */
object VaultCopy {
    const val ROOT = "SolarMaster-vault"
    const val KEEP = 3
    private val INSTALLATION = Regex("inst-[a-f0-9]{32}|origin-[a-f0-9]{16}")
    private val NAME = Regex("vault-(\\d{13})\\.smv")

    data class Outline(val installation: String, val seq: Long)
    sealed class Result { object Stored : Result(); object AlreadyStored : Result(); data class Refused(val why: String) : Result() }

    /** Installation and sequence of a vault (not secret; authenticated inside the vault). Null when malformed. */
    fun outline(text: String): Outline? = runCatching {
        val v = JSONObject(text)
        require(v.getInt("v") == 2 && v.getString("kind") == "solar-master-vault")
        Outline(v.getString("installation").also { require(INSTALLATION.matches(it)) }, v.getLong("seq").also { require(it in 1..9_999_999_999_999L) })
    }.getOrNull()

    fun folderName(installation: String) = ArchiveFormat.sha256(installation.toByteArray()).take(16)
    fun fileName(seq: Long) = "vault-%013d.smv".format(seq)

    fun store(svc: DriveService, ownInstallation: String, text: String, saved: ResumableUpload.Progress? = null, save: (ResumableUpload.Progress?) -> Unit = {},
              sleep: (Long) -> Unit = { Thread.sleep(it) }): Result {
        val o = outline(text) ?: return Result.Refused("malformed")
        if (!INSTALLATION.matches(ownInstallation)) return Result.Refused("this phone has no authenticated installation")
        if (o.installation != ownInstallation) return Result.Refused("another installation")
        val folder = svc.folder(folderName(ownInstallation), svc.folder(ROOT, null))
        val bytes = text.toByteArray()
        val existing = svc.list(folder).mapNotNull { f -> NAME.matchEntire(f.name)?.groupValues?.get(1)?.toLongOrNull()?.let { f to it } }
        val highest = existing.maxOfOrNull { it.second } ?: 0L
        if (highest > o.seq) return Result.Refused("a newer vault is already stored")
        if (highest == o.seq && existing.any { it.second == o.seq && it.first.size == bytes.size.toLong() && it.first.md5 == ArchiveFormat.md5(bytes) })
            return Result.AlreadyStored
        if (highest == o.seq) return Result.Refused("a different vault with the same number is stored")
        ResumableUpload.upload(svc, folder, fileName(o.seq), bytes, saved, save, sleep)
        existing.sortedByDescending { it.second }.drop(KEEP - 1).forEach { (f, _) -> runCatching { svc.delete(f.id) } }
        return Result.Stored
    }
}
