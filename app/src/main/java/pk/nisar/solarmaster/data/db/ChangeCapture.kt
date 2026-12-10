package pk.nisar.solarmaster.data.db

import androidx.sqlite.db.SupportSQLiteDatabase
import pk.nisar.solarmaster.data.RecoveryRepository

/**
 * LAI-FINAL-04: what changed since the last verified archive, independent of the rows' own timestamps.
 *
 * Every table the archive carries has an AFTER INSERT and an AFTER UPDATE trigger that appends (table, rowid) to `archive_change`.
 * An incremental archive therefore holds exactly the rows inserted or corrected since the previous one: readings imported years
 * after they were measured, knowledge revisions whose status changed, consultations answered later, re-made daily summaries.
 * Deletions are not captured on purpose: the archive is the permanent copy, and pruning local raw data must not remove it there.
 *
 * The triggers are created when the database opens (also for databases created before schema 17); [install] reports whether any had
 * to be created, because changes made before that moment were not captured and the next archive must then be a full snapshot.
 */
object ChangeCapture {
    val tables: List<String> get() = RecoveryRepository.TABLES

    fun install(sql: SupportSQLiteDatabase): Boolean {
        val existing = sql.query("SELECT name FROM sqlite_master WHERE type = 'trigger' AND name LIKE 'archive_%'").use { c ->
            buildSet { while (c.moveToNext()) add(c.getString(0)) } }
        var created = false
        for (t in tables) for ((tag, op) in listOf("ins" to "INSERT", "upd" to "UPDATE")) {
            val name = "archive_${tag}_$t"
            if (name in existing) continue
            sql.execSQL("CREATE TRIGGER IF NOT EXISTS `$name` AFTER $op ON `$t` BEGIN INSERT INTO archive_change (tbl, rid) VALUES ('$t', NEW.rowid); END")
            created = true
        }
        return created
    }

    fun maxSeq(sql: SupportSQLiteDatabase): Long = sql.query("SELECT IFNULL(MAX(seq), 0) FROM archive_change").use { it.moveToFirst(); it.getLong(0) }

    /** The rows of [table] changed in (from, to]. */
    fun where(table: String, from: Long, to: Long) = "rowid IN (SELECT rid FROM archive_change WHERE tbl = '$table' AND seq > $from AND seq <= $to)"

    fun delta(from: Long, to: Long): Map<String, String> = tables.associateWith { where(it, from, to) }

    /** Entries every consumer has used (the archive and retention). */
    fun trim(sql: SupportSQLiteDatabase, upTo: Long) { if (upTo > 0) sql.execSQL("DELETE FROM archive_change WHERE seq <= $upTo") }
}
