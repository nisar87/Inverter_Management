package pk.nisar.solarmaster.core

import pk.nisar.solarmaster.data.Setting
import pk.nisar.solarmaster.data.Store

/** A named set of inverter settings (for example "Summer" and "Winter") that can be applied again later. */
data class Profile(val name: String, val values: Map<String, String>)

object Profiles {
    private const val SEP = '\u001f'
    private const val PAIR = '\u001e'

    fun encode(list: List<Profile>): String = list.joinToString("\n") { p ->
        clean(p.name) + SEP + p.values.entries.joinToString(PAIR.toString()) { clean(it.key) + "=" + clean(it.value) }
    }

    fun decode(text: String): List<Profile> = text.lines().filter { it.isNotBlank() }.mapNotNull { line ->
        val i = line.indexOf(SEP)
        if (i <= 0) return@mapNotNull null
        val vals = line.substring(i + 1).split(PAIR).filter { it.contains("=") }.associate { it.substringBefore("=") to it.substringAfter("=") }
        Profile(line.substring(0, i), vals)
    }

    private fun clean(s: String) = s.replace(SEP, ' ').replace(PAIR, ' ').replace('\n', ' ').replace("=", "-")

    /** What differs between the inverter now and a profile: (setting, new value) for each setting that would change. */
    fun diff(current: List<Setting>, p: Profile): List<Pair<Setting, String>> =
        p.values.mapNotNull { (k, v) ->
            val s = current.firstOrNull { it.key == k } ?: return@mapNotNull null
            if (s.value == v || (s.options.isNotEmpty() && v !in s.options)) null else s to v
        }

    fun fromSettings(name: String, current: List<Setting>) = Profile(name.trim(), current.associate { it.key to it.value })

    fun all(): List<Profile> = decode(Store.s("profiles", ""))
    fun save(p: Profile) = Store.set("profiles", encode(all().filter { it.name != p.name } + p))
    fun delete(name: String) = Store.set("profiles", encode(all().filter { it.name != name }))
}
