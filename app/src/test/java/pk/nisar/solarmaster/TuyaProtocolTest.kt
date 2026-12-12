package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.security.SecureRandom

/**
 * A simulated breaker that follows the protocol notes. These tests prove the code is self-consistent and that it can only send
 * the refresh. They do NOT prove it works with the real device.
 */
class SimBreaker(private val key: ByteArray, private val id: String, var dps: MutableMap<String, Any?>) : TuyaTransport {
    private var sk: ByteArray? = null
    private var localNonce: ByteArray? = null
    private var remoteNonce = ByteArray(16).also { SecureRandom().nextBytes(it) }
    val writes = mutableListOf<String>()
    var handshakeDone = false
    var includeHeaderInReply = true

    override fun send(frame: ByteArray) {
        val f = TuyaProtocol.decode(frame, key, false)
        assertEquals(TuyaProtocol.CMD_FINISH, f.cmd)
        val plain = TuyaProtocol.ecb(key, f.payload, false)
        assertArrayEquals(TuyaProtocol.hmac(key, remoteNonce), plain)
        sk = TuyaProtocol.sessionKey(key, localNonce!!, remoteNonce); handshakeDone = true
    }

    override fun exchange(frame: ByteArray): ByteArray {
        val session = sk
        if (session == null) {
            val f = TuyaProtocol.decode(frame, key, false)
            assertEquals(TuyaProtocol.CMD_START, f.cmd)
            localNonce = TuyaProtocol.ecb(key, f.payload, false)
            val body = TuyaProtocol.ecb(key, remoteNonce + TuyaProtocol.hmac(key, localNonce!!), true)
            return TuyaProtocol.encodeFromDevice(TuyaProtocol.CMD_RESP, f.seq, 0, body, key)
        }
        val f = TuyaProtocol.decode(frame, session, false)
        val plain = String(TuyaProtocol.ecb(session, f.payload, false))
        val reply: String
        when (f.cmd) {
            TuyaProtocol.CMD_QUERY -> { assertFalse(plain.startsWith("3.4")); assertTrue(plain.contains(id)); reply = json() }
            TuyaProtocol.CMD_CONTROL_NEW -> { assertTrue(plain.startsWith("3.4")); writes.add(plain.substring(15)); dps["1"] = (dps["1"] as Long) + 1; reply = "{\"dps\":{\"106\":true}}" }
            else -> fail("unexpected command ${f.cmd}").let { reply = "" }
        }
        val body = (if (includeHeaderInReply) "3.4".toByteArray() + ByteArray(12) else ByteArray(0)) + reply.toByteArray()
        return TuyaProtocol.encodeFromDevice(f.cmd, f.seq, 0, TuyaProtocol.ecb(session, body, true), session)
    }

    private fun json() = "{\"dps\":{" + dps.entries.joinToString(",") { (k, v) -> "\"$k\":" + (if (v is String) "\"$v\"" else v.toString()) } + "}}"
    override fun close() {}
}

class TuyaProtocolTest {
    private val key = "0123456789abcdef"
    private fun dps() = mutableMapOf<String, Any?>("1" to 82957L, "9" to 0L, "11" to true, "13" to 947L, "15" to 0L, "16" to true,
        "104" to 926L, "105" to 503L, "116" to 2371L, "117" to 3950L, "118" to 867L)

    @Test fun frameRoundTripAndTamperDetection() {
        val k = key.toByteArray()
        val f = TuyaProtocol.encode(TuyaProtocol.CMD_QUERY, 7, "hello".toByteArray(), k)
        val back = TuyaProtocol.decode(f, k, false)
        assertEquals(7, back.seq); assertEquals("hello", String(back.payload))
        val bad = f.copyOf().also { it[17] = (it[17] + 1).toByte() }
        try { TuyaProtocol.decode(bad, k, false); fail() } catch (e: TuyaProtocol.ProtocolException) { }
        try { TuyaProtocol.decode(f, "wrongkey12345678".toByteArray(), false); fail() } catch (e: TuyaProtocol.ProtocolException) { }
        assertEquals(f.size, TuyaProtocol.frameSize(f.copyOf(16)))
    }

    @Test fun handshakeThenQueryReadsTheObservedData() {
        val sim = SimBreaker(key.toByteArray(), "dev1", dps())
        val s = TuyaSession(sim, "dev1", key)
        s.connect(); assertTrue(sim.handshakeDone)
        val r = TuyaDecode.decode(s.query())
        assertEquals(829.57, r.importKwh!!, 1e-9); assertEquals(867.0, r.watts!!, 0.0); assertEquals(true, r.closed)
    }

    @Test fun repliesWithoutTheVersionHeaderAreAccepted() {
        val sim = SimBreaker(key.toByteArray(), "dev1", dps()).also { it.includeHeaderInReply = false }
        val s = TuyaSession(sim, "dev1", key); s.connect()
        assertEquals(867.0, TuyaDecode.decode(s.query()).watts!!, 0.0)
    }

    @Test fun refreshSendsOnlyDps106True() {
        val sim = SimBreaker(key.toByteArray(), "dev1", dps())
        val s = TuyaSession(sim, "dev1", key, clock = { 1_700_000_000_000L }); s.connect()
        assertTrue(s.refresh())
        assertEquals(1, sim.writes.size)
        assertEquals("{\"protocol\":5,\"t\":1700000000,\"data\":{\"dps\":{\"106\":true}}}", sim.writes[0])
        assertFalse(sim.writes.any { it.contains("\"16\"") })
    }

    @Test fun wrongKeyFailsTheHandshake() {
        val sim = SimBreaker("ffffffffffffffff".toByteArray(), "dev1", dps())
        try { TuyaSession(sim, "dev1", key).connect(); fail() } catch (e: TuyaProtocol.ProtocolException) { }
    }

    @Test fun thereIsNoWayToSwitchTheBreaker() {
        val names = TuyaSession::class.java.declaredMethods.map { it.name }.filter { !it.contains("$") }.toSet()
        assertTrue(names.containsAll(setOf("connect", "refresh", "query", "close")))
        assertTrue(names.none { it.contains("switch", true) || it.contains("set", true) || it.contains("control", true) })
    }

    @Test fun dpsParsing() {
        val m = TuyaProtocol.parseDps("{\"dps\":{\"1\":82957,\"11\":true,\"19\":\"abc\",\"x\":1.5,\"105\":503}}")
        assertEquals(82957L, m["1"]); assertEquals(true, m["11"]); assertEquals("abc", m["19"]); assertEquals(503L, m["105"])
        assertTrue(TuyaProtocol.parseDps("{}").isEmpty())
    }
}

class TuyaSwitchTest {
    private val key = "0123456789abcdef"
    private fun dps() = mutableMapOf<String, Any?>("1" to 82957L, "16" to true)

    @Test fun switchSendsOnlyDps16AndOnlyWithAValidFence() {
        val sim = SimBreaker(key.toByteArray(), "dev1", dps())
        val s = TuyaSession(sim, "dev1", key, clock = { 1_700_000_000_000L }); s.connect()
        assertFalse(TuyaSwitch.send(s, false, DispatchFence { false }))
        assertEquals(0, sim.writes.size)                                           // no valid grant: nothing leaves the phone
        assertTrue(TuyaSwitch.send(s, false, DispatchFence { true }))
        assertEquals(1, sim.writes.size)
        assertEquals("{\"protocol\":5,\"t\":1700000000,\"data\":{\"dps\":{\"16\":false}}}", sim.writes[0])
    }

    @Test fun theActuatorDoesNothingUntilTheOwnerTurnsItOn() {
        val sim = SimBreaker(key.toByteArray(), "dev1", dps())
        var on = false
        val a = TuyaActuator({ on }, { TuyaSession(sim, "dev1", key).also { it.connect() } })
        assertFalse(a.switchTo(false, DispatchFence { true })); assertEquals(0, sim.writes.size); assertNull(a.readState())
        on = true
        assertTrue(a.switchTo(true, DispatchFence { true })); assertEquals(1, sim.writes.size)
    }
}
