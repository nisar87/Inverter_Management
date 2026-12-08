package pk.nisar.solarmaster.data

import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import pk.nisar.solarmaster.core.*
import java.io.IOException
import java.util.concurrent.TimeUnit

/** OkHttp transport for the optional server. Bounded, no redirects, and the device credential travels only in its own header. */
class OkHttpTransport(private val base: String) : Transport {
    private val client = OkHttpClient.Builder().connectTimeout(6, TimeUnit.SECONDS).readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).build()
    private val json = "application/json".toMediaType()
    override fun call(method: String, path: String, deviceToken: String?, jsonBody: String?): HttpReply {
        val b = Request.Builder().url(base + path)
        if (deviceToken != null) b.header("X-Device-Token", deviceToken)
        if (method == "GET") b.get() else b.method(method, (jsonBody ?: "{}").toRequestBody(json))
        val reply = client.newCall(b.build()).execute().use { r ->
            val text = r.body?.source()?.let { src -> src.request(256 * 1024); src.buffer.snapshot().utf8() } ?: ""   // never read more than 256 KB
            HttpReply(r.code, text)
        }
        return reply
    }
}

data class LinkState(
    val linked: Boolean = false, val status: AuthorityState? = null, val lastOkMs: Long? = null, val error: String? = null,
    val role: DeviceRole = DeviceRole.UNLINKED, val authorizedAtMs: Long? = null, val authorizedGeneration: Long? = null,
    val ai: AiStatus? = null, val reports: List<AiReport> = emptyList(), val aiError: String? = null, val notice: String? = null
)

/**
 * Optional multi-phone link. Nothing here is needed for monitoring, metering or the simulated decisions; when the link is
 * absent or unreachable the phone simply has no shared state and is NOT a controller. Nothing here can switch equipment.
 */
object DeviceLinkRepository {
    val state = MutableStateFlow(LinkState())
    /** Replaced only by tests, so the real repository logic can be driven without a network. */
    @Volatile internal var transportFactory: (String) -> Transport = { OkHttpTransport(it) }

    fun deviceId(): String {
        val saved = Store.s("device_id", "")
        if (Regex("^[A-Za-z0-9_-]{8,64}$").matches(saved)) return saved
        val id = "phone-" + java.util.UUID.randomUUID().toString().replace("-", "").take(16)
        Store.set("device_id", id)
        return id
    }

    private fun base(): String? = ServerUrl.normalize(Store.s("server_url", ""))
    private fun link(): DeviceLink? = base()?.let { b -> Store.deviceToken.takeIf { it.isNotEmpty() }?.let { DeviceLink(transportFactory(b), token = { Store.deviceToken.ifEmpty { null } }) } }
    val configured: Boolean get() = link() != null

    fun saveServer(url: String): Boolean {
        val n = ServerUrl.normalize(url) ?: return false
        Store.set("server_url", n); return true
    }

    /** The owner's passcode is used once to enroll this phone and is not kept. Returns null on success or a plain-words problem. */
    fun enroll(url: String, passcode: String, name: String): String? {
        val b = ServerUrl.normalize(url) ?: return "Use an https address, or http only on your own network."
        val t = OkHttpTransport(b)
        return try {
            val login = t.call("POST", "/api/login", null, JSONObject().put("passcode", passcode).toString())
            if (login.code == 429) return "Too many wrong tries. Wait and try again."
            if (login.code != 200) return "The passcode was not accepted."
            val session = JSONObject(login.body).getString("token")
            fun owner(path: String, body: JSONObject): HttpReply {
                val req = Request.Builder().url(b + path).header("Authorization", "Bearer $session")
                    .post(body.toString().toRequestBody("application/json".toMediaType())).build()
                val reply = OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).followRedirects(false).build().newCall(req).execute()
                    .use { r -> HttpReply(r.code, r.body?.string() ?: "") }
                return reply
            }
            val id = deviceId()
            var r = owner("/api/authority/enroll", JSONObject().put("deviceId", id).put("name", name.take(40)))
            if (r.code != 200 && JSONObject(r.body).optString("reason") == "already_enrolled") r = owner("/api/authority/rotate", JSONObject().put("deviceId", id))
            if (r.code != 200) return "The server refused enrolment (${JSONObject(r.body).optString("reason", "error")})."
            Store.set("server_url", b)
            Store.deviceToken = JSONObject(r.body).getString("token")
            null
        } catch (e: IOException) { "The server could not be reached." } catch (e: Exception) { "The server gave an unexpected answer." }
    }

    fun unlink() {
        Store.deviceToken = ""; state.value = LinkState()
    }

    /** Called from the monitoring loop and the Phones screen. IO only. Never throws. */
    @Synchronized fun sync(now: Long = System.currentTimeMillis()) {
        val l = link()
        if (l == null) { state.value = LinkState(); return }
        val prev = state.value
        val st = l.status()
        var authAt = prev.authorizedAtMs; var authGen = prev.authorizedGeneration
        var last = prev.lastOkMs; var status = prev.status
        if (st.ok) {
            last = now; status = st.value
            val s = st.value!!
            if (s.youAreController) {
                // Announce, then ask. A heartbeat or approval from an earlier generation never carries over.
                val hb = l.heartbeat(s.generation)
                val a = if (hb.ok) l.authorize(s.generation, s.intentGen) else null
                if (a != null && a.ok) { authAt = now; authGen = s.generation } else { authAt = null; authGen = null }
            } else { authAt = null; authGen = null }
        } else if (st.code == 401) { status = null; last = null; authAt = null; authGen = null }
        val role = DeviceRoles.of(true, status, last, now)
        state.value = prev.copy(linked = true, status = status, lastOkMs = last, role = role, authorizedAtMs = authAt, authorizedGeneration = authGen,
            error = when { st.ok -> null; st.unreachable -> "The server could not be reached."; st.code == 401 -> "This phone is no longer enrolled."; else -> "The server answered with an error." })
    }

    /** The shared instruction, only while the link is current. Keep ON / Keep OFF do not expire on the server. */
    fun sharedIntent(now: Long = System.currentTimeMillis()): Intent? {
        val s = state.value
        if (!s.linked || s.role == DeviceRole.OFFLINE || s.role == DeviceRole.UNLINKED) return null
        return s.status?.let { runCatching { Intent.valueOf(it.intentMode) }.getOrNull() }
    }

    fun automationAllowed(now: Long = System.currentTimeMillis()): Boolean {
        val s = state.value
        return DeviceRoles.mayAutomate(s.role, s.authorizedAtMs, s.authorizedGeneration, s.status?.generation, now)
    }

    /** Sends the owner's choice with the generation this phone last saw. A newer instruction from another phone wins. */
    fun pushIntent(mode: Intent): String? {
        val l = link() ?: return null
        val seen = state.value.status?.intentGen ?: return "Not synced yet."
        val r = l.submitIntent(mode.name, seen)
        val msg = when {
            r.ok -> null
            r.unreachable -> "The server could not be reached, so other phones were not told."
            r.reason == "stale_generation" -> "Another phone changed this first. Showing the newer choice."
            else -> "The server did not accept this choice."
        }
        sync()
        state.value = state.value.copy(notice = msg)
        return msg
    }

    fun refreshAi() {
        val l = link() ?: return
        val st = l.aiStatus(); val rep = l.aiReports()
        state.value = state.value.copy(ai = st.value, reports = rep.value ?: state.value.reports,
            aiError = when { st.ok && rep.ok -> null; st.unreachable -> "The server could not be reached."; st.code == 404 -> "The server has no AI advisor configured."; else -> "Reports could not be loaded." })
    }

    /** One paid attempt per period at most; the server answers from its cache when a report already exists. */
    fun requestReport(r: ReportRequest, ctx: AiEvidence.Context = AiEvidence.Context()): String {
        val l = link() ?: return "This phone is not linked to a server."
        val ev = AiEvidence.forRequest(r, Store.daysSnapshot(), ctx) ?: return "That period is not complete yet, or there are no usable numbers for it."
        val out = l.aiReport(r.kind, r.period, ev)
        refreshAi()
        val o = out.value
        return when {
            out.unreachable -> "The server could not be reached."
            o == null -> "The server did not accept the request."
            o.status == "ok" -> "Report ready."
            o.status == "cached" -> "A report for this period already exists."
            o.status == "over_cap" -> "This month's AI limit has been reached."
            o.status == "suspended" -> "AI is paused until the owner resumes it."
            o.status == "disabled" || o.status == "not_configured" -> "AI is not switched on at the server."
            else -> "No report was produced (${o.status})."
        }
    }
}
