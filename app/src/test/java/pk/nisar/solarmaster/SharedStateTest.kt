package pk.nisar.solarmaster

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.Status
import java.io.IOException

class SharedStateTest {
    private val code = "A".repeat(22)

    @Test fun pairingLinkCarriesServerAndCodeOnlyAndRejectsInsecureOrMalformedInput() {
        val l = PairingLinks.parse("solarmaster://pair?s=https%3A%2F%2Fsolar.example.net&c=$code")!!
        assertEquals("https://solar.example.net", l.server); assertEquals(code, l.code)
        assertEquals(l.toUri(), PairingLinks.parse(l.toUri())!!.toUri())
        assertNull(PairingLinks.parse("solarmaster://pair?s=http%3A%2F%2Fsolar.example.net&c=$code"))      // cleartext server
        assertNull(PairingLinks.parse("solarmaster://pair?s=https%3A%2F%2Fx.example.net&c=short"))
        assertNull(PairingLinks.parse("https://evil.example/pair?c=$code"))
        assertEquals(code, PairingLinks.parse("  $code  ")!!.code); assertNull(PairingLinks.parse("  $code  ")!!.server)
    }

    private fun status(age: Long = 0) = Status(230.0, 50.0, 400.0, 1.7, 230.0, 50.0, 300.0, 1850.0, 6.1, 0.0, 41.0, 39.0, 20.0, 640.0, 700.0, 21.0, 2.8,
        51.2, 82.0, 5.0, 250.0, 0.0, 0.0, "Line", "", "Solar", "2026-12-09 10:00", age, 1_700_000_000_000L, true, listOf("pvAmp"),
        observedChargeA = 5.0, observedSoc = 82.0, observedPvW = 1850.0, observedTempsC = listOf(41.0, 39.0))

    @Test fun statusSurvivesTheServerRoundTripAndMissingStaysMissing() {
        val s = status(); val j = JSONObject(StatusJson.toJson(s).toString())
        val back = StatusJson.fromJson(j, 1_700_000_000_000L, 1_700_000_000_000L)
        assertEquals(s.pvWatt, back.pvWatt, 0.0); assertEquals(s.battPct, back.battPct, 0.0); assertEquals(listOf("pvAmp"), back.missing)
        assertEquals(5.0, back.observedChargeA!!, 0.0); assertNull(back.observedDischargeA); assertNull(back.observedAcW)
        assertEquals(listOf(41.0, 39.0), back.observedTempsC)
        assertTrue(StatusJson.snapshot(s, 1L).toString().let { !it.contains("token", true) && !it.contains("key", true) })
    }

    @Test fun optionalWarningQualitySurvivesTransportWithoutInventingAcKnown() {
        val at=1_700_000_000_000L
        val original=status().copy(alertMissing=listOf("Inv_Fan"),missing=listOf("pvAmp"))
        val j=StatusJson.toJson(original)
        val decoded=StatusJson.fromJson(j,at,at)
        assertEquals(listOf("Inv_Fan"),decoded.alertMissing)
        assertEquals(listOf("pvAmp"),decoded.missing)
        j.remove("alertMissing")
        val legacy=StatusJson.fromJson(j,at,at)
        assertNull(legacy.alertMissing)
        assertFalse(StatusJson.legacyDisplayEligible(legacy))
        j.put("acKnown",false)
        assertFalse(StatusJson.fromJson(j,at,at).acKnown)
        j.remove("acKnown")
        assertTrue(runCatching{StatusJson.fromJson(j,at,at)}.isFailure)
        j.put("acKnown",true);j.put("acVolt","not a reading");j.put("oPvW","0")
        assertTrue(runCatching{StatusJson.fromJson(j,at,at)}.isFailure)
        j.put("acVolt",230.0)
        assertTrue(runCatching{StatusJson.fromJson(j,at,at)}.isFailure)
    }

    @Test fun anOldMasterReadingAgesOnThePhoneInsteadOfLookingCurrent() {
        val j = StatusJson.toJson(status(age = 1))
        val at = 1_700_000_000_000L
        assertFalse(StatusJson.fromJson(j, at, at + 30_000).stale)
        val later = StatusJson.fromJson(j, at, at + 10 * 60_000)
        assertTrue(later.stale); assertEquals(11L, later.updateAgeMin)
        assertEquals(-1L, StatusJson.fromJson(j, at, at - 5_000).updateAgeMin)                       // a phone clock behind the master never makes it fresher
        assertEquals(-1L, StatusJson.fromJson(StatusJson.toJson(status(age = -1)), at, at).updateAgeMin)
    }

    @Test fun missingMalformedAndOutOfRangeFieldsNeverBecomeZero(){
        val j=StatusJson.toJson(status())
        val at=1_700_000_000_000L
        val bad=listOf(JSONObject(j.toString()).apply{remove("acVolt")},
            JSONObject(j.toString()).put("pvWatt","0"),JSONObject(j.toString()).put("battVolt",-1),
            JSONObject(j.toString()).apply{remove("acKnown")},JSONObject(j.toString()).put("acKnown","true"),
            JSONObject(j.toString()).put("oSoc",101),JSONObject(j.toString()).apply{remove("missing")})
        bad.forEach{assertTrue(runCatching{StatusJson.fromJson(it,at,at)}.isFailure)}
    }

    @Test fun optionalEvidenceAndDiagnosticMetadataRemainSeparate(){
        val s=status().copy(alertMissing=listOf("Inv_Fan"),observedPvW=null)
        val back=StatusJson.fromJson(StatusJson.toJson(s),s.fetchedAt,s.fetchedAt)
        assertNull(back.observedPvW);assertEquals(listOf("pvAmp"),back.missing)
        assertEquals(listOf("Inv_Fan"),back.alertMissing)
        val snap=StatusJson.snapshot(s,s.fetchedAt)
        assertFalse(snap.has("pvW"));assertFalse(snap.has("loadW"));assertFalse(snap.has("battA"))
        assertFalse(StatusJson.legacyDisplayEligible(back))
    }

    @Test fun livePolicyRequiresCurrentAuthorityAndConservativeAge(){
        val at=1_700_000_000_000L
        val s=status().copy(fetchedAt=at)
        val a=AuthorityState("phone-master",4,"active",0,true,"AUTO",1,null,"phone-viewer",false)
        val t=SharedTelemetry(at+1000,at+1000,"phone-master",4,StatusJson.toJson(s),
            StatusJson.breakerJson(false,true,at),1000)
        val accepted=SharedLivePolicy.accept(t,a,1000,at+3000)!!
        assertNotNull(accepted.status);assertEquals(false,accepted.breakerClosed)
        assertNull(SharedLivePolicy.accept(t.copy(generation=3),a,0,at))
        assertNull(SharedLivePolicy.accept(t,a.copy(controllerHealthy=false),0,at))
        assertNull(SharedLivePolicy.accept(t.copy(ageMs=299999),a,2,at))
        assertNull(SharedLivePolicy.accept(t.copy(ageMs=-1),a,0,at))
        assertNull(SharedLivePolicy.accept(t.copy(atMs=at+3600000),a,0,at))
        assertNull(SharedLivePolicy.accept(t,a,-1,at))
        val future=t.copy(breaker=StatusJson.breakerJson(true,true,at+2000))
        assertNull(SharedLivePolicy.accept(future,a,0,at)!!.breakerClosed)
        val malformed=t.copy(status=JSONObject(t.status.toString()).put("pvWatt","0"))
        assertNull(SharedLivePolicy.accept(malformed,a,0,at)!!.status)
    }

    private class Fake(val reply: HttpReply? = null, val fail: Boolean = false) : Transport {
        var last: Triple<String, String?, String?>? = null
        override fun call(method: String, path: String, deviceToken: String?, jsonBody: String?): HttpReply {
            last = Triple(path, deviceToken, jsonBody); if (fail) throw IOException("down"); return reply!!
        }
    }

    @Test fun redeemSendsNoCredentialAndReturnsThePhonesOwnToken() {
        val f = Fake(HttpReply(200, """{"ok":true,"deviceId":"phone-b-0002","token":"T","role":"viewer"}"""))
        val r = DeviceLink.redeem(f, code, "phone-b-0002", "Second")
        assertTrue(r.ok); assertEquals("T", r.value!!.token); assertEquals("viewer", r.value!!.role)
        assertEquals("/api/pair/redeem", f.last!!.first); assertNull(f.last!!.second)
        assertEquals(403, DeviceLink.redeem(Fake(HttpReply(403, """{"ok":false,"reason":"invalid_code"}""")), code, "x", "n").code)
        assertTrue(DeviceLink.redeem(Fake(fail = true), code, "x", "n").unreachable)
        assertFalse(DeviceLink.redeem(Fake(HttpReply(200, "{}")), code, "x", "n").ok)
    }

    private val page = """{"ok":true,"rev":9,"upTo":9,"more":false,"colRev":{},"floors":{"0":123},
      "events":[{"rev":8,"type":"grid.switch","opId":"o8","by":"phone-a","at":1,"gen":2,"payload":{"atMs":1000,"source":"AUTO","action":"OFF","solarW":1850,"reason":"Sufficient solar power","result":"CONFIRMED"}},
                {"rev":9,"type":"grid.switch","opId":"o9","by":"phone-a","at":2,"gen":2,"payload":{"atMs":4600000,"source":"MANUAL","action":"ON","solarW":null,"reason":"Owner request","result":"CONFIRMED","requestId":"r1"}}],
      "openRequests":[{"requestId":"r2","kind":"grid","target":"grid","value":"OFF","by":"phone-b","at":5,"state":"OPEN"}],"openCommands":[],
      "telemetry":{"atMs":77,"receivedAt":78,"by":"phone-a","generation":2,"status":{"pvWatt":1850}}}"""

    @Test fun pageParsesEventsRequestsAndTelemetry() {
        val p = SharedParse.page(JSONObject(page))
        assertEquals(9L, p.rev); assertEquals(2, p.events.size); assertEquals("r2", p.requests.single().requestId); assertNull(p.requests.single().observed)
        assertEquals(77L, p.telemetry!!.atMs); assertEquals(123L, p.floors["0"])
    }

    @Test fun timelineShowsActualSwitchingOnlyWithDurationsBetweenConfirmedChanges() {
        val ev = SharedParse.page(JSONObject(page)).events
        val t = SharedProjection.timeline(ev)
        assertEquals(listOf("ON", "OFF"), t.map { it.action })                                         // newest first
        assertEquals("AUTO", t[1].source); assertEquals(1850.0, t[1].solarW!!, 0.0); assertEquals(4_599_000L, t[1].heldMs)
        assertNull(t[0].heldMs); assertNull(t[0].solarW); assertEquals("r1", t[0].requestId)
        // a duplicate delivery of the same change is one entry
        assertEquals(2, SharedProjection.timeline(ev + ev).size)
    }

    @Test fun anUncertainChangeNeverBecomesAKnownDuration() {
        fun sw(rev: Long, at: Long, a: String, r: String) = SharedEvent(rev, "grid.switch", "o$rev", "p", at, 1,
            JSONObject("""{"atMs":$at,"source":"AUTO","action":"$a","solarW":1000,"reason":"x","result":"$r"}"""))
        val t = SharedProjection.timeline(listOf(sw(1, 1000, "OFF", "CONFIRMED"), sw(2, 2000, "ON", "UNCONFIRMED"), sw(3, 5000, "ON", "CONFIRMED")))
        assertNull("an unconfirmed change in between means the OFF period's end is unknown", t.last().heldMs)
        assertNull(t[1].heldMs)                                                                      // the uncertain one has no duration
        val clean = SharedProjection.timeline(listOf(sw(1, 1000, "OFF", "CONFIRMED"), sw(3, 5000, "ON", "CONFIRMED")))
        assertEquals(4_000L, clean.last().heldMs)                                                    // two confirmed opposite changes give a real duration
    }

    @Test fun preferencesTakeTheLatestWritePerKey() {
        fun pref(rev: Long, k: String, v: String) = SharedEvent(rev, "pref.set", "o$rev", "p", rev, null, JSONObject().put("key", k).put("value", v))
        assertEquals(mapOf("a" to "3", "b" to "2"), SharedProjection.preferences(listOf(pref(5, "a", "3"), pref(1, "a", "1"), pref(2, "b", "2"))))
    }

    @Test fun sharedInverterChangesShowTheLeaseAndOnlyARecordedResultCountsAsDone() {
        fun ev(rev: Long, type: String, p: String, at: Long = rev * 1000) = SharedEvent(rev, type, "o$rev", "phone-a", at, 1, JSONObject(p))
        val list = SharedProjection.changes(listOf(
            ev(1, "command.begin", """{"commandId":"c1","key":"ac_charging_current","from":"20","to":"30"}"""), ev(2, "command.finish", """{"commandId":"c1","outcome":"CONFIRMED"}"""),
            ev(3, "command.begin", """{"commandId":"c2","key":"output_priority","from":"SBU","to":"SUB"}"""),
            ev(4, "command.begin", """{"commandId":"c3","key":"k","from":"1","to":"2"}"""), ev(5, "command.finish", """{"commandId":"c3","outcome":"UNCONFIRMED"}"""), ev(6, "command.review", """{"commandId":"c3","observed":"2"}""")))
        assertEquals(listOf("c3", "c2", "c1"), list.map { it.commandId })
        assertEquals(mapOf("c1" to "CONFIRMED", "c2" to "SENT", "c3" to "REVIEWED"), list.associate { it.commandId to it.state })
    }

    @Test fun aCommandTheServerLapsedForLostAuthorityShowsAsNeedingReviewUntilReviewed() {
        fun ev(rev: Long, type: String, p: String) = SharedEvent(rev, type, "o$rev", "phone-a", rev * 1000, 1, JSONObject(p))
        val lapsed = listOf(ev(1, "command.begin", """{"commandId":"c9","key":"k","from":"1","to":"2"}"""),
            ev(2, "sys.lapse", """{"requestId":"c9","state":"UNCONFIRMED","why":"authority_changed"}"""),
            ev(3, "sys.lapse", """{"requestId":"rq-other","state":"EXPIRED","why":"unclaimed"}"""))
        assertEquals("UNCONFIRMED", SharedProjection.changes(lapsed).single().state)
        val reviewed = lapsed + ev(4, "command.review", """{"commandId":"c9","observed":"2"}""")
        assertEquals("a review is recorded as reviewed, never as confirmed", "REVIEWED", SharedProjection.changes(reviewed).single().state)
        val finished = listOf(lapsed[0], ev(2, "command.finish", """{"commandId":"c9","outcome":"REJECTED"}"""),
            ev(3, "sys.lapse", """{"requestId":"c9","state":"UNCONFIRMED","why":"no_result"}"""))
        assertEquals("a recorded result is not overwritten by a later lapse", "REJECTED", SharedProjection.changes(finished).single().state)
    }

    @Test fun theQrImageCarriesExactlyThePairingLinkAndParsesBack() {
        val link = PairingLink("https://solar.example.org", "A1b2C3d4E5f6G7h8I9j0K1l2")
        val qr = Qr.encode(link.toUri())
        assertEquals(link.toUri(), Qr.decode(qr))
        val parsed = PairingLinks.parse(Qr.decode(qr))!!
        assertEquals("https://solar.example.org", parsed.server); assertEquals("A1b2C3d4E5f6G7h8I9j0K1l2", parsed.code)
        assertFalse("no key or passcode is in the picture", Qr.decode(qr).contains("key", ignoreCase = true))
    }
}
