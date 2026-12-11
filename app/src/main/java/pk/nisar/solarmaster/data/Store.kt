package pk.nisar.solarmaster.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate

/** All persistent state of the app. Simple key/value storage, no database needed. */
object Store {
    private lateinit var p: SharedPreferences
    @Volatile private var sec: SharedPreferences? = null

    /** Incremented on every change so the UI refreshes. */
    val version = MutableStateFlow(0)
    val days = java.util.concurrent.ConcurrentSkipListMap<String, DayUsage>()

    val ready: Boolean get() = ::p.isInitialized

    val secureOk: Boolean get() = sec != null

    @Synchronized
    fun init(ctx: Context) {
        if (ready) return
        val app = ctx.applicationContext
        p = app.getSharedPreferences("solar", Context.MODE_PRIVATE)
        openSecureStorage(app)
        loadDays(); loadDayTags()
        pk.nisar.solarmaster.data.db.History.init(app)
        pk.nisar.solarmaster.data.db.SharedMinuteStorage.init(app)
        pk.nisar.solarmaster.data.db.History.save(days.values.toList())
    }

    /** CP1-04: a new configuration generation, so every derived cache keyed on it is rebuilt (an equipment identity changed). */
    @Synchronized fun newLoadGeneration() {
        val sec = sec ?: return
        check(sec.edit().putString("load_generation", java.util.UUID.randomUUID().toString()).commit())
        bump()
    }

    /** Keep existing encrypted records intact on failure. The legacy plaintext file is read only for migration. */
    @Synchronized fun openSecureStorage(ctx: Context) {
        if (secureOk) return
        val app = ctx.applicationContext
        try {
            val encrypted = EncryptedSharedPreferences.create(
                "solar_secure", MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC), app,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM)
            val legacy = app.getSharedPreferences("solar_secure_fallback", Context.MODE_PRIVATE)
            val oldValues = legacy.all
            val saved = encrypted.all
            if (oldValues.isNotEmpty()) {
                val additions = SecretMigration.missing(saved,oldValues)
                val editor = encrypted.edit()
                for ((k,v) in additions) editor.putString(k,v)
                check(editor.commit())
                check(additions.all { (k,v) -> encrypted.getString(k,null) == v })
                check(legacy.edit().clear().commit())
            }
            sec = encrypted
        } catch (_: Exception) {
            sec = null
        }
        bump()
    }

    fun bump() { version.value = version.value + 1 }

    /** A plain-text view of one stored setting, whatever its type, for the shared preferences. Null when it was never set. */
    fun rawPref(k: String): String? = p.all[k]?.toString()
    /** Writes a text value back in the type the setting already has, or [kind] ('f', 'i', 's') when it was never set. Bad text changes nothing. */
    fun setRawPref(k: String, text: String, kind: Char) {
        when (val old = p.all[k]) {
            is Float -> text.toFloatOrNull()?.let { set(k, it) }
            is Int -> text.toIntOrNull()?.let { set(k, it) }
            is Long -> text.toLongOrNull()?.let { set(k, it) }
            is Boolean -> text.toBooleanStrictOrNull()?.let { set(k, it) }
            is String -> set(k, text)
            null -> when (kind) { 'f' -> text.toFloatOrNull()?.let { set(k, it) }; 'i' -> text.toIntOrNull()?.let { set(k, it) }; 'b' -> text.toBooleanStrictOrNull()?.let { set(k, it) }; else -> set(k, text) }
            else -> {}
        }
    }

    // Private finance proof lives only in encrypted preferences. No fallback,
    // raw account identifiers, shared preferences export, or automatic migration.
    @Synchronized internal fun billingProof(meter:Int):String?{
        require(meter in 0..1)
        return sec?.getString("billing_private_proof_v1_$meter",null)
    }
    @Synchronized internal fun writeBillingProof(meter:Int,value:String,expectedLoad:String,expectedScope:String):Boolean{
        require(meter in 0..1 && value.length<=2048)
        val s=sec ?:return false
        if(loadGeneration()!=expectedLoad || DeviceLinkRepository.billingProofScope()!=expectedScope)return false
        return s.edit().putString("billing_private_proof_v1_$meter",value).commit()
    }
    @Synchronized internal fun clearBillingProof(meter:Int):Boolean{
        require(meter in 0..1)
        val s=sec ?:return false
        return s.edit().remove("billing_private_proof_v1_$meter").commit()
    }

    // ---- secrets
    var apiKey: String
        get() = sec?.getString("api_key", "") ?: ""
        set(v) { setLoadCredential("api_key", v.trim()) }
    /** Optional GitHub token for updates when the repository is private. */
    var ghToken: String
        get() = sec?.getString("gh_token", "") ?: ""
        set(v) { checkNotNull(sec).edit().putString("gh_token", v.trim()).apply(); bump() }
    /** Whole-house breaker identity and local key. They stay in encrypted storage, out of backups, logs and diagnostics. */
    var tuyaKey: String
        get() = sec?.getString("tuya_key", "") ?: ""
        set(v) { setLoadCredential("tuya_key", v.trim()) }
    var tuyaId: String
        get() = sec?.getString("tuya_id", "") ?: ""
        set(v) { setLoadCredential("tuya_id", v.trim()) }
    /** Opaque local configuration generation. Credentials and generation change together. */
    private const val INVERTER_OWNER="inverter_credential_owner"
    private const val TUYA_OWNER="tuya_credential_owner"
    /** Only markers written by the new atomic server provisioning path authorize
     * removing a key. Legacy mixed ownership is deliberately left untouched. */
    private fun managed(s:SharedPreferences,key:String)=s.getString(key,"")?.startsWith("server-v1:")==true
    private fun scopeMatches(s:SharedPreferences,key:String,scope:String)=s.getString(key,"")=="server-v1:"+scope
    @Synchronized private fun setLoadCredential(key: String, value: String) {
        val sec = checkNotNull(sec)
        pk.nisar.solarmaster.core.DiagRedact.register(value)
        val owner=if(key=="api_key")INVERTER_OWNER else TUYA_OWNER
        val wasManaged=managed(sec,owner)
        if(sec.getString(key,"")==value && !wasManaged)return
        val e=sec.edit().putString(key,value).remove(owner)
        // A manually replaced half of a provisioned breaker pair must never
        // silently adopt its other half as an owner-entered secret.
        if(wasManaged && key=="tuya_id")e.remove("tuya_key")
        if(wasManaged && key=="tuya_key")e.remove("tuya_id")
        check(e.putString("load_generation",java.util.UUID.randomUUID().toString()).commit())
        bump()
    }

    /** No remote secret may overwrite a locally entered key or complete a
     * partial local Tuya pair. Existing legacy keys are not assumed removable. */
    @Synchronized internal fun needsVendorCredentials(scope:String):Boolean{
        val s=sec ?:return false
        val inverter=s.getString("api_key","").orEmpty()
        val id=s.getString("tuya_id","").orEmpty();val key=s.getString("tuya_key","").orEmpty()
        return inverter.isEmpty() || (managed(s,INVERTER_OWNER) && !scopeMatches(s,INVERTER_OWNER,scope)) ||
            (id.isEmpty() && key.isEmpty()) || (managed(s,TUYA_OWNER) && !scopeMatches(s,TUYA_OWNER,scope))
    }

    /** Credentials, their separate provenance and configuration generation are
     * one encrypted transaction. Token and local edits are checked inside the
     * same monitor as the mutation, not only before the network request. */
    @Synchronized internal fun applyVendorCredentials(c:pk.nisar.solarmaster.core.VendorCredentials,
        scope:String,expectedToken:String,expectedOrigin:String,expectedLoadGeneration:String):Boolean{
        val s=sec ?:return false
        listOf(c.inverterKey,c.tuyaId,c.tuyaKey).forEach(pk.nisar.solarmaster.core.DiagRedact::register)
        if(s.getString("device_token","")!=expectedToken ||
            this.s("device_token_origin","")!=expectedOrigin || this.s("server_url","")!=expectedOrigin ||
            s.getString("load_generation","")!=expectedLoadGeneration)return false
        val e=s.edit();var changed=false
        val inverter=s.getString("api_key","").orEmpty()
        if((inverter.isEmpty() || managed(s,INVERTER_OWNER)) && c.inverterKey!=null){
            if(inverter!=c.inverterKey || !scopeMatches(s,INVERTER_OWNER,scope)){
                e.putString("api_key",c.inverterKey).putString(INVERTER_OWNER,"server-v1:"+scope);changed=true
            }
        }
        if(c.inverterKey==null && managed(s,INVERTER_OWNER)){
            e.remove("api_key").remove(INVERTER_OWNER);changed=true
        }
        val id=s.getString("tuya_id","").orEmpty();val key=s.getString("tuya_key","").orEmpty()
        if(((id.isEmpty() && key.isEmpty()) || managed(s,TUYA_OWNER)) && c.tuyaId!=null && c.tuyaKey!=null){
            if(id!=c.tuyaId || key!=c.tuyaKey || !scopeMatches(s,TUYA_OWNER,scope)){
                e.putString("tuya_id",c.tuyaId).putString("tuya_key",c.tuyaKey)
                    .putString(TUYA_OWNER,"server-v1:"+scope);changed=true
            }
        }
        if(c.tuyaId==null && c.tuyaKey==null && managed(s,TUYA_OWNER)){
            e.remove("tuya_id").remove("tuya_key").remove(TUYA_OWNER);changed=true
        }
        if(changed){
            if(!e.putString("load_generation",java.util.UUID.randomUUID().toString()).commit())return false
            bump()
        }
        return true
    }

    /** Never carry a proven server-supplied key into a different controller
     * scope even when a credential refresh was refused or could not be applied. */
    @Synchronized internal fun forgetStaleProvisionedCredentials(scope:String){
        val s=sec ?:return
        val e=s.edit();var changed=false
        if(managed(s,INVERTER_OWNER) && !scopeMatches(s,INVERTER_OWNER,scope)){
            e.remove("api_key").remove(INVERTER_OWNER);changed=true
        }
        if(managed(s,TUYA_OWNER) && !scopeMatches(s,TUYA_OWNER,scope)){
            e.remove("tuya_id").remove("tuya_key").remove(TUYA_OWNER);changed=true
        }
        if(changed){
            check(e.putString("load_generation",java.util.UUID.randomUUID().toString()).commit())
            bump()
        }
    }

    /** Remove only proven server-owned groups on confirmed role loss or a
     * deliberate link change. Never erase ambiguous legacy/local values. */
    @Synchronized internal fun forgetProvisionedCredentials(){
        val s=sec ?:return
        val e=s.edit();var changed=false
        if(managed(s,INVERTER_OWNER)){e.remove("api_key").remove(INVERTER_OWNER);changed=true}
        if(managed(s,TUYA_OWNER)){e.remove("tuya_id").remove("tuya_key").remove(TUYA_OWNER);changed=true}
        if(changed){
            check(e.putString("load_generation",java.util.UUID.randomUUID().toString()).commit())
            bump()
        }
    }

    @Synchronized fun loadGeneration(): String {
        val sec = sec ?: return ""
        sec.getString("load_generation", null)?.let { return it }
        val id = java.util.UUID.randomUUID().toString()
        sec.edit().putString("load_generation", id).apply()
        return id
    }

    /** FINAL-04: small private values kept in encrypted storage only (the TLS anchor and trust mode). Committed synchronously. */
    fun secureGet(k: String): String = sec?.getString(k, "") ?: ""
    @Synchronized fun secureSet(k: String, v: String): Boolean { pk.nisar.solarmaster.core.DiagRedact.register(v); return sec?.edit()?.putString(k, v)?.commit() == true }

    /** Credential this phone received when the owner enrolled it with the optional server. Encrypted, never backed up or logged. */
    var deviceToken: String
        get() = sec?.getString("device_token", "") ?: ""
        @Synchronized set(v) { check(checkNotNull(sec).edit().putString("device_token",v.trim()).commit()); bump() }

    var pin: String
        get() = sec?.getString("pin", "") ?: ""
        set(v) { checkNotNull(sec).edit().putString("pin", v).apply(); bump() }

    // ---- generic typed access
    fun f(k: String, d: Float): Float = p.getFloat(k, d)
    fun i(k: String, d: Int): Int = p.getInt(k, d)
    fun l(k: String, d: Long): Long = p.getLong(k, d)
    fun s(k: String, d: String): String = p.getString(k, d) ?: d
    fun b(k: String, d: Boolean): Boolean = p.getBoolean(k, d)
    fun set(k: String, v: Float) { p.edit().putFloat(k, v).apply(); bump() }
    fun set(k: String, v: Int) { p.edit().putInt(k, v).apply(); bump() }
    fun set(k: String, v: Long) { p.edit().putLong(k, v).apply(); bump() }
    fun set(k: String, v: String) { p.edit().putString(k, v).apply(); bump() }
    fun set(k: String, v: Boolean) { p.edit().putBoolean(k, v).apply(); bump() }
    /** Set without notifying the UI (for high-frequency bookkeeping). */
    /** Writes the request stamps and the progress mark together and waits for the disk, so a crash cannot lose a reservation (audit NEW-01). */
    @android.annotation.SuppressLint("ApplySharedPref")
    fun commitBudget(k1: String, v1: String, k2: String, v2: Long) { p.edit().putString(k1, v1).putLong(k2, v2).commit() }
    fun quiet(k: String, v: Long) { p.edit().putLong(k, v).apply() }
    fun quiet(k: String, v: Int) { p.edit().putInt(k, v).apply() }
    fun quiet(k: String, v: Boolean) { p.edit().putBoolean(k, v).apply() }
    fun quiet(k: String, v: String) { p.edit().putString(k, v).apply() }
    /** Durable conservative review flags. Separate physical reconfirmation from
     * historical allocation reconciliation. New conflicts invalidate older confirmations. */
    @Synchronized fun markMeterSelectionConflict(now:Long=System.currentTimeMillis()){
        val e=p.edit().putBoolean("meter_selection_review",true)
            .putString("meter_selection_review_token",java.util.UUID.randomUUID().toString())
            .putLong("meter_allocation_review_at",maxOf(1L,now,l("meter_allocation_review_at",0)))
        check(e.commit()){"Meter review could not be persisted"}
    }
    @Synchronized fun confirmMeterSelectionReview(token:String,now:Long){
        if(s("meter_selection_review_token","")!=token)return
        check(p.edit().putBoolean("meter_selection_review",false)
            .putLong("meter_allocation_review_at",maxOf(1L,now,l("meter_allocation_review_at",0))).commit())
    }
    @Synchronized fun finishMeterAllocationReview(token:String){
        if(s("meter_selection_review_token","")!=token || b("meter_selection_review",false))return
        check(p.edit().putLong("meter_allocation_review_at",0).commit())
    }

    /**
     * One synchronous, atomic write: the received shared settings, the "last seen" markers and the sync cursor. Used so the cursor can
     * never move without the data it stands for (a process death keeps either all of it or none).
     */
    @Synchronized fun commitShared(cursorKey: String, cursor: Long, prefs: Map<String, Pair<String, Char>>, seenPrefix: String): Boolean {
        val e = p.edit()
        e.putLong(cursorKey, maxOf(p.getLong(cursorKey, 0L), cursor))
        for ((k, tv) in prefs) {
            val (text, kind) = tv
            val ok = when (val old = p.all[k]) {
                is Float -> text.toFloatOrNull()?.let { e.putFloat(k, it) } != null
                is Int -> text.toIntOrNull()?.let { e.putInt(k, it) } != null
                is Long -> text.toLongOrNull()?.let { e.putLong(k, it) } != null
                is Boolean -> text.toBooleanStrictOrNull()?.let { e.putBoolean(k, it) } != null
                is String -> { e.putString(k, text); true }
                null -> when (kind) { 'f' -> text.toFloatOrNull()?.let { e.putFloat(k, it) } != null; 'i' -> text.toIntOrNull()?.let { e.putInt(k, it) } != null
                    'b' -> text.toBooleanStrictOrNull()?.let { e.putBoolean(k, it) } != null; else -> { e.putString(k, text); true } }
                else -> false
            }
            if (ok) e.putString(seenPrefix + k, text)
        }
        val done = e.commit(); bump(); return done
    }

    // ---- general config
    /** 5 s checks only on a phone paired with the server: the server decides who may call the provider. A phone that is not paired keeps 30 s or more, so two such phones holding one key cannot pass 30 a minute (audit 2b). */
    val pollSec: Int get() = i("poll_sec", 5).coerceIn(5, 600).let { if (pk.nisar.solarmaster.data.DeviceLinkRepository.member) it else maxOf(it, 30) }
    val liveEnabled: Boolean get() = b("live", true)
    val rate: Float get() = f("rate", 30f)
    val capacityW: Float get() = f("capacity_w", 3200f)
    val panelW: Float get() = f("panel_w", 3200f)
    val lat: Float get() = f("lat", Float.NaN)
    val lon: Float get() = f("lon", Float.NaN)

    // ---- meters
    fun meterName(m: Int): String = s("meter_name_$m", if (m == 0) "Meter A" else "Meter B")
    val limit: Float get() = 170f
    val readingDay: Int get() = i("reading_day", 28)
    val switchDayA: Int get() = i("switch_a", 1)
    val switchDayB: Int get() = i("switch_b", 15)
    val pumpPerMonth: Float get() = f("pump_month", 18f)
    val reminderTimes: String get() = s("reminder_times", "17:00,21:00,01:00")
    val warnLevels: String get() = s("warn_levels", "120,140,150")
    val activeMeter: Int get() = i("active_meter", -1)

    fun switchLog(): List<Pair<Long, Int>> {
        val a = JSONArray(s("switch_log", "[]"))
        return (0 until a.length()).map { a.getJSONArray(it).let { e -> e.getLong(0) to e.getInt(1) } }
    }
    fun addSwitch(ts: Long, meter: Int) {
        val a = JSONArray(s("switch_log", "[]"))
        a.put(JSONArray().put(ts).put(meter))
        p.edit().putString("switch_log", a.toString()).putInt("active_meter", meter).apply()
        bump()
    }

    // ---- day usage cache
    private fun loadDays() {
        days.clear()
        val o = JSONObject(s("days", "{}"))
        for (k in o.keys()) {
            val a = o.getJSONArray(k)
            days[k] = DayUsage(k, a.getDouble(0), a.getDouble(1), a.getDouble(2), a.getDouble(3),
                a.getDouble(4), a.getDouble(5), a.getDouble(6), a.getDouble(7))
        }
    }
    /** CP1-04: date → inverter identity the day was measured by; absent = unknown (legacy, backup, or older than the identity). */
    private val dayTags = java.util.TreeMap<String, String>()
    private fun loadDayTags() {
        dayTags.clear()
        runCatching { val o = JSONObject(s("days_eq", "{}")); for (k in o.keys()) dayTags[k] = o.getString(k) }
    }
    fun dayTag(date: String): String? = synchronized(this) { dayTags[date] }

    /** The tag a day measured now by this installation's inverter receives; null when it may predate the current identity. */
    fun currentDayTag(date: String): String? = pk.nisar.solarmaster.core.DayBinding.tagFor(LocalDate.parse(date),
        pk.nisar.solarmaster.data.EquipmentIdentity.current(pk.nisar.solarmaster.data.EquipmentIdentity.INVERTER),
        pk.nisar.solarmaster.data.EquipmentIdentity.since(pk.nisar.solarmaster.data.EquipmentIdentity.INVERTER))

    /** Owner-confirmed date ranges for [identity] (CP1-04), shared from the server or entered on this phone. */
    fun dayConfirmations(identity: String): List<pk.nisar.solarmaster.core.DayBinding.Range> =
        s("days_confirmed_$identity", "").split(";").mapNotNull { pk.nisar.solarmaster.core.DayBinding.Range.parse(it) }
    @Synchronized fun addDayConfirmation(identity: String, r: pk.nisar.solarmaster.core.DayBinding.Range) {
        val all = (dayConfirmations(identity) + r).distinct().sortedBy { it.from }
        quiet("days_confirmed_$identity", all.joinToString(";") { it.encode() })
    }

    /** Days that may feed models and forecasts: measured by the current inverter, or in a range the owner confirmed for it. */
    fun trustedDays(): List<DayUsage> {
        val id = pk.nisar.solarmaster.data.EquipmentIdentity.current(pk.nisar.solarmaster.data.EquipmentIdentity.INVERTER) ?: return emptyList()
        val ranges = dayConfirmations(id)
        return daysSnapshot().filter { d -> runCatching { pk.nisar.solarmaster.core.DayBinding.trusted(LocalDate.parse(d.date), dayTag(d.date), id, ranges) }.getOrDefault(false) }
    }
    fun trustedDayMap(): Map<String, DayUsage> = trustedDays().associateBy { it.date }

    /**
     * [tag] gives each day's equipment identity; the default tags a day measured now by this installation's inverter. FINAL-03: the tag
     * always describes the values now stored. A day written with an unknown identity loses any earlier tag, so restored, imported or
     * otherwise unverified values never inherit the trust of an older measurement. An identical re-write keeps its tag.
     */
    @Synchronized
    fun putDays(list: List<DayUsage>, tag: (String) -> String? = { currentDayTag(it) }) {
        if (list.isEmpty()) return
        for (d in list) {
            val next = pk.nisar.solarmaster.core.DayBinding.nextTag(days[d.date] == d, dayTags[d.date], tag(d.date))
            days[d.date] = d
            if (next == null) dayTags.remove(d.date) else dayTags[d.date] = next
        }
        val tags = JSONObject(); for ((k, v) in dayTags) if (days.containsKey(k) || k >= LocalDate.now().minusDays(400).toString()) tags.put(k, v)
        p.edit().putString("days_eq", tags.toString()).apply()
        pk.nisar.solarmaster.data.db.History.save(list)
        // keep roughly 400 days
        val cutoff = LocalDate.now().minusDays(400).toString()
        while (days.isNotEmpty() && days.firstKey() < cutoff) days.remove(days.firstKey())
        val o = JSONObject()
        for ((k, d) in days) o.put(k, JSONArray().put(d.pv).put(d.pvBatt).put(d.gridBatt).put(d.battLoad)
            .put(d.gridLoad).put(d.outLoad).put(d.peakPv).put(d.peakLoad))
        p.edit().putString("days", o.toString()).apply()
        bump()
    }
    @Synchronized
    /** Everything in the normal settings file (the API key and passcode live elsewhere and are never included). */
    fun allPrefs(): Map<String, Any?> = p.all

    fun restorePrefs(m: Map<String, Any>) {
        val e = p.edit()
        for ((k, v) in m) if (pk.nisar.solarmaster.core.Backup.portableValue(k,v)) when (v) {
            is Boolean -> e.putBoolean(k, v); is Int -> e.putInt(k, v); is Long -> e.putLong(k, v)
            is Float -> e.putFloat(k, v); is String -> e.putString(k, v)
        }
        e.apply(); bump()
    }

    /** FINAL-03: one evidence setting from a recovery package (the caller has checked the key against the evidence allow-list). */
    fun restoreEvidence(k: String, v: Any) { val e = p.edit(); when (v) { is Boolean -> e.putBoolean(k, v); is Int -> e.putInt(k, v); is Long -> e.putLong(k, v)
        is Float -> e.putFloat(k, v); is String -> e.putString(k, v) }; e.apply() }

    fun daysSnapshot(): List<DayUsage> = days.values.toList()

    // ---- alert log
    @Synchronized
    fun addAlert(e: AlertEntry) {
        val a = JSONArray(s("alert_log", "[]"))
        val n = JSONArray()
        n.put(JSONArray().put(e.time).put(e.rule).put(e.title).put(e.text))
        for (x in 0 until minOf(a.length(), 299)) n.put(a.get(x))
        p.edit().putString("alert_log", n.toString()).apply()
        bump()
    }
    fun alerts(): List<AlertEntry> {
        val a = JSONArray(s("alert_log", "[]"))
        return (0 until a.length()).map {
            val e = a.getJSONArray(it)
            AlertEntry(e.getLong(0), e.getString(1), e.getString(2), e.getString(3))
        }
    }
    fun clearAlerts() { set("alert_log", "[]") }

    // ---- string sets (seen faults, fired warnings)
    fun setOf(k: String): MutableSet<String> = HashSet(p.getStringSet(k, emptySet()) ?: emptySet())
    fun putSet(k: String, v: Set<String>) { p.edit().putStringSet(k, HashSet(v)).apply() }
}
