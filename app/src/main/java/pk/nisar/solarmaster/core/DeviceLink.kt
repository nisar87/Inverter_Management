package pk.nisar.solarmaster.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

/** Text of a field, or null when it is missing or JSON null (Android's org.json would otherwise return the word "null"). */
private fun JSONObject.text(k: String): String? = if (isNull(k)) null else optString(k, "").ifEmpty { null }

data class HttpReply(val code: Int, val body: String)

/** One HTTP exchange with the optional Solar Master server. Throws IOException when the server cannot be reached. */
interface Transport { @Throws(IOException::class) fun call(method: String, path: String, deviceToken: String?, jsonBody: String?): HttpReply }

/** [value] is set only for a 2xx answer that parsed. [code] 0 means the server could not be reached. */
/** Units used and solar made for one period, from the server's minute record. [missingMin] is time with no reading, never counted as zero. */
data class UsagePeriod(val loadKwh: Double, val solarKwh: Double, val missingMin: Int, val hasData: Boolean)
data class ServerUsage(val today: UsagePeriod, val yesterday: UsagePeriod, val month: UsagePeriod)
data class ServerSwitch(val at: Long, val action: String, val reason: String)
data class ServerOutage(val start: Long, val end: Long, val minutes: Int)
data class ServerEvents(val switches: List<ServerSwitch>, val outages: List<ServerOutage>)

data class LinkResult<T>(val value: T?, val code: Int, val reason: String?) {
    val ok: Boolean get() = value != null && code in 200..299
    /** The request may have reached the server (a timeout or a dropped connection after the TLS handshake). */
    val unreachable: Boolean get() = code == 0
    /** Nothing reached the server: the host's TLS identity or installation did not match (code -2). */
    val refused: Boolean get() = code == -2
}

data class AuthorityState(val controllerId: String?, val generation: Long, val state: String, val heartbeatAgeMs: Long?,
                          val controllerHealthy: Boolean, val intentMode: String, val intentGen: Long, val intentBy: String?,
                          val you: String?, val youAreController: Boolean, val vendorWaitMs: Long = 0)
/** Held in memory only; stored by the caller in encrypted storage. */
class VendorCredentials(val inverterKey: String?, val tuyaId: String?, val tuyaKey: String?, val generation:Long, val you:String) { override fun toString() = "VendorCredentials(<hidden>)" }
data class WorkLease(val generation:Long,val you:String,val validMs:Long,val vendorWaitMs:Long)
data class IntentAck(val mode: String, val gen: Long, val duplicate: Boolean)
data class PairResult(val deviceId: String, val token: String, val role: String, val recovered: Boolean)
data class PairingCode(val code: String, val expiresAt: Long, val link: String?)
data class PhoneInfo(val id: String, val name: String, val revoked: Boolean, val controller: Boolean)
data class AiStatus(val enabled: Boolean, val capMicroUsd: Long, val spentMicroUsd: Long, val remainingMicroUsd: Long, val suspended: String?, val intensive: IntensiveStatus? = null)
data class AiReport(val key: String, val summary: String, val findings: List<Pair<String, String>>, val generatedAt: String, val evidenceUsed: List<String>,
                    val evidence: List<Pair<String, String>> = emptyList())
data class AiOutcome(val status: String, val report: AiReport?)

/** Where this phone stands. OFFLINE and UNLINKED never allow automation: a phone that cannot ask the server is not the controller. */
enum class DeviceRole { UNLINKED, OFFLINE, NO_CONTROLLER, VIEWER, CONTROLLER }

object DeviceRoles {
    const val MAX_STATE_AGE_MS = 90_000L
    const val MAX_AUTHORIZATION_AGE_MS = 20_000L

    fun of(linked: Boolean, state: AuthorityState?, lastOkMs: Long?, nowMs: Long): DeviceRole = when {
        !linked -> DeviceRole.UNLINKED
        state == null || lastOkMs == null || nowMs - lastOkMs !in 0..MAX_STATE_AGE_MS -> DeviceRole.OFFLINE
        state.state == "journal_corrupt" || state.state == "journal_fault" -> DeviceRole.OFFLINE
        state.controllerId == null -> DeviceRole.NO_CONTROLLER
        state.youAreController -> DeviceRole.CONTROLLER
        else -> DeviceRole.VIEWER
    }

    /** Automation may run only as the controller, with a server approval obtained a few seconds ago, for the same generations. */
    fun mayAutomate(role: DeviceRole, authorizedAtMs: Long?, authorizedGeneration: Long?, generationNow: Long?, nowMs: Long): Boolean =
        role == DeviceRole.CONTROLLER && authorizedAtMs != null && nowMs - authorizedAtMs in 0..MAX_AUTHORIZATION_AGE_MS &&
            authorizedGeneration != null && authorizedGeneration == generationNow
}

object Membership {
    /** A phone that belongs to an installation may act autonomously only as the freshly confirmed master. A phone that never joined is standalone. */
    fun mayAct(member: Boolean, role: DeviceRole): Boolean = if (member) role == DeviceRole.CONTROLLER else true
}

object ServerUrl {
    /** https only, origin only (no path, no credentials). Plain http is never accepted: credentials are bound to a TLS origin. */
    fun normalize(text: String): String? {
        val t = text.trim().trimEnd('/')
        val m = Regex("^https://([A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?(\\.[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?)*)(:[0-9]{1,5})?$").matchEntire(t) ?: return null
        val port = m.groupValues[5]
        if (port.isNotEmpty() && port.drop(1).toInt() !in 1..65535) return null
        return t.lowercase()
    }
}

/**
 * Client for the optional server. Identity is the device credential, never an id typed by the phone. Every call is
 * bounded and reports "unreachable" as such; none of them can switch equipment.
 */
class DeviceLink(private val transport: Transport, private val token: () -> String?, private val newOpId: () -> String = { UUID.randomUUID().toString() }) {
    private fun body(r: HttpReply): JSONObject = try { JSONObject(r.body) } catch (e: Exception) { JSONObject() }

    private fun <T> call(method: String, path: String, payload: JSONObject?, parseAlways: Boolean = false, parse: (JSONObject) -> T?): LinkResult<T> {
        val t = token()
        if (t.isNullOrEmpty()) return LinkResult(null, -1, "not_linked")
        val reply = try { transport.call(method, path, t, payload?.toString()) }
            catch (e: TransportRefused) { return LinkResult(null, -2, "tls_refused") }
            catch (e: IOException) { return LinkResult(null, 0, "unreachable") }
        val json = body(reply)
        val reason = json.text("reason") ?: json.text("error")
        val value = if (reply.code in 200..299 || parseAlways) try { parse(json) } catch (e: Exception) { null } else null
        return LinkResult(value, reply.code, if (value == null || reply.code !in 200..299) reason ?: "http_${reply.code}" else null)
    }

    fun status(): LinkResult<AuthorityState> = call("GET", "/api/device/status", null) { j ->
        val intent = j.getJSONObject("intent")
        AuthorityState(j.text("controllerId"), j.getLong("generation"), j.getString("state"),
            if (j.isNull("heartbeatAgeMs")) null else j.getLong("heartbeatAgeMs"), j.optBoolean("controllerHealthy", false),
            intent.getString("mode"), intent.getLong("gen"), intent.text("by"),
            j.text("you"), j.optBoolean("youAreController", false), j.optLong("vendorWaitMs", 0))
    }

    /** Master only. The vendor credentials the host holds for this installation; null parts mean the host has none. Never log the result. */
    fun credentials(): LinkResult<VendorCredentials> = call("GET", "/api/device/vendor/credentials", null) { j ->
        fun secret(o:JSONObject,k:String,min:Int,max:Int):String?{
            if(o.isNull(k))return null
            val v=o.get(k) as? String ?:error("Invalid credential field")
            return v.also{require(it.length in min..max && it==it.trim() && it.none{c->c.isISOControl()})}
        }
        require(j.get("ok")==true && j.has("generation") && j.has("you") && j.has("inverterKey") && j.has("tuya"))
        val gen=j.get("generation")
        require(gen is Number && gen.toDouble()==gen.toLong().toDouble() && gen.toLong()>0)
        val who=j.get("you") as? String ?:error("Invalid credential recipient")
        require(who.matches(Regex("[A-Za-z0-9_-]{8,64}")))
        val t=if(j.isNull("tuya"))null else j.getJSONObject("tuya")
        val id=t?.let{secret(it,"id",9,128)}
        val key=t?.let{secret(it,"key",16,16)}
        require(t==null || (id!=null && key!=null))
        VendorCredentials(secret(j,"inverterKey",9,1024),id,key,gen.toLong(),who)
    }

    fun heartbeat(generation: Long): LinkResult<Boolean> = call("POST", "/api/device/heartbeat", JSONObject().put("generation", generation)) { it.optBoolean("ok", false).takeIf { ok -> ok } }

    /** Permission for short-lived local work; vendor wait is separately enforced.
     * The caller measures expiry from BEFORE the request, not receipt. */
    fun workLease(generation:Long):LinkResult<WorkLease> =
        call("POST","/api/device/work-lease",JSONObject().put("generation",generation)){j->
            if(!j.getBoolean("ok"))null else WorkLease(j.getLong("generation"),j.getString("you"),
                j.getLong("validMs"),j.getLong("vendorWaitMs")).takeIf{
                it.generation==generation && it.you.isNotBlank() &&
                    it.validMs in 1..WorkPermission.MAX_LEASE_MS && it.vendorWaitMs in 0..3_900_000L
            }
        }

    /** True only when the server says an automatic action is allowed right now. The reason is kept when it is not. */
    fun authorize(controllerGeneration: Long, intentGen: Long): LinkResult<Boolean> =
        call("POST", "/api/device/authorize", JSONObject().put("controllerGeneration", controllerGeneration).put("intentGen", intentGen)) { it.optBoolean("allowed", false).takeIf { ok -> ok } }

    /** [expectedGen] is the intent generation the phone last saw; the server refuses a request made against an older instruction. */
    fun submitIntent(mode: String, expectedGen: Long, opId: String = newOpId()): LinkResult<IntentAck> =
        call("POST", "/api/device/intent", JSONObject().put("opId", opId).put("mode", mode).put("expectedGen", expectedGen)) { j ->
            val i = j.getJSONObject("intent"); IntentAck(i.getString("mode"), i.getLong("gen"), j.optBoolean("duplicate", false))
        }

    fun beginTransfer(to: String): LinkResult<String> = call("POST", "/api/device/transfer/begin", JSONObject().put("to", to)) { it.getString("nonce") }
    fun acceptTransfer(nonce: String): LinkResult<Long> = call("POST", "/api/device/transfer/accept", JSONObject().put("nonce", nonce)) { it.getLong("generation") }
    fun cancelTransfer(): LinkResult<Boolean> = call("POST", "/api/device/transfer/cancel", JSONObject()) { it.optBoolean("ok", false).takeIf { ok -> ok } }

    /** One idempotent shared-state write. The same [opId] always yields the original answer, so an uncertain outcome can be retried safely. */
    fun sharedEvent(type: String, payload: JSONObject, opId: String = newOpId(), generation: Long? = null, expectedRev: Long? = null): LinkResult<Long> {
        val b = JSONObject().put("opId", opId).put("type", type).put("payload", payload)
        generation?.let { b.put("generation", it) }; expectedRev?.let { b.put("expectedRev", it) }
        return call("POST", "/api/device/shared/event", b, parseAlways = true) { j -> if (j.optBoolean("ok", false)) j.getLong("rev") else null }
    }

    /** Like [sharedEvent] but returns the server's whole answer, which carries the execution grant for `request.execute`. */
    fun sharedEventRaw(type: String, payload: JSONObject, opId: String, generation: Long?): LinkResult<JSONObject> {
        val b = JSONObject().put("opId", opId).put("type", type).put("payload", payload)
        generation?.let { b.put("generation", it) }
        return call("POST", "/api/device/shared/event", b, parseAlways = true) { j -> if (j.optBoolean("ok", false)) j else null }
    }

    /** Single-use last server dispatch fence. No retry when the reply is lost. */
    fun consumeDispatch(grant:ExecutionGrant,value:String):LinkResult<Boolean> =
        call("POST","/api/device/shared/dispatch",JSONObject().put("requestId",grant.requestId)
            .put("grantId",grant.id).put("generation",grant.controllerGeneration)
            .put("intentGen",grant.intentGen).put("value",value)){
            it.getBoolean("allowed").takeIf{ok->ok}
        }

    /** One page of the shared log after [since]. The caller keeps asking from `upTo` until `more` is false. */
    /** Bounded private minute history, independent of the shared event cursor. */
    /** Read explicit owner-reviewed billing evidence. No tariff arithmetic or
     * meter change is performed by this transport. */
    fun billingEvidence(expectedStream:String?=null):LinkResult<BillingRegistryView>{
        if(expectedStream!=null && !BillingEvidenceCodec.validEpoch(expectedStream))return LinkResult(null,400,"invalid")
        return call("GET","/api/device/finance/evidence",null){BillingEvidenceCodec.read(it,expectedStream)}
    }
    fun confirmBillingEvidence(streamId:String,generation:Long,expectedRev:Long,opId:String,change:BillingChange):LinkResult<BillingWriteAck>{
        val body=runCatching{BillingEvidenceCodec.request(streamId,generation,expectedRev,opId,change)}.getOrNull()
            ?:return LinkResult(null,400,"invalid")
        return call("POST","/api/device/finance/evidence",body){BillingEvidenceCodec.ack(it,expectedRev)}
    }

    /** Read-only financial snapshot; enrolled viewers do not compute tariffs. */
    internal fun financeProjection():LinkResult<SharedFinanceRead> =
        call("GET","/api/device/finance/projection",null){SharedFinanceCodec.read(it)}
    internal fun financeFence():LinkResult<FinanceFenceRead> =
        call("GET","/api/device/finance/projection/fence",null){SharedFinanceCodec.fenceRead(it)}
    internal fun publishFinanceProjection(generation:Long,issuedAt:Long,fence:FinanceFence?,
        projection:SharedFinanceProjection?):LinkResult<FinancePublishAck>{
        val request=runCatching{SharedFinanceCodec.request(generation,issuedAt,fence,projection)}
            .getOrNull() ?:return LinkResult(null,400,"invalid")
        return call("POST","/api/device/finance/projection",request){SharedFinanceCodec.ack(it)}
    }

    /** Audit item 3: the server's sealed credential vault (ciphertext; healthy controller only). */
    fun financialBackup(seq:Long?=null,offset:Long=0):LinkResult<FinancialBackupPage>{
        require(offset>=0 && (seq==null&&offset==0L || seq!=null&&seq>0))
        val query=if(seq==null) "" else "?seq="+seq+"&offset="+offset
        return call("GET","/api/device/intensive-backup"+query,null){FinancialBackupPage.parse(it,seq,offset)}
    }

    fun vault(): LinkResult<String> = call("GET", "/api/device/vault", null) { j -> j.optString("vault").takeIf { j.optBoolean("ok") && it.isNotEmpty() } }

    /** FINAL-07: the optional AI. Read-only; never a path to equipment or settings. */
    /** LAI-03: the controller's structured consultation; never retried automatically (it may cost money). */
    fun aiConsult(body: JSONObject): LinkResult<Pair<String, JSONObject?>> =
        call("POST", "/api/device/ai/consult", body, parseAlways = true) { it.optString("status") to it }

    /** Any member: the question only; the server answers from the controller's shared snapshot. */
    fun aiQuestion(question: String): LinkResult<Pair<String, AiText?>> =
        call("POST", "/api/device/ai/question", JSONObject().put("question", question), parseAlways = true) { it.optString("status") to AiCodec.answer(it) }

    /** FINAL-02: the controller's shared intelligence. */
    fun intelligence():LinkResult<SharedIntelligenceRead> =
        call("GET","/api/device/product/intelligence",null){SharedIntelligenceRead(SharedIntelligenceCodec.read(it))}
    fun publishIntelligence(generation:Long,snapshot:SharedIntelligence?):LinkResult<Boolean>{
        val body=runCatching{
            require(generation>0)
            JSONObject().put("generation",generation).put("snapshot",snapshot?.let(SharedIntelligenceCodec::encode) ?:JSONObject.NULL)
        }.getOrNull() ?:return LinkResult(null,400,"invalid")
        return call("POST","/api/device/product/intelligence",body){(it.get("ok")==true).takeIf{ok->ok}}
    }

    fun solarOutlook():LinkResult<SharedSolarRead> =
        call("GET","/api/device/product/solar",null){SharedSolarCodec.read(it)}
    fun publishSolarOutlook(generation:Long,issuedAt:Long,outlook:SharedSolarOutlook?):LinkResult<Boolean>{
        val body=runCatching{
            require(generation>0 && issuedAt>0 && (outlook==null || outlook.issuedAt==issuedAt))
            JSONObject().put("generation",generation).put("issuedAt",issuedAt)
                .put("outlook",outlook?.let(SharedSolarCodec::encode) ?:JSONObject.NULL)
        }.getOrNull() ?:return LinkResult(null,400,"invalid")
        return call("POST","/api/device/product/solar",body){(it.get("ok")==true).takeIf{ok->ok}}
    }

    fun minuteHistory(streamId:String?,after:Long=0,limit:Int=SharedMinuteCodec.MAX_PAGE):LinkResult<SharedMinutePage>{
        if(after<0 || limit !in 1..SharedMinuteCodec.MAX_PAGE ||
            (streamId==null && after!=0L) || (streamId!=null && !SharedMinuteCodec.streamValid(streamId)))
            return LinkResult(null,400,"invalid")
        val path="/api/device/history?after=$after&limit=$limit"+(streamId?.let{"&streamId=$it"}?:"")
        return call("GET",path,null){SharedMinuteCodec.page(it,streamId,after,limit)}
    }
    fun appendMinutes(streamId:String,generation:Long,rows:List<SharedMinuteSample>):LinkResult<SharedMinuteAck>{
        val body=runCatching{SharedMinuteCodec.batch(streamId,generation,rows)}.getOrNull()
            ?:return LinkResult(null,400,"invalid")
        return call("POST","/api/device/history/batch",body){SharedMinuteCodec.ack(it,streamId,rows.size)}
    }

    /** The inverter record the server already collected (the "data" object), or null while the server has none. The phone makes no inverter-service request. */
    fun serverStatus(): LinkResult<JSONObject> = call("GET", "/api/device/vendor/status", null) { j -> j.optJSONObject("status")?.optJSONObject("data") }

    /** Graph points the server already stored: (time ms, load W, solar W, battery V, grid V). Oldest first. */
    fun serverSeries(minutes: Int): LinkResult<List<DoubleArray>> = call("GET", "/api/device/series?minutes=$minutes", null) { j ->
        val a = j.optJSONArray("series") ?: return@call emptyList<DoubleArray>()
        (0 until a.length()).map { a.getJSONObject(it) }.map { o ->
            fun v(k: String) = if (o.has(k) && !o.isNull(k)) o.optDouble(k, Double.NaN) else Double.NaN
            doubleArrayOf(o.optDouble("t", 0.0), v("Output_Load_W"), v("PV_Watt"), v("Batt_Volt"), v("AC_Volt"))
        }
    }

    fun serverUsage(): LinkResult<ServerUsage> = call("GET", "/api/device/usage", null) { j ->
        fun p(k: String): UsagePeriod? = j.optJSONObject(k)?.let { UsagePeriod(it.optDouble("loadKwh", 0.0), it.optDouble("solarKwh", 0.0), it.optInt("missingMin", 0), it.optBoolean("hasData", false)) }
        val a = p("today"); val b = p("yesterday"); val c = p("month")
        if (a == null || b == null || c == null) null else ServerUsage(a, b, c)
    }

    /** Real breaker actions and grid outages, newest first. The server leaves out "keep as is" lines. */
    fun serverEvents(): LinkResult<ServerEvents> = call("GET", "/api/device/events", null) { j ->
        val sw = j.optJSONArray("switches") ?: JSONArray(); val og = j.optJSONArray("outages") ?: JSONArray()
        ServerEvents(
            (0 until sw.length()).map { sw.getJSONObject(it) }.map { ServerSwitch(it.optLong("at"), it.optString("action"), it.optString("reason")) },
            (0 until og.length()).map { og.getJSONObject(it) }.map { ServerOutage(it.optLong("start"), it.optLong("end"), it.optInt("minutes")) })
    }

    /** Sends one small bill photo to the server, which asks the AI for a few printed figures. Returns only the values it could read. */
    fun billRead(jpegBase64: String): LinkResult<Map<String, String>> = call("POST", BILL_READ_PATH, JSONObject().put("jpegBase64", jpegBase64)) { j ->
        val f = j.optJSONObject("fields") ?: return@call null
        f.keys().asSequence().mapNotNull { k -> if (f.isNull(k)) null else f.optString(k, "").trim().takeIf { it.isNotEmpty() }?.let { k to it } }.toMap()
    }

    fun sharedState(since: Long, types: List<String>? = null): LinkResult<SharedPage> =
        call("GET", "/api/device/shared/state?since=$since" + (types?.let { "&types=" + it.joinToString(",") } ?: ""), null) { SharedParse.page(it) }

    /** The master's reading, sent so other phones need no inverter key. Rejected by the server unless this phone is the current controller. */
    fun putTelemetry(generation: Long, snapshot: JSONObject): LinkResult<Boolean> =
        call("POST", "/api/device/shared/telemetry", JSONObject().put("generation", generation).put("snapshot", snapshot), parseAlways = true) { j -> j.optBoolean("ok", false).takeIf { it } }

    /** Master only: a short-lived single-use code for another phone. */
    fun createPairingCode(name: String = ""): LinkResult<PairingCode> = call("POST", "/api/device/pair/create", JSONObject().put("name", name)) { j ->
        PairingCode(j.getString("code"), j.getLong("expiresAt"), j.text("link"))
    }

    fun phones(): LinkResult<List<PhoneInfo>> = call("GET", "/api/device/phones", null) { j ->
        val a = j.getJSONArray("devices"); (0 until a.length()).map { i -> a.getJSONObject(i).let { PhoneInfo(it.getString("id"), it.optString("name", ""), it.optBoolean("revoked", false), it.optBoolean("controller", false)) } }
    }

    fun aiStatus(): LinkResult<AiStatus> = call("GET", "/api/device/ai/status", null) { j ->
        AiStatus(j.getBoolean("enabled"), j.getLong("capMicroUsd"), j.getLong("spentMicroUsd"), j.getLong("remainingMicroUsd"),
            j.text("suspended"), if (j.has("intensive")) IntensiveStatus.parse(j.getJSONObject("intensive")) else null)
    }

    /** No provider call: immutable, paginated receipts from the central campaign journal. */
    fun intensiveReceipts(campaignId:String,after:Long):LinkResult<IntensiveReceiptPage>{
        require(IntensiveReceiptPage.campaignPattern.matches(campaignId)&&after>=0)
        return call("GET","/api/device/ai/intensive/receipts?campaignId="+campaignId+"&after="+after+"&limit=4",null){
            IntensiveReceiptPage.parse(it,campaignId,after)
        }
    }

    fun intensiveReviews(campaignId:String):LinkResult<List<IntensiveDayReview>> =
        call("GET","/api/device/ai/intensive/reviews",null){IntensiveDayReview.parse(it,campaignId)}
    fun intensiveSummary(campaignId:String):LinkResult<IntensiveCompletion> =
        call("GET","/api/device/ai/intensive/summary",null){IntensiveCompletion.parse(it,campaignId)}

    fun aiReports(): LinkResult<List<AiReport>> = call("GET", "/api/device/ai/reports", null) { j ->
        val a = j.getJSONArray("reports"); (0 until a.length()).mapNotNull { parseReport(a.getJSONObject(it).getJSONObject("report")) }
    }

    fun aiReport(kind: String, period: String, evidence: Map<String, Any>): LinkResult<AiOutcome> {
        val ev = JSONObject(); evidence.forEach { (k, v) -> ev.put(k, v) }
        // A refusal (400/409) carries a status such as over_cap or suspended; it is returned as an outcome, never as success.
        return call("POST", "/api/device/ai/report", JSONObject().put("kind", kind).put("period", period).put("evidence", ev), parseAlways = true) { j ->
            AiOutcome(j.getString("status"), j.optJSONObject("report")?.let { parseReport(it) })
        }
    }

    companion object {
        /** Unauthenticated: a single-use code is exchanged for this phone's own credential. The server never needs any vendor key from the phone. */
        fun redeem(transport: Transport, code: String, deviceId: String, name: String): LinkResult<PairResult> {
            val reply = try { transport.call("POST", "/api/pair/redeem", null, JSONObject().put("code", code).put("deviceId", deviceId).put("name", name.take(40)).toString()) }
                catch (e: TransportRefused) { return LinkResult(null, -2, "tls_refused") }
                catch (e: IOException) { return LinkResult(null, 0, "unreachable") }
            val j = try { JSONObject(reply.body) } catch (e: Exception) { JSONObject() }
            val v = if (reply.code == 200) try { PairResult(j.getString("deviceId"), j.getString("token"), j.optString("role", "viewer"), j.optBoolean("recovered", false)) } catch (e: Exception) { null } else null
            return LinkResult(v, reply.code, if (v == null) j.text("reason") ?: "http_${reply.code}" else null)
        }

        fun parseReport(o: JSONObject): AiReport? {
            val f = o.optJSONArray("findings") ?: JSONArray()
            val findings = (0 until f.length()).mapNotNull { i -> f.optJSONObject(i)?.let { it.optString("text") to it.optString("confidence") } }.filter { it.first.isNotBlank() }
            val summary = o.optString("summary", "")
            if (summary.isBlank()) return null
            val used = o.optJSONArray("evidenceUsed")
            return AiReport("${o.optString("kind")}:${o.optString("period")}", summary, findings, o.optString("generatedAt", ""),
                if (used == null) emptyList() else (0 until used.length()).map { used.optString(it) },
                o.optJSONObject("evidence")?.let { e -> e.keys().asSequence().sorted().map { k -> k to e.opt(k).toString() }.toList() } ?: emptyList())
        }
    }
}
