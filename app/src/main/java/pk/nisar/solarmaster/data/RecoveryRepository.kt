package pk.nisar.solarmaster.data

import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import pk.nisar.solarmaster.core.RecoveryPackage
import pk.nisar.solarmaster.core.RecoveryStream
import pk.nisar.solarmaster.data.db.BillRecord
import pk.nisar.solarmaster.data.db.History
import pk.nisar.solarmaster.data.db.HistoryDatabase
import java.io.*

/**
 * FINAL-03: the owner's comprehensive recovery package. Run off the main thread.
 *
 * Contents: minute telemetry with its source identities, breaker readings, the meter ledger, daily totals with their inverter tags,
 * confirmed bills, maintenance, the equipment book, load and pump evidence, decision history, battery calibration and forecast
 * history, and portable configuration. Never contains a credential, lease, approval, pairing, TLS anchor, pending command, account
 * identity or local credential digest.
 *
 * Restoring is two passes over the same file: a full validation that changes nothing and produces a [Review] (counts, conflicts,
 * installation mismatch), then — only after the owner confirms — one Room transaction for every database row, followed by the
 * settings. A restore journal makes an interruption visible and safe to repeat; rows already present are never duplicated or
 * replaced. Restored bills carry no confirming authority, so on a linked phone they are held for review and never uploaded.
 */
object RecoveryRepository {
    const val FORMAT = 3
    const val MAX_FILE_BYTES = 512L * 1024 * 1024

    /** Tables restored as rows. Excluded on purpose: inverter_operation (commands), bill_authority, bill_meter_identity (account). */
    val TABLES = listOf("history_source", "telemetry", "breaker", "meter_journal", "maintenance_event", "load_sample", "pump_training",
        "pump_episode", "demand_event", "decision", "equipment_asset", "equipment_record",
        // LAI-01: permanent experience, knowledge, AI consultations and equipment profiles travel with the installation.
        "experience_episode", "knowledge_item", "ai_consultation", "equipment_profile",
        // LAI-FINAL-05: permanent daily summaries (re-made when late or corrected readings arrive).
        "daily_summary")
    /** On a linked phone these come from the installation's server, so a package never overrides them there. */
    val SERVER_OWNED = setOf("maintenance_event", "equipment_asset", "equipment_record")

    /** Evidence kept in settings: battery calibration, forecast and decision-outcome history, weather archive, system profile. */
    private val EVIDENCE_PREFIXES = listOf("battery_anchor_v", "battery_recovery_anchor_v", "forecast_issued_v", "grid_forecast_issued_v",
        "sunset_path_issued_v", "weather_archive", "plan_outcomes_", "whole_house_history_", "shared_reports_", "sp_")
    private val EVIDENCE_EXACT = setOf("lat", "lon", "weather_consent", "weather_confirmed_site", "weather_training_from")
    private val NEVER = Regex("(?i).*(token|key|secret|pass|pin|lease|grant|approv|pair|tls|credential|cookie|cmd|command|pending|outbox|install_member|server_url|device_id|account).*")
    fun evidencePref(key: String, value: Any?): Boolean = !NEVER.matches(key) && (key in EVIDENCE_EXACT || EVIDENCE_PREFIXES.any { key.startsWith(it) }) &&
        (value is Boolean || value is Int || value is Long || value is Float || (value is String && value.length <= 4 * 1024 * 1024))

    private const val JOURNAL = "recovery_restore_journal"
    /** The database used; tests substitute an in-memory one. */
    @Volatile internal var database: () -> HistoryDatabase? = { History.meterDatabase() }

    // ---------------------------------------------------------------- export

    fun create(out: Writer, passphrase: CharArray, now: Long = System.currentTimeMillis()): Map<String, Long> =
        write(RecoveryStream.SealOutput(out, passphrase, now), now)

    /** LAI-08/09: the same content sealed with the automatic archive key (see [pk.nisar.solarmaster.core.ArchiveKeys]). */
    fun createArchive(out: Writer, archiveKey: ByteArray, now: Long = System.currentTimeMillis(), delta: Map<String, String>? = null): Map<String, Long> =
        write(RecoveryStream.SealOutput.withKey(out, archiveKey, pk.nisar.solarmaster.core.ArchiveKeys.keyId(archiveKey), now), now, delta)

    /**
     * LAI-08: [delta] limits each table to rows changed since the previous archive (a SQL condition per table); tables without a
     * condition are written whole. Restoring a full snapshot and then every later delta reproduces the database.
     */
    private fun write(sealed: RecoveryStream.SealOutput, now: Long, delta: Map<String, String>? = null): Map<String, Long> {
        val db = database()
        val w = RecoveryStream.RecordWriter(sealed)
        w.use { rw ->
            rw.write("manifest", JSONObject().put("format", FORMAT).put("createdAtMs", now).put("schema", db?.openHelper?.readableDatabase?.version ?: 0)
                .put("delta", delta != null)
                .put("installation", DeviceLinkRepository.tlsAnchor()?.installation ?: JSONObject.NULL)
                .put("inverter", EquipmentIdentity.current(EquipmentIdentity.INVERTER) ?: JSONObject.NULL)
                .put("breaker", EquipmentIdentity.current(EquipmentIdentity.BREAKER) ?: JSONObject.NULL))
            for ((k, v) in Store.allPrefs().toSortedMap()) {
                if (v == null) continue
                val kind = when { NEVER.matches(k) -> continue; pk.nisar.solarmaster.core.Backup.portableValue(k, v) -> "config"; evidencePref(k, v) -> "evidence"; else -> continue }
                rw.write("pref", JSONObject().put("k", k).put("kind", kind).put("type", typeOf(v)).put("v", if (v is Float) v.toDouble() else v))
            }
            for (d in Store.daysSnapshot().sortedBy { it.date }) {
                val j = JSONObject(pk.nisar.solarmaster.core.Backup.encode(emptyMap(), listOf(d)).lines()[1].let { mapOf("line" to it) })
                rw.write("day", j.put("tag", Store.dayTag(d.date) ?: JSONObject.NULL))
            }
            // LAI-08: one consistent snapshot of the database: every table is read inside one transaction, so rows written while the
            // export runs are either all in it or all out of it (never a torn copy of the live file or its write-ahead log).
            val snap = db?.openHelper?.writableDatabase
            snap?.beginTransactionNonExclusive()
            try {
            db?.bills()?.pendingAfter(0, 100_000).orEmpty().forEach { b ->
                rw.write("bill", JSONObject().put("meter", b.meter).put("revision", b.revision).put("savedAt", b.savedAt).put("provenance", b.provenance)
                    .put("details", JSONObject(RoomSyncStore.detailsOf(b.details).mapValues { it.value ?: JSONObject.NULL })))
            }
            if (db != null) {
                val sql = db.openHelper.readableDatabase
                for (t in TABLES) {
                    val cols = columns(sql, t)
                    rw.write("table", JSONObject().put("table", t).put("columns", JSONArray(cols)))
                    sql.query("SELECT * FROM `$t`" + (delta?.get(t)?.let { " WHERE $it" } ?: "")).use { c ->
                        while (c.moveToNext()) {
                            val a = JSONArray()
                            for (i in cols.indices) a.put(cell(c, i, t, cols[i]))
                            rw.write("row", JSONObject().put("table", t).put("v", a))
                        }
                    }
                }
            }
            } finally { snap?.endTransaction() }
        }
        return w.counts
    }

    private fun typeOf(v: Any) = when (v) { is Boolean -> "B"; is Int -> "I"; is Long -> "L"; is Float -> "F"; else -> "S" }
    private fun cell(c: Cursor, i: Int, table: String, col: String): Any = when {
        table == "history_source" && col == "credentialRef" -> JSONObject.NULL        // a local digest; never leaves the phone
        else -> when (c.getType(i)) {
            Cursor.FIELD_TYPE_NULL -> JSONObject.NULL
            Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
            Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i)
            Cursor.FIELD_TYPE_BLOB -> JSONObject().put("b64", java.util.Base64.getEncoder().encodeToString(c.getBlob(i)))
            else -> c.getString(i)
        }
    }
    private fun columns(sql: SupportSQLiteDatabase, t: String): List<String> =
        sql.query("PRAGMA table_info(`$t`)").use { c -> buildList { while (c.moveToNext()) add(c.getString(c.getColumnIndexOrThrow("name"))) } }
    private fun autoId(sql: SupportSQLiteDatabase, t: String): Boolean = sql.query("PRAGMA table_info(`$t`)").use { c ->
        var pks = 0; var idPk = false
        while (c.moveToNext()) { val pk = c.getInt(c.getColumnIndexOrThrow("pk")); if (pk > 0) { pks++; if (c.getString(c.getColumnIndexOrThrow("name")) == "id") idPk = true } }
        pks == 1 && idPk
    }

    // ---------------------------------------------------------------- review (validation only)

    data class Review(val ok: Boolean, val problem: String?, val createdAtMs: Long?, val counts: Map<String, Long>, val tableRows: Map<String, Long>,
                      val unknownTables: Set<String>, val columnMismatch: Set<String>, val installationMismatch: Boolean, val inverterMismatch: Boolean,
                      val skippedOnLinkedPhone: Set<String>, val schema: Int?,val knowledgeConflicts:Map<String,Long> = emptyMap()) {
        fun summary(): String = if (!ok) buildString {
            append(problem ?: "The file could not be read.")
            if(knowledgeConflicts.isNotEmpty())append(" ").append(knowledgeConflicts.entries.joinToString(", "){it.value.toString()+" "+label(it.key)}).append(". Keep both recovery copies for review.")
            append(" Nothing was changed.")
        } else buildString {
            append("This package holds ${counts["pref"] ?: 0} settings, ${counts["day"] ?: 0} days, ${counts["bill"] ?: 0} bills and ")
            append(tableRows.entries.filter { it.value > 0 }.joinToString(", ") { "${it.value} ${label(it.key)}" }.ifEmpty { "no history rows" }).append(".")
            if (installationMismatch) append(" It was made for ANOTHER installation: readings are kept as unverified history and settings are not applied.")
            if (inverterMismatch) append(" It names a different inverter: its days and readings are kept but not trusted for learning until you confirm them.")
            if (skippedOnLinkedPhone.isNotEmpty()) append(" Maintenance and the equipment book come from your installation's server on this phone, so they are not restored here.")
            if (columnMismatch.isNotEmpty()) append(" Some history was saved by a different app version and is skipped: ${columnMismatch.joinToString { label(it) }}.")
            append(" Nothing already on this phone is replaced. No keys, approvals or pending commands are restored.")
        }
    }
    private fun label(t: String) = when (t) { "telemetry" -> "minute readings"; "breaker" -> "breaker readings"; "meter_journal" -> "meter ledger entries"
        "maintenance_event" -> "maintenance records"; "decision" -> "decisions"; "equipment_asset" -> "equipment items"; "equipment_record" -> "equipment records"
        "history_source" -> "reading sources"; "load_sample" -> "load samples"; "pump_training" -> "pump training readings"; "pump_episode" -> "pump episodes"
        "demand_event" -> "demand events"; "knowledge_item" -> "knowledge revisions"; "experience_episode" -> "decision episodes"
        "ai_consultation" -> "AI consultation records"; "equipment_profile" -> "equipment profiles"; else -> t }

    fun review(file: File, passphrase: CharArray?, archiveKey: ((String) -> ByteArray?)? = null): Review {
        fun fail(why: String) = Review(false, why, null, emptyMap(), emptyMap(), emptySet(), emptySet(), false, false, emptySet(), null)
        if (file.length() > MAX_FILE_BYTES) return fail("The file is larger than ${MAX_FILE_BYTES / (1024 * 1024)} MB.")
        val db = database()
        val sql = db?.openHelper?.readableDatabase
        val current = TABLES.associateWith { t -> sql?.let { columns(it, t) } }
        var created: Long? = null; var schema: Int? = null; var inst: String? = null; var inv: String? = null
        val rows = LinkedHashMap<String, Long>(); val unknown = HashSet<String>(); val mismatch = HashSet<String>()
        val conflicts=LinkedHashMap<String,Long>()
        var declared: Map<String, List<String>> = emptyMap()
        val counts = try {
            BufferedReader(InputStreamReader(FileInputStream(file), Charsets.UTF_8), 64 * 1024).use { br ->
                RecoveryStream.RecordReader(RecoveryStream.OpenInput(br, passphrase, archiveKey)).forEach { t, j ->
                    when (t) {
                        "manifest" -> { require(j.getInt("format") == FORMAT); created = j.getLong("createdAtMs"); schema = j.optInt("schema")
                            inst = j.optString("installation").takeIf { !j.isNull("installation") }; inv = j.optString("inverter").takeIf { !j.isNull("inverter") } }
                        "pref" -> { val k = j.getString("k"); require(k.length <= 128 && !NEVER.matches(k)); require(j.getString("kind") in setOf("config", "evidence")) }
                        "day" -> require(j.getString("line").length < 2048 && (j.isNull("tag") || Regex("[a-f0-9]{32}").matches(j.getString("tag"))))
                        "bill" -> { require(j.getInt("meter") in 0..1 && j.getInt("revision") in 1..100_000); RoomSyncStore.detailsFrom(j.getJSONObject("details").let { d ->
                            d.keys().asSequence().associateWith { k -> d.get(k).takeIf { it != JSONObject.NULL } } }) }
                        "table" -> { val name = j.getString("table"); val cols = j.getJSONArray("columns").let { a -> (0 until a.length()).map { a.getString(it) } }
                            declared = declared + (name to cols)
                            if (name !in TABLES) unknown += name else if (current[name] != null && current[name] != cols) mismatch += name }
                        "row" -> { val name = j.getString("table"); require(name in declared.keys)
                            val v=j.getJSONArray("v");val cols=declared.getValue(name)
                            require(v.length()==cols.size);rows[name]=(rows[name]?:0)+1
                            // Check the same immutable identity fields that apply() checks inside its
                            // transaction. No records, settings or recovery markers are written.
                            if(sql!=null&&name in historicalTables&&name !in mismatch&&!(DeviceLinkRepository.member&&name in SERVER_OWNED)){
                                val keys=NATURAL.getValue(name).first
                                val keyValues=keys.map{key->v.get(cols.indexOf(key)).takeIf{it!=JSONObject.NULL}}
                                require(keyValues.all{it!=null})
                                val values=(0 until v.length()).map{v.get(it).takeIf{x->x!=JSONObject.NULL}}
                                try{verifyHistoricalIdentity(sql,name,cols,values,keys.joinToString(" AND "){it+" = ?"},keyValues)}
                                catch(_:KnowledgeIdentityConflict){conflicts[name]=(conflicts[name]?:0)+1}
                            }
                        }
                        else -> error("unknown record")
                    }
                }
            }
        } catch (e: IOException) {
            return fail(if (e.message?.contains("passphrase") == true || e.message == "damaged") "Wrong passphrase, or the file was changed or cut short." else "The file is damaged or incomplete.")
        } catch (e: Exception) { return fail("The file is not a recovery package this version can read.") }
        val here = DeviceLinkRepository.tlsAnchor()?.installation
        val hereInv = EquipmentIdentity.current(EquipmentIdentity.INVERTER)
        return Review(conflicts.isEmpty(),if(conflicts.isEmpty())null else "Restore blocked: historical knowledge identities disagree with this phone.",
            created,counts,rows,unknown,mismatch,inst!=null&&here!=null&&inst!=here,
            inv!=null&&hereInv!=null&&inv!=hereInv,if(DeviceLinkRepository.member)SERVER_OWNED.filter{(rows[it]?:0)>0}.toSet() else emptySet(),
            schema,conflicts.toMap())
    }

    // ---------------------------------------------------------------- apply

    data class Applied(val settings: Int, val days: Int, val bills: Int, val billsHere: Int, val added: Map<String, Long>, val present: Map<String, Long>) {
        fun summary(): String {
            val total = added.values.sum()
            val parts = listOfNotNull(settings.takeIf { it > 0 }?.let { "$it settings" }, days.takeIf { it > 0 }?.let { "$it days" },
                bills.takeIf { it > 0 }?.let { "$it bills" }, total.takeIf { it > 0 }?.let { "$it history rows" })
            val head = if (parts.isEmpty()) "Everything in the package was already on this phone." else "Restored " + parts.joinToString(", ") + "."
            val kept = present.values.sum() + billsHere
            return head + (if (kept > 0) " $kept items were already here and were kept unchanged." else "")
        }
    }

    /** Applies a package that [review] accepted. The owner's confirmation is the caller's job. Safe to repeat after an interruption. */
    @Synchronized fun apply(file: File, passphrase: CharArray?, review: Review, archiveKey: ((String) -> ByteArray?)? = null): Applied {
        require(review.ok)
        val db = database() ?: error("history unavailable")
        Store.quiet(JOURNAL, JSONObject().put("startedAt", System.currentTimeMillis()).put("package", review.createdAtMs ?: 0).toString())
        val prefs = ArrayList<JSONObject>(); val days = ArrayList<Pair<DayUsage, String?>>()
        val added = LinkedHashMap<String, Long>(); val present = LinkedHashMap<String, Long>()
        var bills = 0; var billsHere = 0
        val sql = db.openHelper.writableDatabase
        val trustSources = !review.installationMismatch && !review.inverterMismatch
        stmts.clear()
        db.runInTransaction(Runnable {
            var declared: Map<String, List<String>> = emptyMap()
            val auto = TABLES.associateWith { autoId(sql, it) }
            BufferedReader(InputStreamReader(FileInputStream(file), Charsets.UTF_8), 64 * 1024).use { br ->
                RecoveryStream.RecordReader(RecoveryStream.OpenInput(br, passphrase, archiveKey)).forEach { t, j ->
                    when (t) {
                        "pref" -> prefs += j
                        "day" -> pk.nisar.solarmaster.core.Backup.decode(pk.nisar.solarmaster.core.Backup.HEADER + "\n" + j.getString("line"))?.days?.firstOrNull()?.let {
                            days += it to (if (j.isNull("tag")) null else j.getString("tag")) }
                        "bill" -> { val details = RoomSyncStore.detailsFrom(j.getJSONObject("details").let { d -> d.keys().asSequence().associateWith { k -> d.get(k).takeIf { it != JSONObject.NULL } } })
                            val dao = db.bills(); val meter = j.getInt("meter"); val rev = j.getInt("revision")
                            if (dao.exact(meter, details.readingDate, rev) != null) billsHere++
                            else { val previous = if (rev > 1) dao.exact(meter, details.readingDate, rev - 1) else null
                                if (rev == 1 || previous != null) { dao.add(BillRecord(meter = meter, revision = rev, previousId = previous?.id, savedAt = j.getLong("savedAt"),
                                    provenance = j.getString("provenance"), details = details)); bills++ } } }
                        "table" -> declared = declared + (j.getString("table") to j.getJSONArray("columns").let { a -> (0 until a.length()).map { a.getString(it) } })
                        "row" -> {
                            val table = j.getString("table")
                            if (table !in TABLES || table in review.columnMismatch || table in review.skippedOnLinkedPhone) return@forEach
                            val cols = declared.getValue(table); val v = j.getJSONArray("v")
                            val values = (0 until v.length()).map { i -> v.get(i).let { x -> when {
                                x == JSONObject.NULL -> null
                                x is JSONObject -> java.util.Base64.getDecoder().decode(x.getString("b64"))
                                table == "history_source" && cols[i] == "continuity" && !trustSources -> "UNVERIFIED"
                                else -> x } } }
                            val inserted = NATURAL[table]?.let { (keys, updated) -> upsertNewer(sql, table, cols, values, keys, updated) }
                                ?: if (auto.getValue(table)) insertByContent(sql, table, cols, values) else insertIgnore(sql, table, cols, values)
                            if (inserted) added[table] = (added[table] ?: 0) + 1 else present[table] = (present[table] ?: 0) + 1
                        }
                    }
                }
            }
        })
        // Settings and day totals after the database commit; repeating them is harmless, and the journal shows if this step was cut off.
        var settings = 0
        if (!review.installationMismatch) {
            val config = LinkedHashMap<String, Any>()
            for (p in prefs) {
                val v: Any = when (p.getString("type")) { "B" -> p.getBoolean("v"); "I" -> p.getInt("v"); "L" -> p.getLong("v"); "F" -> p.getDouble("v").toFloat(); else -> p.getString("v") }
                // Item 7: portable installation knowledge saved under any phone's scope belongs to this installation now.
                val k = PortableKnowledge.family(p.getString("k"))?.let { PortableKnowledge.key(it) } ?: p.getString("k")
                val existing = Store.allPrefs()[k]; if (existing != null && existing != "") continue          // nothing already on this phone is replaced
                if (p.getString("kind") == "config") { if (pk.nisar.solarmaster.core.Backup.portableValue(k, v)) { config[k] = v; settings++ } }
                else if (evidencePref(k, v)) { Store.restoreEvidence(k, v); settings++ }
            }
            Store.restorePrefs(config)
        }
        val tags = days.mapNotNull { (d, tag) -> tag?.takeIf { !review.inverterMismatch && !review.installationMismatch }?.let { d.date to it } }.toMap()
        val newDays = days.map { it.first }.filter { Store.daysSnapshot().none { e -> e.date == it.date } }
        Store.putDays(newDays) { tags[it] }
        Store.quiet(JOURNAL, "")
        Store.bump()
        return Applied(settings, newDays.size, bills, billsHere, added, present)
    }

    /** A restore that started and did not finish; repeating it is safe. */
    fun interrupted(): Boolean = Store.s(JOURNAL, "").isNotEmpty()

    private fun bind(values: List<Any?>): Array<Any?> = values.map { if (it is Int) it.toLong() else it }.toTypedArray()
    /**
     * Rows that evolve under a natural key (an episode gains its outcome, a knowledge revision its evidence, a consultation its reply,
     * a profile its learned values): the newer copy by its update time wins and the row is never duplicated. Older copies are kept out.
     */
    private val NATURAL = mapOf("experience_episode" to (listOf("episodeKey") to "updatedAt"), "knowledge_item" to (listOf("knowledgeKey", "revision") to "updatedAt"),
        "ai_consultation" to (listOf("requestKey") to "answeredAt|createdAt"), "equipment_profile" to (listOf("epochId") to "updatedAt"),
        "daily_summary" to (listOf("date") to "updatedAt|createdAt"))

    /**
     * LAI-FINAL-06: states that never go backwards, whatever the timestamps say. A contradicted, rejected or retired knowledge revision
     * stays so; an observed or verified episode never returns to pending; an answered consultation never returns to pending; a retired
     * equipment epoch never becomes active again. A stale copy from an old backup, a previous controller or a phone with a wrong clock
     * therefore cannot resurrect what was later found wrong.
     */
    private val TERMINAL = mapOf("knowledge_item" to ("status" to setOf("CONTRADICTED", "REJECTED", "RETIRED")),
        "experience_episode" to ("outcomeStatus" to setOf("OBSERVED", "VERIFIED", "NOT_COMPARABLE", "EXPIRED")),
        "ai_consultation" to ("validation" to setOf("ACCEPTED_AS_HYPOTHESIS", "REJECTED", "UNAVAILABLE", "RECOVERED_REVIEW", "RECEIPT_RECORDED", "DUPLICATE_RECEIPT", "DEFERRED")))
    private fun regresses(sql: SupportSQLiteDatabase, t: String, cols: List<String>, values: List<Any?>, where: String, keyValues: List<Any?>): Boolean {
        if (t == "equipment_profile") {
            val ri = cols.indexOf("retiredAt"); if (ri < 0 || values[ri] != null) return false
            return sql.query("SELECT retiredAt FROM `$t` WHERE $where LIMIT 1", bind(keyValues)).use { c -> c.moveToFirst() && !c.isNull(0) }
        }
        val (col, terminal) = TERMINAL[t] ?: return false
        val i = cols.indexOf(col); if (i < 0) return false
        val incoming = values[i] as? String
        if (incoming in terminal) return false
        return sql.query("SELECT `$col` FROM `$t` WHERE $where LIMIT 1", bind(keyValues)).use { c -> c.moveToFirst() && c.getString(0) in terminal }
    }

    /** Inserts, or replaces the existing row with the same natural key when this copy is newer. Returns true when anything changed. */
    /** A row's time: the first non-null of the listed columns ("answeredAt|createdAt": a consultation changes when it is answered). */
    private fun timeSql(updated: String) = updated.split("|").let { c -> if (c.size == 1) "`${c[0]}`" else "COALESCE(${c.joinToString { "`$it`" }})" }
    private val historicalTables=setOf("experience_episode","knowledge_item","ai_consultation","equipment_profile")
    private val revisionIdentity=listOf("scope","equipmentEpoch","topic","statement","parameters","applicability","origin","createdAt")
    private fun normalizedValue(v:Any?):Any?=when(v){
        null,JSONObject.NULL->null
        is Boolean->v
        is Number->v.toDouble()
        is JSONObject->v.keys().asSequence().associateWith{normalizedValue(v.get(it))}
        is JSONArray->(0 until v.length()).map{normalizedValue(v.get(it))}
        else->v
    }
    private fun sameCell(a:Any?,b:Any?):Boolean {
        fun n(v:Any?)=if(v is Boolean)if(v)1.0 else 0.0 else normalizedValue(v)
        return n(a)==n(b)
    }
    private fun sameProvenance(a:Any?,b:Any?):Boolean {
        if(sameCell(a,b))return true
        return runCatching{
            val x=JSONObject(a as String);val y=JSONObject(b as String)
            x.remove("statusNote");y.remove("statusNote")
            normalizedValue(x)==normalizedValue(y)
        }.getOrDefault(false)
    }
    internal class KnowledgeIdentityConflict:IllegalStateException("Existing knowledge identity or original revision differs; explicit reconciliation required")
    /** A conflicting natural key must not win on a wall-clock timestamp.
     * A conflicting archive restore rolls back instead of rewriting history. */
    private fun verifyHistoricalIdentity(sql:SupportSQLiteDatabase,t:String,cols:List<String>,values:List<Any?>,
        where:String,keyValues:List<Any?>){
        if(t !in historicalTables)return
        val check=(listOf("installation")+(if(t=="knowledge_item")revisionIdentity+"provenance" else emptyList())).filter{it in cols}
        if(check.isEmpty())return
        sql.query("SELECT "+check.joinToString(",")+" FROM "+t+" WHERE "+where+" LIMIT 1",bind(keyValues)).use{c->
            if(c.moveToFirst())check.forEachIndexed{i,k->
                val old=cell(c,i,t,k);val incoming=values[cols.indexOf(k)]
                val same=if(k=="provenance")sameProvenance(old,incoming) else sameCell(old,incoming)
                if(!same)throw KnowledgeIdentityConflict()
            }
        }
    }

    private fun upsertNewer(sql: SupportSQLiteDatabase, t: String, cols: List<String>, values: List<Any?>, keys: List<String>, updated: String): Boolean {
        val ki = keys.map { cols.indexOf(it) }; val ui = updated.split("|").map { cols.indexOf(it) }
        if (ki.any { it < 0 } || ui.any { it < 0 }) return insertIgnore(sql, t, cols, values)
        val where = keys.joinToString(" AND ") { "`$it` = ?" }
        val existing = sql.query("SELECT ${timeSql(updated)} FROM `$t` WHERE $where LIMIT 1", bind(ki.map { values[it] })).use { c -> if (c.moveToFirst()) c.getLong(0) else null }
        val incoming = ui.firstNotNullOfOrNull { (values[it] as? Number)?.toLong() } ?: return false
        if(existing!=null)verifyHistoricalIdentity(sql,t,cols,values,where,ki.map{values[it]})
        if (existing != null && existing >= incoming) return false
        if (existing != null && regresses(sql, t, cols, values, where, ki.map { values[it] })) return false
        val data = cols.indices.filter { cols[it] != "id" }
        if (existing == null) {
            val st = stmts.getOrPut("n|$t|$cols") { sql.compileStatement("INSERT INTO `$t` (${data.joinToString { "`${cols[it]}`" }}) VALUES (${data.joinToString { "?" }})") }
            st.clearBindings(); bindAll(st, data.map { values[it] }); st.executeInsert(); return true
        }
        val set = data.filter { cols[it] !in keys }
        val st = stmts.getOrPut("u|$t|$cols") { sql.compileStatement("UPDATE `$t` SET ${set.joinToString { "`${cols[it]}` = ?" }} WHERE $where") }
        st.clearBindings(); bindAll(st, set.map { values[it] } + ki.map { values[it] }); st.executeUpdateDelete(); return true
    }

    private val stmts = HashMap<String, androidx.sqlite.db.SupportSQLiteStatement>()

    /** LAI-11: applies one replicated knowledge row (column name -> value) with the same newest-wins rule as a restore. */
    internal class KnowledgeScopeConflict: IllegalStateException("Knowledge row belongs to another installation or collides with its history")

    @Synchronized internal fun upsertJson(db: HistoryDatabase, table: String, row: JSONObject,installation:String?=null): Boolean {
        val (keys, updated) = NATURAL[table] ?: return false
        val sql = db.openHelper.writableDatabase
        val cols = columns(sql, table).filter { it != "id" && row.has(it) }
        if (keys.any { it !in cols } || updated.split("|").any { it !in cols }) {
            require(installation==null){"Incomplete scoped knowledge row"}
            return false
        }
        fun write():Boolean{
            if(installation!=null){
                if(row.opt("installation")!=installation)throw KnowledgeScopeConflict()
                // A historical natural key may collide with another installation in a legacy DB.
                // Keep both sources of evidence intact rather than overwriting the local record.
                val where=keys.joinToString(" AND "){it+" = ?"}
                val other=sql.query("SELECT installation FROM "+table+" WHERE "+where+" LIMIT 1",bind(keys.map{row.get(it)})).use{c->
                    c.moveToFirst()&&(c.isNull(0)||c.getString(0)!=installation)
                }
                if(other)throw KnowledgeScopeConflict()
            }
            stmts.clear()
            return upsertNewer(sql, table, cols, cols.map { c -> row.get(c).takeIf { it != JSONObject.NULL }.let { if (it is Boolean) (if (it) 1L else 0L) else it } }, keys, updated)
        }
        return if(installation==null)write() else db.runInTransaction(java.util.concurrent.Callable<Boolean>{write()})
    }

    /** A stable key matches the exact natural key sent to the server. */
    internal fun knowledgeKey(table:String,row:JSONObject):String=when(table){
        "experience_episode"->row.getString("episodeKey")
        "knowledge_item"->row.getString("knowledgeKey")+"@"+row.getInt("revision")
        "ai_consultation"->row.getString("requestKey")
        "equipment_profile"->row.getString("epochId")
        "daily_summary"->row.getString("date")
        else->error("Unknown portable table")
    }
    /** LAI-11: strict lexicographic keyset pagination, with the timestamp's ties ordered by natural key.
     * The optional key permits existing inclusive-time readers. */
    internal fun changedRows(db: HistoryDatabase, table: String, since: Long, limit: Int, afterKey:String?=null,installation:String?=null): List<Pair<Long, JSONObject>> {
        val (keys, updated) = NATURAL[table] ?: return emptyList()
        require(limit in 1..1000)
        val sql = db.openHelper.readableDatabase
        val cols = columns(sql, table)
        val time = timeSql(updated)
        val key=keys.joinToString(" || '@' || "){ "CAST("+it+" AS TEXT)" }
        val where=if(afterKey==null) "$time >= ?" else "($time > ? OR ($time = ? AND ($key) COLLATE BINARY > ?))"
        val args=if(afterKey==null) arrayOf<Any>(since) else arrayOf<Any>(since,since,afterKey)
        val scopeClause=if(installation==null) "" else {require("installation" in cols);" AND installation = ?"}
        val bindArgs: Array<Any> = if(installation==null)args else args.toList().plus(installation).toTypedArray()
        return sql.query("SELECT * FROM "+table+" WHERE ("+where+")"+scopeClause+" ORDER BY "+time+", ("+key+") COLLATE BINARY LIMIT "+limit,bindArgs).use { c ->
            buildList { while (c.moveToNext()) { val o = JSONObject(); cols.forEachIndexed { i, col -> if (col != "id") o.put(col, cell(c, i, table, col)) }
                add(updated.split("|").first { !o.isNull(it) }.let { o.getLong(it) } to o) } }
        }
    }
    private fun insertIgnore(sql: SupportSQLiteDatabase, t: String, cols: List<String>, values: List<Any?>): Boolean {
        val st = stmts.getOrPut("i|$t|$cols") { sql.compileStatement("INSERT OR IGNORE INTO `$t` (${cols.joinToString { "`$it`" }}) VALUES (${cols.joinToString { "?" }})") }
        st.clearBindings(); bindAll(st, values); return st.executeInsert() != -1L
    }
    /** Rows with an automatic id: matched by their content, inserted with a new id when absent. */
    private fun insertByContent(sql: SupportSQLiteDatabase, t: String, cols: List<String>, values: List<Any?>): Boolean {
        val idx = cols.indices.filter { cols[it] != "id" }
        val where = idx.joinToString(" AND ") { "`${cols[it]}` IS ?" }
        val exists = sql.query("SELECT 1 FROM `$t` WHERE $where LIMIT 1", bind(idx.map { values[it] })).use { it.moveToFirst() }
        if (exists) return false
        val st = stmts.getOrPut("c|$t|$cols") { sql.compileStatement("INSERT INTO `$t` (${idx.joinToString { "`${cols[it]}`" }}) VALUES (${idx.joinToString { "?" }})") }
        st.clearBindings(); bindAll(st, idx.map { values[it] }); st.executeInsert(); return true
    }
    private fun bindAll(st: androidx.sqlite.db.SupportSQLiteStatement, values: List<Any?>) = values.forEachIndexed { i, v ->
        when (v) { null -> st.bindNull(i + 1); is Long -> st.bindLong(i + 1, v); is Int -> st.bindLong(i + 1, v.toLong()); is Double -> st.bindDouble(i + 1, v)
            is Number -> st.bindDouble(i + 1, v.toDouble()); is ByteArray -> st.bindBlob(i + 1, v); is Boolean -> st.bindLong(i + 1, if (v) 1 else 0); else -> st.bindString(i + 1, v.toString()) } }

    // ---------------------------------------------------------------- format 2 (still readable)

    /** Older single-block packages; same rules: existing data is never replaced and bills are held. */
    fun restoreLegacy(text: String, passphrase: CharArray): String {
        val plain = RecoveryPackage.open(text, passphrase) ?: return "Wrong passphrase, or the file was changed. Nothing was restored."
        val c = RecoveryPackage.decode(plain) ?: return "That file is not a recovery package this version can read. Nothing was restored."
        Store.restorePrefs(c.prefs)
        val tags = RecoveryPackage.restoredTags(c, EquipmentIdentity.current(EquipmentIdentity.INVERTER))
        val newDays = c.days.filter { Store.daysSnapshot().none { e -> e.date == it.date } }
        Store.putDays(newDays) { tags[it] }
        var added = 0; var kept = 0
        History.meterDatabase()?.let { db ->
            db.runInTransaction(Runnable {
                val dao = db.bills()
                for (b in c.bills.sortedWith(compareBy({ it.meter }, { it.details["readingDate"] as? String }, { it.revision }))) {
                    val details = runCatching { RoomSyncStore.detailsFrom(b.details) }.getOrNull() ?: continue
                    if (dao.exact(b.meter, details.readingDate, b.revision) != null) { kept++; continue }
                    val previous = if (b.revision > 1) dao.exact(b.meter, details.readingDate, b.revision - 1) ?: continue else null
                    dao.add(BillRecord(meter = b.meter, revision = b.revision, previousId = previous?.id, savedAt = b.savedAt,
                        provenance = b.provenance, details = details)); added++
                }
            })
        }
        Store.bump()
        val parts = listOfNotNull(c.prefs.size.takeIf { it > 0 }?.let { "$it settings" }, newDays.size.takeIf { it > 0 }?.let { "${newDays.size} days" },
            added.takeIf { it > 0 }?.let { "$it bills" })
        return (if (parts.isEmpty()) "Everything in the file was already on this phone." else "Restored " + parts.joinToString(", ") + ".") +
            (if (kept > 0) " $kept bills were already here." else "")
    }
}
