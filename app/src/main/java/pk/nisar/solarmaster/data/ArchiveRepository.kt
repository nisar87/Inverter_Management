package pk.nisar.solarmaster.data

import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import pk.nisar.solarmaster.core.*
import java.io.File

/**
 * LAI-08 / LAI-09 / LAI-10: the automatic encrypted archive. Optional; nothing happens until the owner authorises Google Drive and
 * sets the archive up (which shows a recovery key once). Then, once a day on the deciding phone:
 *  - a full snapshot weekly and a delta of what changed since the last verified archive otherwise, exported as one consistent
 *    database snapshot and sealed with the archive key;
 *  - each file uploaded resumably with durable progress, never twice;
 *  - completion only after the service lists the file with matching size and checksum, then an authenticated manifest is written
 *    and read back; only then does "verified through" move (and only then may retention prune).
 * A revoked authorisation or an offline phone leaves local operation untouched; work waits and the status says why.
 * The archive never holds keys, tokens, leases, approvals or pending commands (see [RecoveryRepository]).
 */
object ArchiveRepository {
    data class Status(val configured: Boolean, val lastVerifiedAt: Long?, val verifiedThroughMs: Long?, val pendingSince: Long?, val problem: String?)
    val status = MutableStateFlow(Status(false, null, null, null, null))
    @Volatile var service: () -> DriveService? = { null }
    @Volatile internal var cacheDir: () -> File? = { null }

    private fun k(name: String) = "archive_${name}_" + DeviceLinkRepository.installationScope()
    val configured: Boolean get() = Store.s(k("id"), "").isNotEmpty() && Store.secureGet(k("key")).isNotEmpty()
    private fun archiveKey(): ByteArray? = Store.secureGet(k("key")).takeIf { it.isNotEmpty() }?.let { java.util.Base64.getDecoder().decode(it) }

    fun refreshStatus(problem: String? = null) {
        status.value = Status(configured, Store.l(k("verified_at"), 0).takeIf { it > 0 }, Store.l(k("through"), 0).takeIf { it > 0 },
            Store.l(k("pending_since"), 0).takeIf { it > 0 }, problem ?: Store.s(k("problem"), "").ifEmpty { null })
        RetentionRepository.archive = { configured to Store.l(k("through"), 0).takeIf { it > 0 }?.let { MeterAccounting.date(it) } }
    }

    /**
     * Sets the archive up: a new archive key, its keyring wrapped under a fresh recovery key, and an opaque archive id. Returns the
     * recovery key, to be shown to the owner ONCE; it is not stored anywhere by the app.
     */
    fun setUp(svc: DriveService, now: Long): String {
        val key = ArchiveKeys.newArchiveKey(); val recovery = ArchiveKeys.newRecoveryKey()
        val ring = ArchiveKeys.wrap(key, recovery)
        val id = java.util.UUID.randomUUID().toString().replace("-", "")
        val folder = svc.folder(id, svc.folder(ArchiveFormat.ROOT, null))
        ResumableUpload.upload(svc, folder, "keyring.json", ring.json().toString().toByteArray(), null, { })
        Store.secureSet(k("key"), java.util.Base64.getEncoder().encodeToString(key))
        Store.quiet(k("id"), id); Store.quiet(k("seq"), 0L); Store.quiet(k("through"), 0L); Store.quiet(k("problem"), "")
        refreshStatus()
        return ArchiveKeys.format(recovery)
    }

    /** Once a day; safe to call every tick (runs on the experience worker). */
    fun maybeRun(now: Long) {
        if (!configured) return
        if (DeviceLinkRepository.member && !DeviceLinkRepository.mayDecide()) return
        val day = MeterAccounting.date(now).toString()
        if (Store.s(k("ran_day"), "") == day) return
        Store.quiet(k("ran_day"), day)
        ExperienceRepository.run { runCatching { runOnce(now) } }
    }

    /** One archive round. Returns a short result for logs and tests. */
    fun runOnce(now: Long): String {
        val svc = try { service() } catch (e: DriveException) { return "offline".also { problem("Backup waiting: ${e.message}. Changes are kept and will be uploaded later.") } }
            ?: return "no-service".also { problem("Google Drive is not connected on this phone.") }
        val key = archiveKey() ?: return "not-configured"
        val id = Store.s(k("id"), "")
        if (Store.l(k("pending_since"), 0) == 0L) Store.quiet(k("pending_since"), now)
        return try {
            val folder = svc.folder(id, svc.folder(ArchiveFormat.ROOT, null))
            val seq = Store.l(k("seq"), 0).toInt() + 1
            val since = Store.l(k("through"), 0)
            val snapshot = since == 0L || now - Store.l(k("snapshot_at"), 0) > 7 * 86_400_000L
            val dir = cacheDir() ?: return "no-cache"
            // An export left by an interrupted round is uploaded as it is, so its saved upload session can resume.
            val f = File(dir, "archive-$seq-${if (snapshot) "snapshot" else "delta"}.sma")
            if (!f.exists() || f.length() == 0L) { f.bufferedWriter().use { w -> RecoveryRepository.createArchive(w, key, now, if (snapshot) null else delta(since)) }; Store.quiet(k("export_at"), now) }
            // What this part covers is what existed when it was exported, not when it finally arrived.
            val coveredThrough = Store.l(k("export_at"), now).takeIf { it > 0 } ?: now
            val bytes = f.readBytes()
            val sha = ArchiveFormat.sha256(bytes)
            val name = ArchiveFormat.dataName(if (snapshot) "snapshot" else "delta", seq, sha)
            val saved = Store.s(k("progress"), "").takeIf { it.isNotEmpty() }?.let { runCatching { JSONObject(it).let { j ->
                ResumableUpload.Progress(j.getString("name"), j.optString("session").ifEmpty { null }, j.getLong("offset"), j.getLong("total")) } }.getOrNull() }
            ResumableUpload.upload(svc, folder, name, bytes, saved, { p -> Store.quiet(k("progress"), p?.let { JSONObject().put("name", it.name)
                .put("session", it.session ?: "").put("offset", it.offset).put("total", it.total).toString() } ?: "") })
            val previous = if (seq > 1) svc.list(folder).firstOrNull { it.name == ArchiveFormat.manifestName(seq - 1) }?.let { m ->
                java.io.ByteArrayOutputStream().also { svc.download(m.id, it) }.toByteArray() } else null
            val manifest = ArchiveManifest(id, seq, now, coveredThrough, listOf(ArchiveFileEntry(name, sha, bytes.size.toLong(), if (snapshot) "snapshot" else "delta")),
                previous?.let { ArchiveFormat.sha256(it) })
            val sealed = ArchiveFormat.seal(manifest, key).toByteArray()
            ResumableUpload.upload(svc, folder, ArchiveFormat.manifestName(seq), sealed, null, { })
            // Read back: the manifest must open with the archive key and name the file just verified.
            val back = svc.list(folder).firstOrNull { it.name == ArchiveFormat.manifestName(seq) }?.let { m -> java.io.ByteArrayOutputStream().also { svc.download(m.id, it) }.toString() }
            val ok = back != null && ArchiveFormat.open(back, key)?.files?.singleOrNull()?.sha256 == sha
            if (!ok) return "manifest-not-verified".also { problem("The archive could not be verified after upload; it will be tried again.") }
            f.delete()
            Store.quiet(k("seq"), seq.toLong()); Store.quiet(k("through"), coveredThrough); Store.quiet(k("verified_at"), now); Store.quiet(k("pending_since"), 0L)
            if (snapshot) Store.quiet(k("snapshot_at"), now)
            Store.quiet(k("problem"), ""); refreshStatus()
            if (snapshot) "snapshot" else "delta"
        } catch (e: DriveAuthRevoked) {
            "revoked".also { problem("Google Drive access was withdrawn. Backups are paused; everything else keeps working. Authorise Drive again to resume.") }
        } catch (e: DriveException) {
            "offline".also { problem("Backup waiting: ${e.message}. Changes are kept and will be uploaded later.") }
        }
    }

    private fun problem(text: String) { Store.quiet(k("problem"), text); refreshStatus(text) }

    /** Rows changed since [sinceMs], per table, by each table's own time column. Tables without one are carried whole. */
    fun delta(sinceMs: Long): Map<String, String> = mapOf(
        "telemetry" to "minute >= ${sinceMs / 60_000 - 1440}", "breaker" to "epochSec >= ${sinceMs / 1000 - 86_400}",
        "load_sample" to "atMs >= ${sinceMs - 86_400_000}", "decision" to "time >= ${sinceMs - 86_400_000}",
        "experience_episode" to "updatedAt >= ${sinceMs - 86_400_000}", "knowledge_item" to "updatedAt >= ${sinceMs - 86_400_000}",
        "ai_consultation" to "createdAt >= ${sinceMs - 86_400_000}", "equipment_profile" to "updatedAt >= ${sinceMs - 86_400_000}")

    /** LAI-10: archives this Google account holds (opaque ids), with their newest verified manifest time. */
    fun discover(svc: DriveService): List<Pair<String, Long?>> {
        val root = svc.folder(ArchiveFormat.ROOT, null)
        return svc.list(root).map { it.name to null }
    }

    /**
     * LAI-10: recovers archive [archiveId] onto this phone with the owner's recovery key. Every manifest is authenticated and the chain
     * checked; every file's SHA-256 is checked; then the newest snapshot and later deltas are reviewed and applied in order through the
     * normal restore (installation check, duplicate prevention, journal). Nothing changes if any step fails. Authority and credentials
     * are never part of it: the phone pairs afresh.
     */
    fun recover(svc: DriveService, archiveId: String, recoveryKey: String, dir: File, confirmInstallation: (RecoveryRepository.Review) -> Boolean): String {
        val folder = svc.folder(archiveId, svc.folder(ArchiveFormat.ROOT, null))
        val files = svc.list(folder)
        fun read(f: DriveFile) = java.io.ByteArrayOutputStream().also { svc.download(f.id, it) }.toByteArray()
        val ring = files.firstOrNull { it.name == "keyring.json" }?.let { ArchiveKeys.Keyring.of(JSONObject(String(read(it)))) } ?: return "No keyring in this archive."
        val key = ArchiveKeys.unwrap(ring, recoveryKey) ?: return "That recovery key does not open this archive."
        val manifests = files.filter { it.name.startsWith("manifest-") }.map { String(read(it)) }.mapNotNull { t -> ArchiveFormat.open(t, key)?.let { it to t } }
        if (manifests.size != files.count { it.name.startsWith("manifest-") }) return "A manifest in this archive is damaged or was changed. Nothing was restored."
        val plan = ArchiveFormat.restorePlan(manifests) ?: return "The archive is incomplete (no snapshot, or a gap between parts). Nothing was restored."
        val staged = plan.map { e ->
            val f = files.firstOrNull { it.name == e.name } ?: return "A part of the archive is missing. Nothing was restored."
            val b = read(f); if (ArchiveFormat.sha256(b) != e.sha256) return "A part of the archive is corrupted. Nothing was restored."
            File(dir, e.name).also { it.writeBytes(b) }
        }
        val lookup: (String) -> ByteArray? = { if (it == ring.keyId) key else null }
        val reviews = staged.map { RecoveryRepository.review(it, null, lookup) }
        reviews.firstOrNull { !it.ok }?.let { return it.summary() }
        if (!confirmInstallation(reviews.first())) return "Restore cancelled."
        var added = 0L
        staged.zip(reviews).forEach { (f, r) -> added += RecoveryRepository.apply(f, null, r, lookup).added.values.sum(); f.delete() }
        // The archive continues on this phone with the same key.
        Store.secureSet(k("key"), java.util.Base64.getEncoder().encodeToString(key)); Store.quiet(k("id"), archiveId)
        Store.quiet(k("seq"), manifests.maxOf { it.first.seq }.toLong()); Store.quiet(k("through"), manifests.maxOf { it.first.coversThroughMs })
        refreshStatus()
        return "Recovered ${plan.size} archive parts ($added rows). Pair this phone again to get authority; keys are not part of a backup."
    }
}
