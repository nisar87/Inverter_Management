package pk.nisar.solarmaster.core

import pk.nisar.solarmaster.data.Store

/** One setting change sent from this app. [verified] means the inverter showed the new value afterwards. */
data class Change(val time: Long, val key: String, val label: String, val from: String, val to: String, val verified: Boolean)

/** Stored as plain text lines so it can be tested without Android: fields split by \u001f, entries by newline. */
object ChangeLog {
    private const val SEP = '\u001f'
    private const val MAX = 100

    fun encode(list: List<Change>): String = list.take(MAX).joinToString("\n") {
        listOf(it.time, clean(it.key), clean(it.label), clean(it.from), clean(it.to), if (it.verified) 1 else 0).joinToString(SEP.toString())
    }

    fun decode(text: String): List<Change> = text.lines().filter { it.isNotBlank() }.mapNotNull { line ->
        val p = line.split(SEP)
        if (p.size < 6) return@mapNotNull null
        val t = p[0].toLongOrNull() ?: return@mapNotNull null
        Change(t, p[1], p[2], p[3], p[4], p[5] == "1")
    }

    private fun clean(s: String) = s.replace(SEP, ' ').replace('\n', ' ')

    fun all(): List<Change> = decode(Store.s("change_log", ""))

    fun add(c: Change) = Store.set("change_log", encode(listOf(c) + all()))

    /** The value to go back to, if [c] is still what the inverter has. */
    fun canUndo(c: Change, currentValue: String?): Boolean = c.verified && currentValue != null && currentValue == c.to && c.from != c.to
}
