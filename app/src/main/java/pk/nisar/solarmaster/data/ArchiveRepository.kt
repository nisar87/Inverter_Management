package pk.nisar.solarmaster.data

import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.db.ChangeCapture
import java.io.File

/**
 * LAI-08 / LAI-09 / LAI-10, revised for LAI-FINAL-04: the automatic encrypted archive.
 *
 * Optional; nothing happens until the owner authorises Google Drive and sets the archive up (which shows a recovery key once).
 * Then once a day, on the phone that holds the archive key and currently has authority:
 *
 *  1. The archive's own state is read from Drive, not assumed: the newest manifest decides the next sequence number and the chain.
 *     A round whose manifest reached Drive before this phone could record it is recognised and committed, never repeated.
 *  2. One export is prepared at a time: a weekly full snapshot, otherwise exactly the rows inserted or corrected since the last
 *     verified archive (change capture, so late imports and corrections are included whatever their timestamps). It is written to a
 *     temporary file, hashed while streamed, recorded, and only then renamed into place: an interrupted export is never mistaken
 *     for a finished one.
 *  3. The file is uploaded resumably in 1 MiB slices read from disk, with durable progress; done only when Drive lists it with the
 *     same size and MD5 (or, without an MD5, when it reads back with the same SHA-256).
 *  4. An authenticated manifest naming the file and chained to the previous manifest is uploaded only if no manifest with that
 *     number exists, then read back and verified. Authority is checked again before it is written and before it is recorded.
 *  5. Only then do "verified through" and the change watermark move — and only then may retention prune.
 *
 * Every archive file is new and never modified, so no two phones ever change the same file. Drive is storage only: it plays no part
 * in electrical authority. A revoked authorisation or an offline phone leaves local operation untouched; work waits and says why.
 */
object ArchiveRepository {
    data class Status(val configured: Boolean, val lastVerifiedAt: Long?, val verifiedThroughMs: Long?, val pendingSince: Long?, val problem: String?)
    val status = MutableStateFlow(Status(false, null, null, null, null))
    @Volatile var service: () -> DriveService? = { null }
    @Volatile internal var cacheDir: () -> File? = { null }
    /** LAI-FINAL-06: authority at each commit point; tests substitute. */
    @Volatile internal var mayWrite: () -> Boolean = { !DeviceLinkRepository.member || DeviceLinkRepository.mayDecide() }
    private const val META_LIMIT = 1 shl 20
    /** Set when change-capture entries were cleared without being archived (this phone lacked authority): next archive is a snapshot. */
    const val CAPTURE_GAP = "archive_capture_gap"
    private const val ADOPT_REFUSED = "archive_adopt_refused"

    private val STRINGS = listOf("id", "problem", "ran_day", "progress", "pending", "keyring", "installation")
    private val LONGS = listOf("seq", "through", "verified_at", "pending_since", "snapshot_at", "change_mark")
    /** The installation scope the archive state is kept under; tests substitute. */
    @Volatile internal var scopeOf: () -> String = { DeviceLinkRepository.installationScope() }
    private fun scope() = scopeOf()
    private fun k(name: String, scope: String = scope()) = "archive_${name}_$scope"
    val configured: Boolean get() { adoptScope(); return Store.s(k("id"), "").isNotEmpty() && Store.secureGet(k("key")).isNotEmpty() }
    private fun archiveKey(): ByteArray? = Store.secureGet(k("key")).takeIf { it.isNotEmpty() }?.let { java.util.Base64.getDecoder().decode(it) }
    /** The change-capture position the archive has verifiably stored; null when no archive is configured (used by retention). */
    fun changeMark(): Long? = if (configured) Store.l(k("change_mark"), 0) else null

    /**
     * LAI-FINAL-04 / LAI-10: a replacement phone usually recovers before it is paired; pairing then changes its installation scope.
     * The archive moves with it — but only from an unpaired scope ("standalone" or an origin-only scope), never from a different
     * installation, so one installation's archive can never be continued by another.
     */
    fun adoptScope() {
        val now = scope()
        if (Store.s(k("id", now), "").isNotEmpty()) { if (Store.s("archive_owner_scope", "") != now) Store.quiet("archive_owner_scope", now); return }
        val from = Store.s("archive_owner_scope", "")
        if (from.isEmpty() || from == now || !(from == "standalone" || from.startsWith("origin-"))) return
        if (Store.s(k("id", from), "").isEmpty()) return
        // Final acceptance item 1: only an archive whose authenticated manifests name THIS installation moves to it. An archive of
        // another installation, or one made before installations were bound (no identity in its manifests), stays where it was.
        val bound = Store.s(k("installation", from), "")
        if (bound != now) {
            Store.quiet(ADOPT_REFUSED, if (bound.isEmpty()) "The recovered backup does not say which installation it belongs to, so it was not continued here. Set up backups for this installation."
                else "The recovered backup belongs to another installation, so it was not continued here. Set up backups for this installation.")
            return
        }
        STRINGS.forEach { Store.quiet(k(it, now), Store.s(k(it, from), "")); Store.quiet(k(it, from), "") }
        LONGS.forEach { Store.quiet(k(it, now), Store.l(k(it, from), 0)); Store.quiet(k(it, from), 0L) }
        Store.secureSet(k("key", now), Store.secureGet(k("key", from))); Store.secureSet(k("key", from), "")
        Store.quiet("archive_owner_scope", now)
    }

    fun refreshStatus(problem: String? = null) {
        val c = configured
        status.value = Status(c, Store.l(k("verified_at"), 0).takeIf { it > 0 }, Store.l(k("through"), 0).takeIf { it > 0 },
            Store.l(k("pending_since"), 0).takeIf { it > 0 }, problem ?: Store.s(k("problem"), "").ifEmpty { null }
                ?: Store.s(ADOPT_REFUSED, "").ifEmpty { null }?.takeIf { !c })
        RetentionRepository.archive = { configured to Store.l(k("through"), 0).takeIf { it > 0 }?.let { MeterAccounting.date(it) } }
        RetentionRepository.archivedChanges = { changeMark() }
    }

    /**
     * Sets the archive up: a new archive key, its keyring wrapped under a fresh recovery key, and an opaque archive id. Returns the
     * recovery key, to be shown to the owner ONCE; it is not stored anywhere by the app (only the wrapped keyring is).
     */
    fun setUp(svc: DriveService, now: Long): String = Diag.correlate("backup-setup") {
        val t0 = System.currentTimeMillis()
        fun step(code: String) = Diag.info(DiagCat.BACKUP, "archive.setup.$code", ctx = mapOf("ms" to System.currentTimeMillis() - t0))
        step("start")
        val key = ArchiveKeys.newArchiveKey(); val recovery = ArchiveKeys.newRecoveryKey()
        val ring = ArchiveKeys.wrap(key, recovery).json().toString()
        val id = java.util.UUID.randomUUID().toString().replace("-", "")
        step("keys-made")
        // The archive key must be safely stored on this phone BEFORE anything goes to Drive: if encrypted storage is not open, stop (audit H-5c).
        check(Store.secureSet(k("key"), java.util.Base64.getEncoder().encodeToString(key))) { "secure storage is not available" }
        val folder = svc.folder(id, svc.folder(ArchiveFormat.ROOT, null))
        step("folder-ready")
        ResumableUpload.upload(svc, folder, "keyring.json", ring.toByteArray(), null, { })
        step("keyring-uploaded")
        STRINGS.forEach { Store.quiet(k(it), "") }; LONGS.forEach { Store.quiet(k(it), 0L) }
        Store.quiet(k("id"), id); Store.quiet(k("keyring"), ring); Store.quiet("archive_owner_scope", scope())
        Store.quiet(k("installation"), scope()); Store.quiet(ADOPT_REFUSED, "")
        // Until the owner confirms the recovery key was written down, the card keeps warning and offers a new key.
        Store.set("archive_key_unconfirmed", true)
        refreshStatus()
        step("done")
        ArchiveKeys.format(recovery)
    }

    /**
     * Makes a new recovery key for the archive that already exists: the same archive key is wrapped again and the new keyring is stored
     * on Drive. The OLD keyring files stay on Drive until the owner types the new key back ([confirmRecoveryKey]), so a lost screen,
     * a rotation or a crash can never leave the archive without a key that works (audit H-5). Returns the new key (shown once) or null.
     */
    fun newRecoveryKey(svc: DriveService): String? = Diag.correlate("recovery-key") {
        val key = archiveKey(); val id = Store.s(k("id"), "")
        if (key == null || id.isEmpty()) { Diag.warn(DiagCat.BACKUP, "archive.rekey.no-archive"); return@correlate null }
        try {
            val recovery = ArchiveKeys.newRecoveryKey()
            val ring = ArchiveKeys.wrap(key, recovery).json().toString()
            val folder = svc.folder(id, svc.folder(ArchiveFormat.ROOT, null))
            val before = svc.list(folder).filter { it.name == "keyring.json" }.map { it.id }
            val fresh = ResumableUpload.upload(svc, folder, "keyring.json", ring.toByteArray(), null, { })
            Store.quiet(k("keyring"), ring); Store.set("archive_key_unconfirmed", true)
            Store.set("archive_old_keyrings", before.filter { it != fresh.id }.joinToString(","))
            Diag.info(DiagCat.BACKUP, "archive.rekey.done", ctx = mapOf("oldKept" to before.size))
            ArchiveKeys.format(recovery)
        } catch (e: Exception) { Diag.caught(DiagCat.BACKUP, "archive.rekey", e); null }
    }

    /** The owner typed the recovery key back. Only a key that really opens this archive's keyring counts; then the old keyrings are removed. */
    fun confirmRecoveryKey(svc: DriveService?, typed: String): Boolean {
        val ring = runCatching { ArchiveKeys.Keyring.of(JSONObject(Store.s(k("keyring"), ""))) }.getOrNull() ?: return false
        if (ArchiveKeys.unwrap(ring, typed) == null) return false
        Store.set("archive_key_unconfirmed", false)
        val left = Store.s("archive_old_keyrings", "").split(',').filter { it.isNotBlank() }
        if (left.isNotEmpty() && svc != null) {
            val failed = left.filter { runCatching { !svc.delete(it) }.getOrDefault(true) }
            Store.set("archive_old_keyrings", failed.joinToString(","))
        }
        return true
    }

    /** Once a day; safe to call every tick (runs on the experience worker). */
    fun maybeRun(now: Long) {
        val day = MeterAccounting.date(now).toString()
        // Audit item 3: once a day the controlling phone stores the server's sealed credential vault, if it changed.
        if (DeviceLinkRepository.member && Store.s("vault_day", "") != day) {
            Store.quiet("vault_day", day)
            ExperienceRepository.run { runCatching { service()?.let { VaultRepository.sync(it, now) } }.onFailure { Diag.caught(DiagCat.BACKUP, "vault.sync", it) } }
        }
        if (!configured || !mayWrite()) return
        if (Store.s(k("ran_day"), "") == day) return
        Store.quiet(k("ran_day"), day)
        // Final acceptance item 3: the installation, controller generation and equipment the round was started under.
        val ctx = Context(scope(), AsyncAuthority.capture())
        ExperienceRepository.run {
            val t0 = System.nanoTime()
            val r = runCatching { Diag.correlate("archive") { runOnce(now, ctx) } }
            val ms = (System.nanoTime() - t0) / 1_000_000
            r.onFailure { Diag.error(DiagCat.BACKUP, "archive.round", ctx = mapOf("ms" to ms), error = it) }
             .onSuccess { Diag.event(if (it in setOf("delta", "snapshot", "committed-earlier-round", "nothing-new", "not-configured")) DiagLevel.INFO else DiagLevel.WARN, DiagCat.BACKUP, "archive.round", ctx = mapOf("result" to it, "ms" to ms)) }
        }
    }

    /** What an archive round belongs to; every authoritative step re-checks it. */
    data class Context(val scope: String, val token: AsyncAuthority.Token?)

    /** One export waiting to be archived; recorded before its file is renamed into place. */
    internal data class Pending(val file: String, val name: String, val kind: String, val exportAt: Long, val sha: String, val md5: String, val size: Long, val changeTo: Long) {
        fun json() = JSONObject().put("file", file).put("name", name).put("kind", kind).put("exportAt", exportAt).put("sha", sha).put("md5", md5)
            .put("size", size).put("changeTo", changeTo).toString()
        companion object { fun of(s: String) = runCatching { JSONObject(s).let { Pending(it.getString("file"), it.getString("name"), it.getString("kind"),
            it.getLong("exportAt"), it.getString("sha"), it.getString("md5"), it.getLong("size"), it.getLong("changeTo")) } }.getOrNull() }
    }

    /** The newest manifest number on Drive and its verified content (null content when it does not verify). */
    internal data class Head(val seq: Int, val manifest: ArchiveManifest?, val text: String?, val ambiguous: Boolean)

    /** A manifest or keyring: small by design. A transfer failure propagates (the round waits); an oversized file is treated as damaged. */
    private fun readSmall(svc: DriveService, f: DriveFile): ByteArray? = try { BoundedBuffer(META_LIMIT).also { svc.download(f.id, it) }.bytes() }
        catch (e: BoundedBuffer.TooLarge) { null }

    private fun head(svc: DriveService, listing: List<DriveFile>, key: ByteArray): Head? {
        val named = listing.mapNotNull { f -> ArchiveFormat.manifestSeq(f.name)?.let { it to f } }
        val top = named.maxOfOrNull { it.first } ?: return null
        val opened = named.filter { it.first == top }.mapNotNull { (_, f) -> readSmall(svc, f)?.let { String(it) }?.let { t -> ArchiveFormat.open(t, key)?.let { it to t } } }
            .distinctBy { it.second }
        return when (opened.size) { 1 -> Head(top, opened[0].first, opened[0].second, false); 0 -> Head(top, null, null, false); else -> Head(top, null, null, true) }
    }

    /** One archive round. Returns a short result for logs and tests. */
    fun runOnce(now: Long, context: Context? = null): String {
        adoptScope()
        val ctx = context ?: Context(scope(), null)
        val sc = ctx.scope
        // Authority as now, AND the same installation, controller generation and equipment the round began under: an older round
        // never writes into a newly selected installation or under a new controller.
        fun allowed() = mayWrite() && scope() == sc && (ctx.token == null || AsyncAuthority.still(ctx.token))
        val svc = try { service() } catch (e: DriveException) { return "offline".also { problem(sc, "Backup waiting: ${e.message}. Changes are kept and will be uploaded later.") } }
            ?: return "no-service".also { problem(sc, "Google Drive is not connected on this phone.") }
        val key = archiveKey() ?: return "not-configured"
        val db = RecoveryRepository.database() ?: return "no-database"
        val dir = cacheDir() ?: return "no-cache"
        val id = Store.s(k("id", sc), "")
        if (Store.l(k("pending_since", sc), 0) == 0L) Store.quiet(k("pending_since", sc), now)
        return try {
            val folder = svc.folder(id, svc.folder(ArchiveFormat.ROOT, null))
            val listing = svc.list(folder)
            // A keyring lost from Drive is put back from the wrapped copy kept on the phone (it holds no usable secret by itself).
            if (listing.none { it.name == "keyring.json" }) Store.s(k("keyring", sc), "").takeIf { it.isNotEmpty() }?.let {
                ResumableUpload.upload(svc, folder, "keyring.json", it.toByteArray(), null, { }) }
            val head = head(svc, listing, key)
            // Final acceptance item 1: an archive whose newest authenticated record names another installation is never continued.
            val bound = Store.s(k("installation", sc), "").ifEmpty { null }
            head?.manifest?.installation?.let { if (bound != null && it != bound) return "foreign-archive".also { problem(sc, "This backup belongs to another installation; it is not continued here.") } }
            val recorded = Pending.of(Store.s(k("pending", sc), ""))
            // The previous round's manifest reached Drive but the phone stopped before recording it: record it now.
            val headManifest = head?.manifest
            if (recorded != null && head != null && headManifest != null && headManifest.files.any { it.sha256 == recorded.sha }) {
                if (!allowed()) return "context-changed"
                commit(db, dir, head.seq, recorded, now, sc); return "committed-earlier-round"
            }
            val brokenHead = head != null && headManifest == null
            if (head != null && brokenHead) problem(sc, if (head.ambiguous) "Two different archive records share one number; a fresh full archive is being made." else
                "The newest archive record could not be verified; a fresh full archive is being made.")
            val sql = db.openHelper.writableDatabase
            val fresh = ChangeCapture.install(sql)
            // A delta only continues a verified chain; otherwise (first round, broken or missing head, capture just installed, weekly)
            // the export is a full snapshot.
            val needSnapshot = head == null || brokenHead || fresh || Store.b(CAPTURE_GAP, false) || Store.l(k("through", sc), 0) == 0L ||
                now - Store.l(k("snapshot_at", sc), 0) > 7 * 86_400_000L
            val usable = recorded?.takeIf { r -> val f = File(dir, r.file)
                f.exists() && f.length() == r.size && ArchiveFormat.digests(f).first == r.sha && !(needSnapshot && r.kind != "snapshot") }
            if (recorded != null && usable == null) { File(dir, recorded.file).delete(); Store.quiet(k("pending", sc), ""); Store.quiet(k("progress", sc), "") }
            val pending = usable
            val p = pending ?: export(db, key, dir, needSnapshot, now, sc)
            if (!allowed()) return "context-changed"
            val saved = Store.s(k("progress", sc), "").takeIf { it.isNotEmpty() }?.let { runCatching { JSONObject(it).let { j ->
                ResumableUpload.Progress(j.getString("name"), j.optString("session").ifEmpty { null }, j.getLong("offset"), j.getLong("total")) } }.getOrNull() }
            ResumableUpload.upload(svc, folder, p.name, FileSource(File(dir, p.file)), p.md5, p.sha, saved, { pr -> Store.quiet(k("progress", sc), pr?.let { JSONObject().put("name", it.name)
                .put("session", it.session ?: "").put("offset", it.offset).put("total", it.total).toString() } ?: "") })
            // The chain continues from the verified head; a snapshot after a broken head starts a new chain.
            val seq = (head?.seq ?: 0) + 1
            val previous = head?.text?.takeIf { !brokenHead }?.let { ArchiveFormat.sha256(it.toByteArray()) }
            val manifest = ArchiveManifest(id, seq, now, p.exportAt, listOf(ArchiveFileEntry(p.name, p.sha, p.size, p.kind)), previous, bound)
            val mName = ArchiveFormat.manifestName(seq)
            if (!allowed()) return "context-changed"
            // Never a second manifest with the same number: someone else wrote it since this round listed. Try again next round.
            if (svc.list(folder).any { it.name == mName }) return "conflict".also { problem(sc, "Another phone archived at the same time; this phone will continue next time.") }
            ResumableUpload.upload(svc, folder, mName, ArchiveFormat.seal(manifest, key).toByteArray(), null, { })
            // Read back: exactly one manifest with this number, opening with the archive key, naming the verified file, chained.
            val back = svc.list(folder).filter { it.name == mName }.mapNotNull { readSmall(svc, it)?.let { b -> String(b) } }.distinct()
            val ok = back.size == 1 && ArchiveFormat.open(back[0], key)?.let { m -> m.files.singleOrNull()?.sha256 == p.sha && m.previous == previous } == true
            if (!ok) return "manifest-not-verified".also { problem(sc, "The archive could not be verified after upload; it will be tried again.") }
            if (!allowed()) return "context-changed"
            commit(db, dir, seq, p, now, sc)
            p.kind
        } catch (e: DriveAuthRevoked) {
            "revoked".also { problem(sc, "Google Drive access was withdrawn. Backups are paused; everything else keeps working. Authorise Drive again to resume.") }
        } catch (e: DriveException) {
            "offline".also { problem(sc, "Backup waiting: ${e.message}. Changes are kept and will be uploaded later.") }
        }
    }

    /** Writes one export to a temporary file, hashes it while streaming, records it, and only then renames it into place. */
    private fun export(db: pk.nisar.solarmaster.data.db.HistoryDatabase, key: ByteArray, dir: File, snapshot: Boolean, now: Long, sc: String): Pending {
        dir.listFiles()?.filter { it.name.startsWith("archive-") }?.forEach { it.delete() }     // leftovers of interrupted exports
        val sql = db.openHelper.writableDatabase
        val from = Store.l(k("change_mark", sc), 0)
        val to = ChangeCapture.maxSeq(sql)
        val kind = if (snapshot) "snapshot" else "delta"
        val tmp = File(dir, "archive-$now.tmp")
        val hashing = HashingOutputStream(tmp.outputStream().buffered(64 * 1024))
        hashing.bufferedWriter().use { w -> RecoveryRepository.createArchive(w, key, now, if (snapshot) null else ChangeCapture.delta(from, to)) }
        val sha = hashing.sha256(); val md5 = hashing.md5()
        val final = File(dir, "archive-$now-$kind.sma")
        val p = Pending(final.name, ArchiveFormat.dataName(kind, (Store.l(k("seq", sc), 0) + 1).toInt(), sha), kind, now, sha, md5, tmp.length(), to)
        Store.quiet(k("pending", sc), p.json()); Store.quiet(k("progress", sc), "")
        if (!tmp.renameTo(final)) throw DriveTransient("could not finish the local export")
        return p
    }

    private fun commit(db: pk.nisar.solarmaster.data.db.HistoryDatabase, dir: File, seq: Int, p: Pending, now: Long, sc: String) {
        val mark = maxOf(Store.l(k("change_mark", sc), 0), p.changeTo)
        Store.quiet(k("seq", sc), seq.toLong()); Store.quiet(k("through", sc), p.exportAt); Store.quiet(k("verified_at", sc), now); Store.quiet(k("pending_since", sc), 0L)
        if (p.kind == "snapshot") { Store.quiet(k("snapshot_at", sc), now); Store.quiet(CAPTURE_GAP, false) }
        Store.quiet(k("change_mark", sc), mark); Store.quiet(k("pending", sc), ""); Store.quiet(k("progress", sc), ""); Store.quiet(k("problem", sc), "")
        File(dir, p.file).delete()
        runCatching { ChangeCapture.trim(db.openHelper.writableDatabase, mark) }
        refreshStatus()
    }

    private fun problem(sc: String, text: String) { Diag.warn(DiagCat.BACKUP, "archive.problem", text); Store.quiet(k("problem", sc), text); if (sc == scope()) refreshStatus(text) }
    private fun problem(text: String) = problem(scope(), text)
    /** After the owner reconnects Google Drive. */
    fun clearProblem() { Store.quiet(k("problem"), ""); refreshStatus() }
    /** After the owner disconnected Google Drive: backups paused, said plainly until reconnected. */
    fun disconnected() = problem("Google access removed. Backups are paused; reconnect Google Drive to resume.")

    /** LAI-10: archives this Google account holds (opaque ids). */
    fun discover(svc: DriveService): List<Pair<String, Long?>> {
        val root = svc.folder(ArchiveFormat.ROOT, null)
        return svc.list(root).map { it.name to null }
    }

    /**
     * LAI-10: recovers archive [archiveId] onto this phone with the owner's recovery key. Every manifest is authenticated and the chain
     * checked up to the newest manifest present; every part is streamed to a file while its SHA-256 is computed (a damaged copy is
     * skipped if an intact copy with the same name exists); then the newest snapshot and later deltas are reviewed and applied in
     * order through the normal restore (installation check, duplicate prevention, journal). Nothing changes if any step fails.
     * Authority and credentials are never part of it: the phone pairs afresh, and the archive moves with it when it does.
     */
    fun recover(svc: DriveService, archiveId: String, recoveryKey: String, dir: File, confirmInstallation: (RecoveryRepository.Review) -> Boolean): String {
        val folder = svc.folder(archiveId, svc.folder(ArchiveFormat.ROOT, null))
        val files = svc.list(folder)
        // Drive may hold more than one keyring (a new key was made but the old one is not removed yet): any of them may match the key typed.
        val rings = files.filter { it.name == "keyring.json" }.mapNotNull { readSmall(svc, it)?.let { b -> String(b) } }
        if (rings.isEmpty()) return "No keyring in this archive."
        val parsed = rings.mapNotNull { t -> runCatching { ArchiveKeys.Keyring.of(JSONObject(t)) }.getOrNull() }
        if (parsed.isEmpty()) return "The keyring of this archive is damaged."
        val (ring, key) = parsed.firstNotNullOfOrNull { r -> ArchiveKeys.unwrap(r, recoveryKey)?.let { r to it } } ?: return "That recovery key does not open this archive."
        val manifestFiles = files.filter { ArchiveFormat.manifestSeq(it.name) != null }
        val manifests = manifestFiles.mapNotNull { f -> readSmall(svc, f)?.let { String(it) } }.mapNotNull { t -> ArchiveFormat.open(t, key)?.let { it to t } }
        val highest = manifestFiles.maxOfOrNull { ArchiveFormat.manifestSeq(it.name)!! } ?: 0
        val plan = ArchiveFormat.restorePlan(manifests, highest)
            ?: return "The archive is incomplete or its newest record is damaged (no snapshot, a gap, or two different records). Nothing was restored."
        dir.mkdirs()
        val staged = ArrayList<File>()
        try {
            for (e in plan) {
                val target = File(dir, "recover-" + e.name)
                val good = files.filter { it.name == e.name }.any { f ->
                    val h = HashingOutputStream(target.outputStream().buffered(64 * 1024))
                    runCatching { h.use { svc.download(f.id, it) } }.getOrElse { if (it is DriveAuthRevoked) throw it }
                    h.sha256() == e.sha256 && h.count == e.bytes
                }
                if (!good) return if (files.none { it.name == e.name }) "A part of the archive is missing. Nothing was restored." else "A part of the archive is corrupted. Nothing was restored."
                staged += target
            }
            val lookup: (String) -> ByteArray? = { if (it == ring.keyId) key else null }
            val reviews = staged.map { RecoveryRepository.review(it, null, lookup) }
            reviews.firstOrNull { !it.ok }?.let { return it.summary() }
            if (!confirmInstallation(reviews.first())) return "Restore cancelled."
            var added = 0L
            staged.zip(reviews).forEach { (f, r) -> added += RecoveryRepository.apply(f, null, r, lookup).added.values.sum() }
            val db = RecoveryRepository.database()
            db?.let { runCatching { ChangeCapture.install(it.openHelper.writableDatabase) } }
            // Final acceptance item 1: the archive continues only where its authenticated manifests say it belongs. Restoring the data
            // was the owner's confirmed choice; continuing someone else's archive from a phone of this installation is not.
            val archiveInstallation = manifests.filter { it.first.seq == highest }.firstNotNullOfOrNull { it.first.installation }
            val here = scope()
            if (here.startsWith("inst-") && archiveInstallation != here) {
                refreshStatus()
                return "Recovered ${plan.size} archive parts ($added rows). This backup belongs to another installation, so it is not continued here; " +
                    "set up backups for this installation. Pair this phone again to get authority; keys are not part of a backup."
            }
            check(Store.secureSet(k("key"), java.util.Base64.getEncoder().encodeToString(key))) { "secure storage is not available" }   // audit A32
            STRINGS.forEach { Store.quiet(k(it), "") }; LONGS.forEach { Store.quiet(k(it), 0L) }
            Store.quiet(k("id"), archiveId); Store.quiet(k("keyring"), ring.json().toString()); Store.quiet("archive_owner_scope", here)
            Store.quiet(k("installation"), archiveInstallation ?: ""); Store.quiet(ADOPT_REFUSED, "")
            // Final acceptance item 2: nothing on this phone counts as archived yet — neither what was already here nor what was written
            // during the restore. The chain continues from the archive's newest record, but "verified through" stays empty and
            // change-capture entries are kept, until this phone's own next archive, a full snapshot, has been verified.
            Store.quiet(k("seq"), highest.toLong()); Store.quiet(CAPTURE_GAP, true)
            refreshStatus()
            return "Recovered ${plan.size} archive parts ($added rows). A full backup of this phone follows before older data may be pruned. " +
                "Pair this phone again to get authority; keys are not part of a backup."
        } finally { staged.forEach { it.delete() }; dir.listFiles()?.filter { it.name.startsWith("recover-") }?.forEach { it.delete() } }
    }
}
