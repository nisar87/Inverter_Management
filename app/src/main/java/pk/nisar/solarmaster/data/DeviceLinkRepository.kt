package pk.nisar.solarmaster.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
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
        .callTimeout(20, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()
    private val json = "application/json".toMediaType()
    override fun call(method: String, path: String, deviceToken: String?, jsonBody: String?): HttpReply {
        val b = Request.Builder().url(base + path)
        if (deviceToken != null) b.header("X-Device-Token", deviceToken)
        if (method == "GET") b.get() else b.method(method, (jsonBody ?: "{}").toRequestBody(json))
        // A TLS failure means nothing reached the server, whatever the mode.
        val c = if (path == pk.nisar.solarmaster.core.BILL_READ_PATH) client.newBuilder().readTimeout(60, TimeUnit.SECONDS).writeTimeout(60, TimeUnit.SECONDS).callTimeout(75, TimeUnit.SECONDS).build() else client
        val reply = try { c.newCall(b.build()).execute() } catch (e: javax.net.ssl.SSLPeerUnverifiedException) { throw TransportRefused("host name not covered") }
            catch (e: javax.net.ssl.SSLHandshakeException) { throw TransportRefused("host certificate not trusted") }
        val result = reply.use { r ->
            val text = r.body?.source()?.let { src -> src.request(256 * 1024); src.buffer.snapshot().utf8() } ?: ""   // never read more than 256 KB
            HttpReply(r.code, text)
        }
        return result
    }
}

/** A server approval for one automatic operation. It is bound to everything that could make it wrong. */
data class Approval(val origin: String, val credential: String, val controllerGeneration: Long, val intentGen: Long, val atMono: Long, val operation: String)

/** An intent submission whose outcome is not known yet. Kept so it is reconciled by its operation id, never blindly repeated. */
data class PendingIntent(val opId: String, val mode: String, val expectedGen: Long, val origin: String, val createdWallMs: Long)

data class LinkState(
    val linked: Boolean = false, val status: AuthorityState? = null, val lastOkMono: Long? = null, val error: String? = null,
    val approval: Approval? = null, val ai: AiStatus? = null, val reports: List<AiReport> = emptyList(), val aiError: String? = null,
    val notice: String? = null, val pending: PendingIntent? = null,
    val work: WorkPermission? = null, val aiStatusAtMono: Long? = null
) {
    /** Role at the moment of asking. Never cached: it depends on how old the last confirmed answer is. */
    fun role(mono: Long): DeviceRole = DeviceRoles.of(linked, status, lastOkMono, mono)
}

/**
 * Optional multi-phone link. Nothing here is needed for monitoring, metering or the simulated decisions. When the link is
 * configured, a phone that cannot be confirmed by the server is NOT a controller and does not fall back to acting alone;
 * only unlinking this phone returns it to standalone use. Nothing here can switch equipment.
 *
 * Time: every freshness test uses the monotonic clock, so wall-clock changes cannot extend an approval.
 */
/** What the Server tab needs to open the live page: the host, a READ-ONLY page token and the host keys this phone is pinned to. */
data class WebSession(val origin: String, val token: String, val pins: List<String>)

object DeviceLinkRepository {
    val state = MutableStateFlow(LinkState())
    /** Replaced only by tests, so the real repository logic can be driven without a network. */
    /**
     * Local HTTPS (CP1): a host this phone was paired with by QR is trusted by its pinned key and installation id only; any other origin
     * (an existing public HTTPS installation) uses the platform's normal certificate checks. Transports are reused per origin and anchor.
     */
    @Volatile internal var transportFactory: (String) -> Transport = { base -> pinnedOrPublic(base) }
    private val transports = java.util.concurrent.ConcurrentHashMap<String, Transport>()
    /** The owner's own calls use the same trust as the phone's: the pinned key and installation, or public HTTPS; null when neither holds. */
    private fun ownerClient(base: String): OkHttpClient? {
        val b = OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        val a = tlsAnchor()?.takeIf { it.origin == base }
        if (a == null) return if (tlsMode() == "pinned") null else b.build()
        val trust = PinnedTrust({ a.pins(System.currentTimeMillis()) }, installation = { a.installation })
        return b.connectionSpecs(listOf(okhttp3.ConnectionSpec.MODERN_TLS))
            .sslSocketFactory(javax.net.ssl.SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }.socketFactory, trust).build()
    }

    /** FINAL-04: the anchor and the trust mode live in encrypted storage, like the credential they protect. */
    fun tlsAnchor(): TlsAnchor? = TlsAnchor.decode(Store.secureGet("tls_anchor").ifEmpty { Store.s("tls_anchor", "") })
    private fun tlsMode(): String = Store.secureGet("tls_mode")
    @Synchronized private fun saveTlsAnchor(a: TlsAnchor?, mode: String? = null, explicitPairing: Boolean = false) {
        if (a != null) {
            // Rollback protection: a lower rotation sequence for the same installation is never written back — except by the owner's
            // explicit pairing (a rebuilt host of the same installation, audit item 3; its old keys are retired by TlsAnchorPolicy).
            val high = Store.secureGet("tls_seq_" + a.installation).toLongOrNull() ?: 0L
            if (a.seq < high && !explicitPairing) return
            Store.secureSet("tls_seq_" + a.installation, a.seq.toString())
        }
        Store.secureSet("tls_anchor", a?.encode() ?: "")
        if (mode != null) Store.secureSet("tls_mode", mode)
        if (Store.s("tls_anchor", "").isNotEmpty()) Store.set("tls_anchor", "")      // migrated out of plain preferences
        transports.clear()
    }
    private fun pinnedOrPublic(base: String): Transport {
        val stored = Store.secureGet("tls_anchor").ifEmpty { Store.s("tls_anchor", "") }
        val a = TlsAnchor.decode(stored)?.takeIf { it.origin == base }
        val pinned = tlsMode() == "pinned" || stored.isNotEmpty()
        // Explicit trust mode: a pinned installation whose anchor is missing, damaged or for another origin is refused, never public.
        if (pinned && a == null) return RefusingTransport("this phone's pinned host identity is missing or damaged; pair again from the QR")
        if (a == null) return OkHttpTransport(base)
        return transports.getOrPut(base + "|" + a.pin + "|" + a.installation) { PinnedTransport(base, ::tlsAnchor, { saveTlsAnchor(it) }) }
    }
    @Volatile internal var monoClock: () -> Long = { android.os.SystemClock.elapsedRealtime() }
    @Volatile internal var wallClock: () -> Long = { System.currentTimeMillis() }

    const val INTENT_FRESH_MS = 30_000L
    const val PENDING_MAX_AGE_MS = 10 * 60_000L

    /** Bumped by anything that changes who this phone is talking to or as whom; results of earlier requests are then discarded. */
    private val epoch = java.util.concurrent.atomic.AtomicLong()
    private val syncLock = Any()
    private val applyLock: Any get() = dispatchLock

    /** Everything one sync run needs, captured once. The credential is carried with the origin, so a new credential can never be sent to an old origin or the reverse. */
    private data class Identity(val origin: String, val credential: String, val token: String)

    fun deviceId(): String {
        val saved = Store.s("device_id", "")
        if (Regex("^[A-Za-z0-9_-]{8,64}$").matches(saved)) return saved
        val id = "phone-" + java.util.UUID.randomUUID().toString().replace("-", "").take(16)
        Store.set("device_id", id)
        return id
    }

    private fun fingerprint(token: String) = java.security.MessageDigest.getInstance("SHA-256").digest(token.toByteArray()).take(8).joinToString("") { "%02x".format(it) }

    /** The credential counts only for the origin it was issued by. A changed address means "not linked" until the owner enrols again. */
    /** The app has no server any more. When true, no server address, credential or membership is used for anything, and the phone works alone.
     *  Set once at start-up. (Stored scopes below still read the old identity so bills and history already on this phone keep their place.) */
    @Volatile var serverOff = false
    private fun identity(): Identity? = if (serverOff) null else rawIdentity()
    private fun rawIdentity(): Identity? {
        val origin = ServerUrl.normalize(Store.s("server_url", "")) ?: return null
        val token = Store.deviceToken.takeIf { it.isNotEmpty() } ?: return null
        if (Store.s("device_token_origin", "") != origin) return null
        return Identity(origin, fingerprint(token), token)
    }
    private fun link(id: Identity): DeviceLink = DeviceLink(transportFactory(id.origin), token = { id.token })
    /** Read-only server facts and the meter reading entry. Null when this phone has no server address or no matching credential. */
    fun insightsClient(): ServerInsightsClient? = identity()?.let { id -> ServerInsightsClient(transportFactory(id.origin), { id.token }) }
    /** Asks the server for a read-only page token using this phone's saved link (no passcode). Null when not linked or unreachable. */
    fun webSession(): WebSession? {
        val id = identity() ?: return null
        return try {
            val r = transportFactory(id.origin).call("POST", "/api/device/web-session", id.token, "{}")
            if (r.code !in 200..299) return null
            val t = org.json.JSONObject(r.body).optString("token")
            if (!WebViewRules.validToken(t)) return null
            WebSession(id.origin, t, tlsAnchor()?.takeIf { it.origin == id.origin }?.pins(System.currentTimeMillis()) ?: emptyList())
        } catch (_: Exception) { null }
    }
    /** Names this installation for everything the sync remembers (cursor, outbox marks, conflicts). Another server or phone id gives a separate scope. */
    private fun credentialScope(id:Identity,generation:Long,you:String)=
        java.security.MessageDigest.getInstance("SHA-256").digest(
            (id.origin+"|"+id.credential+"|"+generation+"|"+you).toByteArray()
        ).joinToString(""){"%02x".format(it)}
    /** The scope local evidence is bound to: this installation membership, or this phone alone (CP1-03). */
    fun evidenceScope(): String = rawIdentity()?.let { "i-" + scopeOf(it) } ?: if (rawMember) "member-unlinked" else "standalone"

    /**
     * Item 7: the scope PORTABLE installation knowledge is kept under (plan outcomes, whole-house history, shared reports). It names
     * the installation, not this phone's membership: the host's TLS installation id when pinned, otherwise the server origin; a phone
     * alone is "standalone". A replacement phone of the same installation therefore finds the same knowledge, while everything that
     * carries authority (alerts outbox, billing epochs, exceptions, breaker record) stays bound to [evidenceScope] and is never carried.
     */
    fun installationScope(): String = rawIdentity()?.let { id ->
        tlsAnchor()?.installation?.takeIf { it.isNotBlank() }?.let { "inst-" + it.take(40) }
            ?: ("origin-" + java.security.MessageDigest.getInstance("SHA-256").digest(id.origin.toByteArray()).take(8).joinToString("") { "%02x".format(it) })
    } ?: if (rawMember) "member-unlinked" else "standalone"

    private fun scopeOf(id: Identity) = java.security.MessageDigest.getInstance("SHA-256").digest((id.origin + "|" + deviceId()).toByteArray()).take(6).joinToString("") { "%02x".format(it) }
    val configured: Boolean get() = identity() != null
    /**
     * Membership is remembered separately from the credential. Losing the token, the keystore, or the origin match, or disconnecting
     * this phone, leaves it a member without authority. Only [useStandalone] ends membership. (A reinstall wipes everything on the
     * phone, which the server cannot see: the phone then holds no vendor keys until the owner enrols it again.)
     */
    val member: Boolean get() = !serverOff && rawMember
    private val rawMember: Boolean get() = Store.s("install_member", "").isNotEmpty() ||
        Store.s("device_token_origin", "").isNotEmpty() || Store.deviceToken.isNotEmpty()
    private fun remember(origin: String) = Store.set("install_member", origin)
    /** A client for the current identity, or null when this phone is not linked. For the shared-state repositories. */
    fun linkOrNull(): DeviceLink? = identity()?.let { link(it) }

    /** Full local credential identity, deliberately invalidated by recovery/
     * rotation. This digest is private and never sent to the server. */
    internal fun billingProofScope():String?{
        val id=identity() ?:return null
        if(!Store.secureOk || pk.nisar.solarmaster.ui.Demo.on)return null
        return java.security.MessageDigest.getInstance("SHA-256")
            .digest(("billing-proof-v1|"+id.origin+"|"+deviceId()+"|"+id.token).toByteArray(Charsets.UTF_8))
            .joinToString(""){"%02x".format(it.toInt() and 255)}
    }

    /** Capture one origin/credential/epoch for the entire live exchange. */
    internal class LiveSession(val link:DeviceLink,val current:()->Boolean)
    internal fun liveSession():LiveSession?{
        val id=identity() ?:return null
        val e=epoch.get()
        return LiveSession(link(id)){epoch.get()==e && identity()==id &&
            !pk.nisar.solarmaster.ui.Demo.on && Store.secureOk}
    }

    /**
     * Autonomous work (learning, forecasting, battery tuning, scheduled AI) belongs to the master. A phone that is linked and not the
     * confirmed master does none of it, and a linked phone that cannot be confirmed does not fall back to doing it alone.
     */
    private fun workAllowed(mono:Long,vendor:Boolean):Boolean {
        if(pk.nisar.solarmaster.ui.Demo.on || !Store.ready || !Store.secureOk)return false
        if(!member)return true
        val id=identity() ?:return false
        val s=state.value
        val w=s.work ?:return false
        return s.linked && s.error==null && w.valid(mono,id.origin,id.credential,s.status) &&
            (!vendor || w.lease.vendorWaitMs==0L)
    }
    fun mayRunAutonomous(mono: Long = monoClock()): Boolean = workAllowed(mono,false)
    fun vendorAllowed(): Boolean = workAllowed(monoClock(),true)

    private class MinuteSession(val link:DeviceLink,val scope:String,val current:()->Boolean,
        val writer:()->pk.nisar.solarmaster.data.db.MinuteWriter?)
    private fun minuteSession():MinuteSession?{
        val id=identity() ?:return null
        val e=epoch.get();val phone=deviceId()
        val scope=java.security.MessageDigest.getInstance("SHA-256").digest(
            ("minutes-v1|"+id.origin+"|"+phone).toByteArray()).joinToString(""){"%02x".format(it)}
        fun current()=epoch.get()==e && identity()==id && deviceId()==phone &&
            Store.secureOk && !pk.nisar.solarmaster.ui.Demo.on
        fun writer():pk.nisar.solarmaster.data.db.MinuteWriter?{
            if(!current() || !mayRunAutonomous())return null
            val a=state.value.status ?:return null
            val you=a.you ?:return null
            if(you!=a.controllerId || !a.youAreController || !a.controllerHealthy || a.state!="active")return null
            return pk.nisar.solarmaster.data.db.MinuteWriter(a.generation,credentialScope(id,a.generation,you),
                Store.loadGeneration()).takeIf{it.valid() && current()}
        }
        return MinuteSession(link(id),scope,::current,::writer)
    }

    /** Freeze source and installation BEFORE starting a vendor read.
     * No subsequent transfer/key edit is allowed to re-label the observation. */
    internal fun captureMinute():((Status)->Unit)?{
        if(!vendorAllowed())return null
        val session=minuteSession() ?:return null
        val writer=session.writer() ?:return null
        val storage=pk.nisar.solarmaster.data.db.SharedMinuteStorage.store(session.scope) ?:return null
        val bound=storage.cursor()?.streamId ?:return null
        val zone=runCatching{java.time.ZoneId.of(Store.s("vendor_zone","Asia/Karachi"))}.getOrNull() ?:return null
        return { s->
            val valid={session.current() && session.writer()==writer && storage.cursor()?.streamId==bound &&
                Store.s("vendor_zone","Asia/Karachi")==zone.id}
            if(valid()){
                val row=SharedMinuteCodec.fromStatus(s,zone)
                if(row!=null){
                    val staged=storage.stage(row,writer,valid)
                    if(staged==pk.nisar.solarmaster.data.db.MinuteStage.CAPACITY && session.current())
                        minuteReport.value=minuteReport.value.copy(error="local_history_capacity")
                }
            }
        }
    }

    val minuteReport=MutableStateFlow(MinuteSyncReport())
    private val minuteFlight=java.util.concurrent.atomic.AtomicBoolean(false)
    /** Independently scheduled, one bounded page + batch. Never wait on this
     * from the heartbeat, vendor polling or actuator paths. */
    fun syncMinutes(){
        val session=minuteSession() ?:return
        val linkState=state.value
        val last=linkState.lastOkMono ?:return
        if(monoClock()-last !in 0..DeviceRoles.MAX_STATE_AGE_MS || linkState.error!=null)return
        if(!minuteFlight.compareAndSet(false,true))return
        try{
            val storage=pk.nisar.solarmaster.data.db.SharedMinuteStorage.store(session.scope) ?:return
            val result=try{MinuteSyncEngine(session.link,storage,session.current,session.writer).cycle()}
                catch(_:Exception){MinuteSyncReport(error="history_storage_or_transport_error")}
            if(session.current())minuteReport.value=result
        }finally{minuteFlight.set(false)}
    }

    fun saveServer(url: String): Boolean {
        val n = ServerUrl.normalize(url) ?: return false
        synchronized(applyLock) {
            if (n != ServerUrl.normalize(Store.s("server_url", ""))) {
                if(member && Store.s("install_member","").isEmpty())
                    remember(Store.s("device_token_origin","").ifEmpty{"remembered_member"})
                epoch.incrementAndGet(); state.value = LinkState(); minuteReport.value=MinuteSyncReport()
                Store.forgetProvisionedCredentials()
            }
            Store.set("server_url", n)
        }
        return true
    }

    /** The owner's passcode is used once to enroll this phone and is not kept. Returns null on success or a plain-words problem. */
    fun enroll(url: String, passcode: String, name: String): String? {
        val b = ServerUrl.normalize(url) ?: return "Use the https address of your server."
        // Enrolment by address and passcode is the public-HTTPS mode; a local host is paired from its QR (pinned).
        if (tlsMode() == "pinned") return "This phone trusts a local host by its pinned identity. Pair again from the host's QR instead."
        val t = OkHttpTransport(b)
        return try {
            val login = t.call("POST", "/api/login", null, JSONObject().put("passcode", passcode).toString())
            if (login.code == 429) return "Too many wrong tries. Wait and try again."
            if (login.code != 200) return "The passcode was not accepted."
            val session = JSONObject(login.body).getString("token")
            fun owner(path: String, body: JSONObject): HttpReply {
                val req = Request.Builder().url(b + path).header("Authorization", "Bearer $session")
                    .post(body.toString().toRequestBody("application/json".toMediaType())).build()
                val reply = (ownerClient(b) ?: error("no trusted client")).newCall(req).execute()
                    .use { r -> HttpReply(r.code, r.body?.string() ?: "") }
                return reply
            }
            val id = deviceId()
            var r = owner("/api/authority/enroll", JSONObject().put("deviceId", id).put("name", name.take(40)))
            if (r.code != 200 && JSONObject(r.body).optString("reason") == "already_enrolled") r = owner("/api/authority/rotate", JSONObject().put("deviceId", id))
            if (r.code != 200) return "The server refused enrolment (${JSONObject(r.body).optString("reason", "error")})."
            val token = JSONObject(r.body).getString("token")
            synchronized(applyLock) {
                epoch.incrementAndGet()
                clearPending()
                Store.forgetProvisionedCredentials()
                Store.set("server_url", b); Store.set("device_token_origin", b); remember(b); Store.deviceToken = token
                state.value = LinkState(); minuteReport.value=MinuteSyncReport()
            }
            null
        } catch (e: IOException) { "The server could not be reached." } catch (e: Exception) { "The server gave an unexpected answer." }
    }

    /** Non-sensitive default address of this installation's server, from app resources. Never a credential. */
    @Volatile var defaultServer: String = ""

    /** The pairing link this phone was opened with, waiting for the owner to confirm it on the Phones screen. */
    val incomingPairing = MutableStateFlow<PairingLink?>(null)

    /**
     * Joins this phone to the installation with a single-use code. Nothing else is needed: no inverter, Tuya or OpenAI key.
     * Returns null on success or a plain-words problem. A reinstall or a lost credential uses a recovery code the same way.
     */
    fun pair(input: String, name: String): String? {
        if (pk.nisar.solarmaster.ui.Demo.on) return "Leave demo mode before joining an installation."
        val link = PairingLinks.parse(input) ?: return "That is not a valid pairing code or link."
        val origin = link.server ?: ServerUrl.normalize(Store.s("server_url", "")) ?: ServerUrl.normalize(defaultServer)
            ?: return "This code does not say which server to use. Open the full link or QR from the master phone."
        // The owner compared the host fingerprint on screen: from now on this origin is trusted by that key and installation only.
        val previous = tlsAnchor(); val previousMode = tlsMode()
        val previousFloor = link.installation?.let { Store.secureGet("tls_seq_$it") }
        if (link.pin != null && link.installation != null)
            saveTlsAnchor(TlsAnchorPolicy.onPairing(previous, TlsAnchor(origin, link.pin, link.installation)), "pinned", explicitPairing = true)
        else { Store.secureSet("tls_anchor", ""); Store.secureSet("tls_mode", "public"); transports.clear() }   // explicit public HTTPS mode
        val r = DeviceLink.redeem(transportFactory(origin), link.code, deviceId(), name.ifBlank { "Phone" })
        if (r.value == null) {
            Store.secureSet("tls_anchor", previous?.encode() ?: ""); Store.secureSet("tls_mode", previousMode)
            if (link.installation != null && previousFloor != null) Store.secureSet("tls_seq_${link.installation}", previousFloor)
            transports.clear()
        }
        val v = r.value ?: return when {
            r.refused -> "The host's identity does not match the fingerprint you confirmed. Nothing was sent."
            r.unreachable -> "The server could not be reached."
            r.code == 429 -> "Too many tries. Wait a minute and try again."
            r.code == 403 -> "The code was not accepted. It may have expired or been used. Ask for a new one."
            else -> "The server refused (${r.reason})."
        }
        synchronized(applyLock) {
            epoch.incrementAndGet(); clearPending()
            Store.set("device_id", v.deviceId)
            Store.forgetProvisionedCredentials()
            Store.set("server_url", origin); Store.set("device_token_origin", origin); remember(origin); Store.deviceToken = v.token
            state.value = LinkState(); minuteReport.value=MinuteSyncReport()
        }
        incomingPairing.value = null
        // A hold the owner set on this phone before joining must not silently turn into Auto (audit H-4): keep it until it is handed to the server.
        Store.set("intent_carry", Store.s("intent_mode", "AUTO").takeIf { it == "KEEP_ON" || it == "KEEP_OFF" } ?: "")
        return null
    }

    /** Hands a hold from before pairing to the server once, only when the server still has no choice of its own (generation 0). */
    fun carryIntent() {
        val mode = Store.s("intent_carry", "").takeIf { it == "KEEP_ON" || it == "KEEP_OFF" } ?: return
        if (!member) return
        val seen = state.value.status?.intentGen ?: return
        if (sharedIntent() == null) return
        if (seen > 0L) { Store.set("intent_carry", ""); return }         // someone already decided on the server: never override it
        pushIntent(Intent.valueOf(mode))
        if (state.value.status?.intentGen?.let { it > 0L } == true) Store.set("intent_carry", "")
    }

    data class OwnerResult(val ok: Boolean, val message: String, val json: JSONObject? = null)

    /**
     * An owner-only server action (revoke a phone, make a recovery code, take over a lost master). The passcode is used for this one call
     * and is never stored. It is a different credential from this phone's own, so it works even when this phone is not trusted.
     */
    fun ownerAction(passcode: String, path: String, body: JSONObject): OwnerResult {
        if (pk.nisar.solarmaster.ui.Demo.on) return OwnerResult(false, "Demo mode does not change anything.")
        val base = ServerUrl.normalize(Store.s("server_url", "")) ?: return OwnerResult(false, "No server is set.")
        val http = ownerClient(base) ?: return OwnerResult(false, "This phone's pinned host identity is missing or damaged; pair again from the QR.")
        fun post(p: String, b: JSONObject, session: String?): HttpReply {
            val rb = Request.Builder().url(base + p).post(b.toString().toRequestBody("application/json".toMediaType()))
            session?.let { rb.header("Authorization", "Bearer $it") }
            return http.newCall(rb.build()).execute().use { r -> HttpReply(r.code, r.body?.string() ?: "") }
        }
        return try {
            val login = post("/api/login", JSONObject().put("passcode", passcode), null)
            if (login.code == 429) return OwnerResult(false, "Too many wrong tries. Wait and try again.")
            if (login.code != 200) return OwnerResult(false, "The passcode was not accepted.")
            val r = post(path, body, JSONObject(login.body).getString("token"))
            val j = try { JSONObject(r.body) } catch (e: Exception) { JSONObject() }
            if (r.code == 200 && j.optBoolean("ok", true)) OwnerResult(true, "Done.", j) else OwnerResult(false, "The server refused (${j.optString("reason", "error")}).", j)
        } catch (e: IOException) { OwnerResult(false, "The server could not be reached.") } catch (e: Exception) { OwnerResult(false, "The server gave an unexpected answer.") }
    }

    /** Disconnects from the server. The phone stays a member WITHOUT authority: it does not start acting alone. */
    fun unlink() {
        synchronized(applyLock) {
            if (member && Store.s("install_member", "").isEmpty())
                remember(Store.s("device_token_origin","").ifEmpty{"remembered_member"})
            epoch.incrementAndGet(); clearPending()
            Store.forgetProvisionedCredentials()
            Store.deviceToken = ""; Store.set("device_token_origin", "")
            state.value = LinkState(); minuteReport.value=MinuteSyncReport()
        }
    }

    /** Former members cannot clear the tombstone with stale or even fresh viewer
     * status. A separately commissioned isolated installation is required. */
    fun useStandalone(mono: Long = monoClock()): String? = synchronized(applyLock) {
        if(!MembershipDeparture.mayUseStandalone(member))
            return "This phone belongs to a shared installation. Reconnect or request a recovery code. Standalone requires a separately commissioned isolated installation."
        epoch.incrementAndGet(); clearPending()
        state.value = LinkState(); minuteReport.value=MinuteSyncReport()
        null
    }

    // ---- uncertain intent submissions, persisted so a restart cannot lose or double them ----
    private fun savePending(p: PendingIntent) = Store.set("intent_pending", listOf(p.opId, p.mode, p.expectedGen, p.origin, p.createdWallMs).joinToString("|"))
    private fun clearPending() = Store.set("intent_pending", "")
    fun loadPending(): PendingIntent? {
        val f = Store.s("intent_pending", "").split("|")
        if (f.size != 5) return null
        return PendingIntent(f[0], f[1], f[2].toLongOrNull() ?: return null, f[3], f[4].toLongOrNull() ?: return null)
    }

    /**
     * Called from the heartbeat loop and the Phones screen. IO only; never throws. Any failure withdraws the approval
     * at once. A result that arrives after unlink, re-enrolment or an address change is discarded.
     */
    fun sync(mono: Long = monoClock()) = synchronized(syncLock) sync@{
        val id = identity()
        if (id == null) { synchronized(applyLock) { state.value = LinkState(); minuteReport.value=MinuteSyncReport() }; return@sync }
        val startEpoch = epoch.get()
        val l = link(id)
        val prev = state.value
        // Withdraw permission before a new exchange; an unreachable server or
        // delayed response cannot leave the previous lease active.
        synchronized(applyLock) {
            if(epoch.get()!=startEpoch || identity()!=id)return@sync
            if(Store.s("install_member","").isEmpty())remember(id.origin)
            state.value=state.value.copy(work=null,approval=null)
        }
        val st = l.status()
        var approval: Approval? = null
        var work:WorkPermission?=null
        var confirmed=st.value
        var pending=loadPending()
        var credentials:VendorCredentials?=null
        var credentialLoadGeneration:String?=null
        var provisionScope:String?=null
        if (st.ok && epoch.get()==startEpoch && identity()==id) {
            val s = st.value!!
            pending = reconcile(l, pending, id, s)
            if (s.youAreController && s.state=="active" && s.you!=null && s.you==s.controllerId) {
                val hb = l.heartbeat(s.generation)
                if(hb.ok){
                    val started=monoClock()
                    val lease=l.workLease(s.generation).value
                    if(lease!=null && lease.you==s.you){
                        val candidate=WorkPermission(id.origin,id.credential,started,lease)
                        val healthy=s.copy(controllerHealthy=true,heartbeatAgeMs=0)
                        if(candidate.valid(monoClock(),id.origin,id.credential,healthy)){
                            work=candidate;confirmed=healthy
                            val a=l.authorize(s.generation,s.intentGen)
                            if(a.ok)approval=Approval(id.origin,id.credential,s.generation,s.intentGen,mono,"cycle")
                            val scope=credentialScope(id,s.generation,s.you)
                            if(Store.needsVendorCredentials(scope)){
                                credentialLoadGeneration=Store.loadGeneration()
                                val c=l.credentials()
                                // A role/identity/generation change while the secret
                                // was in transit must invalidate the response.
                                val after=l.status()
                                val aStatus=after.value
                                if(aStatus!=null && candidate.valid(monoClock(),id.origin,id.credential,aStatus)){
                                    confirmed=aStatus
                                    credentials=c.value?.takeIf{it.generation==s.generation && it.you==s.you}
                                    provisionScope=scope
                                }else{
                                    work=null;approval=null
                                    if(aStatus!=null)confirmed=aStatus
                                }
                            }
                        }
                    }
                }
            }
        }
        synchronized(applyLock) {
            if (epoch.get() != startEpoch || identity() != id) return@sync
            val currentWork=work?.takeIf{it.valid(monoClock(),id.origin,id.credential,confirmed)}
            if(st.code==401 || (confirmed!=null && !confirmed!!.youAreController))
                Store.forgetProvisionedCredentials()
            if(currentWork!=null){
                val c=credentials;val scope=provisionScope;val g=credentialLoadGeneration
                if(c!=null && scope!=null && g!=null &&
                    currentWork.valid(monoClock(),id.origin,id.credential,confirmed))
                    Store.applyVendorCredentials(c,scope,id.token,id.origin,g)
                Store.forgetStaleProvisionedCredentials(credentialScope(id,currentWork.lease.generation,currentWork.lease.you))
            }
            state.value = prev.copy(linked = true,
                status = if (st.ok) confirmed else if (st.code == 401) null else prev.status,
                lastOkMono = if (st.ok) mono else if (st.code == 401) null else prev.lastOkMono,
                approval = approval?.takeIf{currentWork!=null}, work=currentWork, pending = pending,
                error = when {
                    st.ok && confirmed?.youAreController==true && currentWork==null -> "Master permission not confirmed."
                    st.ok -> null
                    st.unreachable -> "The server could not be reached."
                    st.code == 401 -> "This phone is no longer enrolled."
                    else -> "The server answered with an error."
                }, notice = prev.notice)
        }
    }

    /** Resolve an earlier uncertain submission by repeating the SAME operation id: the server answers with what it already did. */
    private fun reconcile(l: DeviceLink, p: PendingIntent?, id: Identity, s: AuthorityState): PendingIntent? {
        if (p == null) return null
        if (p.origin != id.origin || wallClock() - p.createdWallMs !in 0..PENDING_MAX_AGE_MS) { clearPending(); return null }
        val r = l.submitIntent(p.mode, p.expectedGen, p.opId)
        return when {
            r.ok -> { clearPending(); null }                             // applied (now or earlier)
            r.unreachable || r.code >= 500 || r.code == 429 -> p         // still unknown; keep and try again
            else -> { clearPending(); null }                             // refused (for example stale): definitely not applied
        }
    }

    /**
     * One rule for every decision entry point (background simulation, the dashboard, recovery planning): a phone that has ever
     * joined an installation is never standalone, whatever happened to its credential, keystore or connection. Such a phone has an
     * instruction only while the server confirms it; otherwise null, and decisions hold. A phone that never joined uses its own choice.
     */
    fun decisionIntent(mono: Long = monoClock()): Intent? = DecisionAuthority.intent(member, sharedIntent(mono),
        runCatching { Intent.valueOf(Store.s("intent_mode", "AUTO")) }.getOrDefault(Intent.AUTO))

    /** Whether this phone may decide right now: standalone, or the freshly confirmed controller of its installation. */
    fun mayDecide(mono: Long = monoClock()): Boolean = DecisionAuthority.mayDecide(member, mayRunAutonomous(mono), state.value.role(mono))

    /** Unresolved-grid evidence from the executor's last page: (unresolved, monotonic time, controller generation). */
    @Volatile private var gridUnresolved: Triple<Boolean, Long, Long>? = null
    /** Whether a grid request is past authorization or unconfirmed, as last read by the request executor; null when not read recently. */
    /** CP1-03: only fresh evidence read under the CURRENT controller generation counts; anything else is unknown. */
    fun gridCommandsUnresolved(mono: Long = monoClock()): Boolean? {
        val g = gridUnresolved ?: return null
        val gen = state.value.status?.generation ?: return null
        return g.first.takeIf { mono - g.second in 0..15_000L && g.third == gen && mayDecide(mono) }
    }

    /** The shared instruction, only while the server confirmed it recently. Offline or unconfirmed means no shared instruction. */
    fun sharedIntent(mono: Long = monoClock()): Intent? {
        val s = state.value
        if (!s.linked || s.lastOkMono == null || mono - s.lastOkMono !in 0..INTENT_FRESH_MS) return null
        if (s.role(mono) == DeviceRole.OFFLINE) return null
        return s.status?.let { runCatching { Intent.valueOf(it.intentMode) }.getOrNull() }
    }

    /** Cached check: every binding must still hold. Display and gating of cheap decisions only; an action asks [authorizeFor]. */
    fun automationAllowed(mono: Long = monoClock(), operation: String? = null): Boolean {
        val s = state.value
        val a = s.approval ?: return false
        val id = identity() ?: return false
        val st = s.status ?: return false
        return DeviceRoles.mayAutomate(s.role(mono), a.atMono, a.controllerGeneration, st.generation, mono) &&
            a.intentGen == st.intentGen && a.origin == id.origin && a.credential == id.credential &&
            (operation == null || a.operation == operation)
    }

    /** Live server approval for ONE operation, immediately before it would run. Fails closed on any doubt. */
    fun authorizeFor(operation: String, mono: Long = monoClock()): Boolean = synchronized(syncLock) {
        val id = identity() ?: return@synchronized false
        val startEpoch = epoch.get()
        val l = link(id)
        val st = l.status()
        val s = st.value ?: return@synchronized false.also { withdraw(startEpoch) }
        if (!s.youAreController) return@synchronized false.also { withdraw(startEpoch) }
        val a = l.authorize(s.generation, s.intentGen)
        val ok = st.ok && a.ok
        val applied = synchronized(applyLock) {
            if (epoch.get() != startEpoch || identity() != id) false
            else {
                state.value = state.value.copy(linked = true, status = s, lastOkMono = mono,
                    approval = if (ok) Approval(id.origin, id.credential, s.generation, s.intentGen, mono, operation) else null)
                true
            }
        }
        ok && applied
    }

    private fun withdraw(startEpoch: Long) = synchronized(applyLock) { if (epoch.get() == startEpoch) state.value = state.value.copy(approval = null) }

    /**
     * Sends the owner's choice against the instruction generation this phone last saw. The result is applied only after the
     * server confirms it; a refusal or an unknown outcome never becomes the effective instruction.
     */
    fun pushIntent(mode: Intent): String? {
        val id = identity() ?: return null
        val l = link(id)
        val seen = state.value.status?.intentGen
        if (seen == null || sharedIntent() == null) {
            state.value = state.value.copy(notice = "The server has not confirmed this phone just now, so nothing was changed. Try again when it is connected.")
            return state.value.notice
        }
        val existing = loadPending()
        val p = if (existing != null && existing.mode == mode.name && existing.expectedGen == seen && existing.origin == id.origin) existing
                else PendingIntent(java.util.UUID.randomUUID().toString(), mode.name, seen, id.origin, wallClock())
        savePending(p)                                                    // written before sending, so a crash cannot lose the operation id
        val r = l.submitIntent(p.mode, p.expectedGen, p.opId)
        val msg = when {
            r.ok -> { clearPending(); null }
            r.unreachable || r.code >= 500 || r.code == 429 -> "The server did not confirm the change. It will be checked again; other phones may not have it yet."
            r.reason == "stale_generation" -> { clearPending(); "Another phone changed this first. Showing the newer choice." }
            else -> { clearPending(); "The server did not accept this choice." }
        }
        sync()
        state.value = state.value.copy(notice = msg)
        return msg
    }

    /**
     * Cross-phone arbitration for a manual inverter-setting write. Linked phones must be the confirmed controller and must
     * win the server's single command lease; the result is a plain-words refusal or null (go ahead). Unlinked phones are standalone.
     */
    fun beginCommand(session: CommandSession, commandId: String, key: String, from: String, to: String): String? {
        if (session.standalone) return if (member) "This phone joined an installation; it cannot act as a standalone phone." else null
        val id = identity() ?: return "This phone belongs to an installation but has no valid credential, so it may not change the inverter. Ask the owner for a recovery code."
        if (pk.nisar.solarmaster.ui.Demo.on) return "Demo mode does not change the inverter."
        sync()
        val gen = session.generation
        if (!vendorAllowed() || gen == null || !session.current() || session.equipment == null)
            return "This phone is linked to a server and is not the confirmed controller right now. Change inverter settings from the controller phone, or unlink this phone."
        val r = link(id).sharedEvent("command.begin", JSONObject().put("commandId", commandId).put("key", key).put("from", from).put("to", to)
            .put("equipment", session.equipment), opId = "begin-$commandId".take(64), generation = gen)
        return when {
            r.ok -> null
            r.unreachable -> "The server could not be reached, so the change was not started."
            r.reason == "command_in_progress" -> "Another change is in progress from a phone. Wait for it to finish."
            r.reason == "unconfirmed_command_needs_review" -> "An earlier change to this setting was never confirmed. Check the inverter, then review it before changing it again."
            r.reason == "not_controller" -> "This phone is no longer the controller."
            else -> "The server did not allow this change."
        }
    }

    /** Installation scope recorded with each inverter operation: "standalone", or this phone's opaque local installation scope. */
    fun commandScope(): String = if (!member) "standalone" else identity()?.let { "linked:" + scopeOf(it) } ?: "linked:unidentified"

    /**
     * Records an owner's review of an uncertain inverter-setting change on the server, from a fresh reading. Only the current
     * controller may do this. Returns null when recorded, or a plain refusal. [alreadyReviewedIsOk] lets a phone finish its own
     * local record when an earlier attempt reached the server but the reply was lost.
     */
    fun reviewCommand(session: CommandSession, commandId: String, observed: String, alreadyReviewedIsOk: Boolean = false): String? {
        val id = identity() ?: return "This phone belongs to an installation but has no valid credential. Ask the owner for a recovery code."
        if (pk.nisar.solarmaster.ui.Demo.on) return "Demo mode does not change anything."
        if (session.standalone || !session.current()) return "This phone is not the confirmed controller right now."
        val gen = session.generation ?: return "The server has not confirmed this phone's authority."
        val body = JSONObject().put("commandId", commandId).put("observed", observed.take(64))
        session.equipment?.let { body.put("equipment", it) }
        val r = link(id).sharedEvent("command.review", body, opId = "review-$commandId".take(64), generation = gen)
        return when {
            r.ok -> null
            r.reason == "not_reviewable" && alreadyReviewedIsOk -> null
            r.unreachable -> "The server could not be reached, so the review was not recorded."
            r.reason == "not_reviewable" -> "The server does not list this change as needing review."
            r.reason == "not_controller" -> "This phone is no longer the controller."
            r.reason == "equipment_changed" -> "This change was aimed at equipment that has since been replaced. It cannot be checked against the new equipment."
            else -> "The server did not accept the review."
        }
    }

    /** Best effort: if this cannot be sent the server records the command as unconfirmed after a few minutes, never as done. */
    fun finishCommand(session: CommandSession, commandId: String, outcome: String) {
        // Never publish an old operation's result under another installation, credential or authority generation.
        if (session.standalone || !session.current()) return
        val id = identity() ?: return
        try { link(id).sharedEvent("command.finish", JSONObject().put("commandId", commandId).put("outcome", outcome), opId = "finish-$commandId".take(64), generation = session.generation) } catch (e: Exception) { }
    }

    /**
     * Everything one inverter operation is bound to, captured once (CP1-02): installation (origin and credential), this phone's
     * sync epoch, the controller generation, the installation scope and the equipment identity. If any of them changes, [current]
     * turns false and the operation may not be leased, sent, finished or reviewed under the new identity.
     */
    class CommandSession internal constructor(override val standalone: Boolean, private val identityKey: String?, private val epochAt: Long,
                                              override val generation: Long?, override val scope: String, override val equipment: String?) : OperationSession {
        override fun current(): Boolean = if (standalone) !member && Store.secureOk else
            epoch.get() == epochAt && identity()?.let { it.origin + "|" + it.credential } == identityKey &&
                state.value.status?.generation == generation && mayDecide()
    }

    /** Captures the session for one operation now; null when this phone may not decide (a member that is not the confirmed controller). */
    fun commandSession(equipment: String?): CommandSession? {
        if (!mayDecide()) return null
        if (!member) return CommandSession(true, null, epoch.get(), null, "standalone", equipment)
        val id = identity() ?: return null
        val gen = state.value.status?.generation ?: return null
        return CommandSession(false, id.origin + "|" + id.credential, epoch.get(), gen, "linked:" + scopeOf(id), equipment)
    }

    /** The installation's current equipment identity for [kind], as this member last read it from the server; null when unknown. */
    /** CP1-07: what became of a local bill (sent, refused, waiting, or held for review under another authority). */
    fun billStatus(id: Long, meter: Int? = null): BillAuthority.Status =
        identity()?.let { RoomSyncStore(deviceId(), scopeOf(it)).billStatus(id, meter) } ?: BillAuthority.status(id, false, null, false, meter)

    /** FINAL-05: remembers which billing account is bound to each meter now (read-only; any member may read it). */
    fun refreshBillingAccounts() {
        val id = identity() ?: return
        val reg = link(id).billingEvidence().value ?: return
        if (identity() == id) BillAuthority.rememberBoundAccounts(reg.meters.map { it.binding?.accountEpoch })
    }

    fun sharedEquipment(kind: String): String? = identity()?.let { RoomSyncStore.equipment(scopeOf(it), kind) }
    fun sharedEquipmentSince(kind: String): Long? = identity()?.let { RoomSyncStore.equipmentSince(scopeOf(it), kind) }

    /**
     * Records the installation's equipment identity on the server (controller only). An 'initial' write that loses a race adopts
     * the identity the server already has. Returns the identity now in force, or null with nothing changed.
     */
    /**
     * CP1-06: records this phone's provider cooldown on the server as the installation's, at once and again on later syncs until
     * acknowledged. The exact payload is kept with its operation id, so a retry is a duplicate, never a conflicting second write.
     * Only the controller may record it; a phone that is not keeps the cooldown locally, and a new master starts after the server's
     * quiet period in any case. Retrying later can only lengthen the installation's cooldown (by at most the delay), never shorten it.
     */
    fun publishCooldown(remainingMs: Long, reason: String): Boolean {
        if (remainingMs <= 0) return true
        val setAt = Store.l("paused_mono_set", 0)
        val pending = Store.s("cooldown_pending", "")
        if (pending.isEmpty() || !pending.startsWith("cool-$setAt|"))
            Store.quiet("cooldown_pending", "cool-$setAt|$reason|${remainingMs.coerceIn(1, 3_900_000)}")
        return retryCooldown()
    }

    /** Sends the pending cooldown, if any; called when one begins and from the shared-data loop. */
    internal fun retryCooldown(): Boolean {
        val parts = Store.s("cooldown_pending", "").split("|").takeIf { it.size == 3 } ?: return true
        if (SolarApi.pauseRemainingMs() <= 0) { Store.quiet("cooldown_pending", ""); return true }
        val id = identity() ?: return false
        if (!mayDecide()) return false
        val gen = state.value.status?.generation ?: return false
        val ms = parts[2].toLongOrNull() ?: return true.also { Store.quiet("cooldown_pending", "") }
        val r = link(id).sharedEvent("provider.cooldown", JSONObject().put("durationMs", ms).put("reason", parts[1]),
            opId = parts[0].take(64), generation = gen)
        if (r.ok) Store.quiet("cooldown_pending", "")
        return r.ok
    }

    /** An owner fact any of the installation's phones may record (no controller authority needed). Null when recorded, else why not. */
    fun publishOwnerFact(type: String, payload: JSONObject, opId: String): String? {
        val id = identity() ?: return "This phone is not connected to its installation's server."
        val r = link(id).sharedEvent(type, payload, opId = opId.take(64))
        return if (r.ok) null else "The server did not record it (${r.reason ?: "no answer"}); nothing was changed."
    }

    /** GAP-04: records one alert this master raised or cleared; true when recorded (or already there). Controller only. */
    fun publishAlert(a: SharedAlerts.Alert): Boolean {
        val id = identity() ?: return false
        if (!mayDecide()) return false
        val gen = state.value.status?.generation ?: return false
        val r = link(id).sharedEvent("alert.event", a.json(), opId = ("al-" + a.alertId).take(64), generation = gen)
        return r.ok || r.reason == "invalid"   // an invalid record is dropped rather than retried for ever
    }

    /** CP1-04: records the owner's history confirmation on the server; null when recorded (or already there), else why not. */
    fun publishConfirmation(kind: String, equipment: String, range: pk.nisar.solarmaster.core.DayBinding.Range): String? {
        val id = identity() ?: return "This phone is not connected to its installation's server."
        val p = HistoryConfirmations.encodePayload(kind, equipment, range)
        val op = "hc-" + java.security.MessageDigest.getInstance("SHA-256").digest(p.toString().toByteArray()).take(12).joinToString("") { "%02x".format(it) }
        val r = link(id).sharedEvent("history.confirm", p, opId = op)
        return when {
            r.ok -> null
            r.reason == "equipment_changed" -> "The equipment was replaced in the meantime; nothing was confirmed."
            else -> "The server did not record the confirmation (${r.reason ?: "no answer"}); nothing was changed."
        }
    }

    fun publishEquipment(kind: String, epochId: String, reason: String): String? {
        val id = identity() ?: return null
        if (!mayDecide()) return null
        val gen = state.value.status?.generation ?: return null
        val r = link(id).sharedEvent("equipment.epoch", JSONObject().put("kind", kind).put("epochId", epochId).put("reason", reason)
            .put("atMs", wallClock()), opId = "equip-$kind-$epochId".take(64), generation = gen)
        val adopted = when {
            r.ok -> epochId
            r.reason == "equipment_exists" -> runCatching { syncShared(0) }.let { sharedEquipment(kind) }
            else -> null
        }
        if (adopted != null && identity() == id) {
            Store.quiet("sync_" + scopeOf(id) + "_equip_$kind", adopted)
            if (r.ok) Store.quiet("sync_" + scopeOf(id) + "_equip_${kind}_at", wallClock())
        }
        return adopted
    }

    private var loops: List<kotlinx.coroutines.Job> = emptyList()
    /**
     * Independent loops, so slow or large data transfers do not share the heartbeat's synchronous work that keeps the master's authority alive:
     * authority (status, heartbeat, approval), shared data (bounded, cancellable, single-flight) and command requests.
     */
    @Synchronized fun startLoop() {
        quiesced = false
        if (loops.any { it.isActive }) return
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
        fun every(ms: Long, body: () -> Unit) = scope.launch {
            while (true) {
                try { if (configured && !pk.nisar.solarmaster.ui.Demo.on) body() } catch (e: Exception) { pk.nisar.solarmaster.core.Diag.caught(pk.nisar.solarmaster.core.DiagCat.SYNC, "link.loop", e) }
                kotlinx.coroutines.delay(ms)
            }
        }
        loops = listOf(every(10_000) { backgroundSync() }, every(10_000) { runCatching { refreshBillingAccounts() }; syncShared(); retryCooldown(); runCatching { SharedAlerts.flush() }; SwitchTimeline.refresh() }, every(5_000) { runRequests() }, every(15_000) { runCatching { carryIntent() } }, every(30_000) { syncMinutes() }, every(30_000) { SharedSolarRepository.sync() }, every(30_000) { runCatching { SharedIntelligenceRepository.sync() } }, every(60_000L) { if (configured) runCatching { refreshAiStatus(); IntensiveReceiptRepository.recover(); FinancialBackupRepository.tick() } }, every(15 * 60_000L) { runCatching { AiRepository.dailyReport(); AiRepository.refresh() } })
    }

    /**
     * Stops the background loops. Instrumentation tests inject a transport and a clock into this singleton; a loop tick landing
     * between a test's clock step and its assertion would renew a lease the test expects to have expired (CP1-08).
     */
    @Synchronized fun stopLoop() {
        quiesced = true
        loops.forEach { it.cancel() }; loops = emptyList()
        synchronized(syncLock) { }   // drains a background sync already in flight; later ones see [quiesced] under the same lock
    }
    val looping: Boolean get() = loops.any { it.isActive }
    /** True after [stopLoop]: background callers (loops and scheduled workers) do nothing. */
    @Volatile var quiesced = false; private set

    /**
     * The only entry point for background callers (the loops and the scheduled workers). A sync withdraws the work lease while it runs
     * (fail-closed), so in tests that drive [sync] themselves no background caller may overlap them (CP1-08). Checked under the sync lock.
     */
    fun backgroundSync() = synchronized(syncLock) { if (!quiesced) sync() }

    /** Master only. Until breaker switching is commissioned the actuator is [NoActuator], so every request is answered with an honest refusal. */
    @Volatile var actuator: GridActuator = NoActuator
    /** The real breaker switch exists only while the owner has turned it on in Settings AND the breaker is configured; otherwise [actuator] (NoActuator). */
    private fun liveActuator(): GridActuator {
        if (!Store.b("breaker_switch_enabled", false) || !pk.nisar.solarmaster.service.TuyaMonitor.configured) return actuator
        return pk.nisar.solarmaster.core.TuyaActuator({ Store.b("breaker_switch_enabled", false) && pk.nisar.solarmaster.service.TuyaMonitor.configured }, {
            try {
                val sock = pk.nisar.solarmaster.core.TuyaSocket(Store.s("tuya_ip", ""))
                pk.nisar.solarmaster.core.TuyaSession(sock, Store.tuyaId, Store.tuyaKey).also { it.connect() }
            } catch (e: Exception) { null }
        })
    }
    /** Fixed off: only the server switches the breaker. */
    internal const val PHONE_MAY_SWITCH = false
    /** Held while a command is dispatched, and briefly by anything that changes this phone's role, so the two can never interleave. */
    internal val dispatchLock = Any()
    fun runRequests() {
        // The Google VM server is the ONLY controller of the breaker. A phone must never claim or answer a grid request,
        // or it can race the server and give a wrong answer. Kept as a no-op so the loop and tests stay simple.
        if (!PHONE_MAY_SWITCH) return
        val id = identity() ?: return
        val st = state.value
        if (!mayRunAutonomous() || st.status==null) return
        val solar = pk.nisar.solarmaster.service.Engine.status.value?.pvWatt
        try {
            RequestExecutor(link(id), liveActuator(), { state.value.status?.generation.takeIf { mayRunAutonomous() && identity()==id } }, { solar }, wallClock, monoClock, StoreLedger, dispatchLock,
                interlocks = { on, other -> pk.nisar.solarmaster.service.SimController.interlocksFor(on, other) },
                onPage = { u -> state.value.status?.generation?.let { g -> gridUnresolved = Triple(u, monoClock(), g) } }).process()
        } catch (e: Exception) { pk.nisar.solarmaster.core.Diag.caught(pk.nisar.solarmaster.core.DiagCat.DECISION, "command.process", e) }
    }

    /** Ask for the breaker to be switched. Any authorized phone may ask; only the master can act, and only when switching is enabled. */
    fun requestGrid(on: Boolean): String {
        val id = identity() ?: return "This phone is not linked to a server."
        if (pk.nisar.solarmaster.ui.Demo.on) return "Demo mode does not change anything."
        val l = link(id)
        val r = GridRequests.submit(l, on)
        if (!r.ok) return GridRequests.explain(r.reason)
        return GridRequests.describe(GridRequests.awaitAnswer(l, r.value!!), on)
    }

    val sharedReport = MutableStateFlow<SyncReport?>(null)
    @Volatile private var lastSharedMono = 0L

    /** Meters, bills, maintenance and shared settings, both ways, at most every 30 seconds and only while the server has confirmed this phone. */
    private val sharedFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    fun syncShared(mono: Long = monoClock()) {
        val id = identity() ?: return
        if (state.value.lastOkMono == null || mono - lastSharedMono in 0..29_999L) return
        if (!sharedFlight.compareAndSet(false, true)) return                      // one sync at a time
        var financeReport:SyncReport?=null
        try {
            lastSharedMono = mono
            val startEpoch = epoch.get()
            // Bound to this installation for its whole life: if the phone is unlinked, re-enrolled, given a new credential or pointed at another
            // server, the run stops before its next change and its result is discarded.
            val knowledgeInstallation=installationScope()
            val stillMine = { epoch.get() == startEpoch && identity() == id && installationScope()==knowledgeInstallation }
            val report = try {
                SharedSyncEngine(link(id), RoomSyncStore(deviceId(), scopeOf(id),knowledgeInstallation), deviceId(), { state.value.status?.generation }, { mayRunAutonomous() }, stillMine).cycle()
            } catch (e: Exception) { pk.nisar.solarmaster.core.Diag.caught(pk.nisar.solarmaster.core.DiagCat.SYNC, "shared.sync", e); SyncReport(error = "Shared data could not be synchronised.") }
            if (stillMine()) { sharedReport.value = report; if (report.applied > 0) Store.bump(); if (report.partial) lastSharedMono = 0; financeReport=report }
        } finally { sharedFlight.set(false) }
        // Pricing observes committed sync progress, never runs under the
        // shared-flight lock or the independent heartbeat loop.
        financeReport?.let{runCatching{LinkedFinanceCoordinator.afterLedger(it)}}
    }

    /** A forecast may use only a fully caught-up ledger. Read the existing
     * scoped outbox/cursor, never create a synthetic cursor from a server
     * fence. Any recorded conflict conservatively blocks finance until
     * reviewed; this also catches quarantined events. No sync is initiated. */
    internal fun financeSyncEvidence():BillingSyncEvidence?=runCatching{
        val id=identity() ?:return@runCatching null
        val e=epoch.get()
        val phone=deviceId()
        fun current()=epoch.get()==e && identity()==id && deviceId()==phone &&
            member && mayRunAutonomous() && !sharedFlight.get()
        // Opening an unsynchronised legacy store would migrate its cursor.
        if(!current() || Store.s("sync_legacy_done","").isEmpty())return@runCatching null
        val store=RoomSyncStore(phone,scopeOf(id))
        val cursor=store.cursor
        val pending=store.pendingMeter(1).isNotEmpty() || store.pendingBills(1).isNotEmpty()
        val conflict=store.conflicts().isNotEmpty()
        if(!current() || store.cursor!=cursor)return@runCatching null
        BillingSyncEvidence(cursor,pending,conflict)
    }.getOrNull()

    /** Disagreements and refused uploads that need a person, for this installation. */
    fun syncConflicts(): List<SyncConflict> = identity()?.let { try { RoomSyncStore(deviceId(), scopeOf(it)).conflicts() } catch (e: Exception) { emptyList() } } ?: emptyList()

    /** Free status only, bound to the current credential and monotonic freshness window. */
    fun currentAiStatus(): AiStatus? {
        if (!configured || pk.nisar.solarmaster.ui.Demo.on) return null
        val s=state.value
        return s.ai?.takeIf { s.aiStatusAtMono?.let { at -> monoClock()-at in 0..120_000L } == true }
    }

    fun refreshAiStatus() {
        val session=liveSession() ?: return
        val at=monoClock()
        val result=session.link.aiStatus()
        synchronized(applyLock) {
            if (!session.current()) return
            val old=state.value
            if ((old.aiStatusAtMono ?: -1L)>at) return
            state.value=old.copy(ai=result.value.takeIf { result.ok },aiStatusAtMono=at)
        }
    }

    /** Free, read-only report detail, fenced to the same live credential for the entire load. */
    fun loadIntensiveReports(campaignId:String,complete:Boolean):IntensiveReports?{
        val session=liveSession() ?:return null
        val days=session.link.intensiveReviews(campaignId).let{it.value.takeIf{_->it.ok}}
        val final=if(complete)session.link.intensiveSummary(campaignId).let{it.value.takeIf{_->it.ok}} else null
        if(!session.current()||currentAiStatus()?.intensive?.campaignId!=campaignId)return null
        if(days==null&&final==null)return null
        return IntensiveReports(campaignId,days,final)
    }

    fun refreshAi() {
        val id = identity() ?: return
        if (pk.nisar.solarmaster.ui.Demo.on) return
        val l = link(id)
        val startEpoch = epoch.get()
        val aiAt=monoClock()
        val st = l.aiStatus(); val rep = l.aiReports()
        synchronized(applyLock) {
            if (epoch.get() != startEpoch || identity() != id) return
            val old=state.value
            val newer=(old.aiStatusAtMono ?: -1L)>aiAt
            state.value = old.copy(ai = if(newer) old.ai else st.value.takeIf { st.ok }, aiStatusAtMono=if(newer) old.aiStatusAtMono else aiAt, reports = rep.value ?: old.reports,
                aiError = when { st.ok && rep.ok -> null; st.unreachable -> "The server could not be reached."; st.code == 404 -> "The server has no AI advisor configured."; else -> "Reports could not be loaded." })
        }
    }

    /** One paid attempt per period at most; the server answers from its cache when a report already exists. */
    fun requestReport(r: ReportRequest, ctx: AiEvidence.Context? = null): String {
        val id = identity() ?: return "This phone is not linked to a server."
        if (pk.nisar.solarmaster.ui.Demo.on) return "Demo mode does not request reports."
        val today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Karachi"))
        val ev = AiEvidence.forRequest(r, Store.trustedDays(), today, ctx ?: AiContextBuilder.current(today, wallClock(), pk.nisar.solarmaster.data.db.MeterRepository.wholeHouseDaily()))
            ?: return "That period has not ended, or too few of its days have real measurements."
        val out = link(id).aiReport(r.kind, r.period, ev)
        refreshAi()
        val o = out.value
        return when {
            out.unreachable -> "The server could not be reached."
            o == null -> "The server did not accept the request."
            o.status == "ok" -> "Report ready."
            o.status == "cached" -> "A report for this period already exists."
            o.status == "over_cap" -> "This month's AI limit has been reached."
            o.status == "suspended" -> "AI is paused until the owner resumes it."
            o.status == "period_incomplete" -> "That period has not ended yet."
            o.status == "insufficient_coverage" -> "Too few days in that period have measurements."
            o.status == "disabled" || o.status == "not_configured" -> "AI is not switched on at the server."
            o.status == "not_controller" -> "Only the controller phone requests new reports; this phone shows them once they exist."
            else -> "No report was produced (${o.status})."
        }
    }
}
