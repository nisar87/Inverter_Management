package pk.nisar.solarmaster.core

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Tuya local protocol 3.4, written from the public description in the TinyTuya PROTOCOL.md notes (framing, HMAC-SHA256,
 * three-step session key, AES-ECB). No JVM library with 3.4 support could be verified, so this is a narrow, readable
 * implementation. It has been tested only against a simulated device that follows the same notes; it has NOT been run against
 * the real breaker. The only write it can send is the sensor refresh (DPS 106 = true).
 */
object TuyaProtocol {
    const val PORT = 6668
    private const val PREFIX = 0x000055AAL.toInt()
    private const val SUFFIX = 0x0000AA55L.toInt()
    const val CMD_START = 0x03
    const val CMD_RESP = 0x04
    const val CMD_FINISH = 0x05
    const val CMD_QUERY = 0x0A
    const val CMD_CONTROL_NEW = 0x0D
    private val HEADER34 = "3.4".toByteArray() + ByteArray(12)

    class ProtocolException(message: String) : Exception(message)

    data class Frame(val seq: Int, val cmd: Int, val retcode: Int?, val payload: ByteArray)

    fun hmac(key: ByteArray, data: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").also { it.init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)
    fun ecb(key: ByteArray, data: ByteArray, encrypt: Boolean, pad: Boolean = true): ByteArray {
        val c = Cipher.getInstance(if (pad) "AES/ECB/PKCS5Padding" else "AES/ECB/NoPadding")
        c.init(if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
        return c.doFinal(data)
    }

    /** Client to device frame: prefix, seq, cmd, length, payload, HMAC (over everything before it), suffix. */
    fun encode(cmd: Int, seq: Int, payload: ByteArray, hmacKey: ByteArray): ByteArray {
        val head = ByteBuffer.allocate(16).putInt(PREFIX).putInt(seq).putInt(cmd).putInt(payload.size + 32 + 4).array()
        val body = head + payload
        return body + hmac(hmacKey, body) + ByteBuffer.allocate(4).putInt(SUFFIX).array()
    }

    /** Device to client frame has a 4-byte return code before the payload. [fromDevice] selects the layout. */
    fun encodeFromDevice(cmd: Int, seq: Int, retcode: Int, payload: ByteArray, hmacKey: ByteArray): ByteArray {
        val head = ByteBuffer.allocate(20).putInt(PREFIX).putInt(seq).putInt(cmd).putInt(4 + payload.size + 32 + 4).putInt(retcode).array()
        val body = head + payload
        return body + hmac(hmacKey, body) + ByteBuffer.allocate(4).putInt(SUFFIX).array()
    }

    /** Checks prefix, suffix, length and HMAC. Any mismatch throws; a frame that fails the HMAC is never used. */
    fun decode(bytes: ByteArray, hmacKey: ByteArray, fromDevice: Boolean): Frame {
        if (bytes.size < 16 + 32 + 4) throw ProtocolException("Frame too short")
        val bb = ByteBuffer.wrap(bytes)
        if (bb.getInt() != PREFIX) throw ProtocolException("Bad prefix")
        val seq = bb.getInt(); val cmd = bb.getInt(); val len = bb.getInt()
        if (len < 36 || len > 16384 || 16 + len != bytes.size) throw ProtocolException("Bad length")
        if (ByteBuffer.wrap(bytes, bytes.size - 4, 4).getInt() != SUFFIX) throw ProtocolException("Bad suffix")
        val body = bytes.copyOfRange(0, bytes.size - 36)
        val mac = bytes.copyOfRange(bytes.size - 36, bytes.size - 4)
        if (!MessageDigest.isEqual(mac, hmac(hmacKey, body))) throw ProtocolException("HMAC does not match (wrong key or damaged frame)")
        val rc = if (fromDevice) ByteBuffer.wrap(bytes, 16, 4).getInt() else null
        val start = if (fromDevice) 20 else 16
        return Frame(seq, cmd, rc, bytes.copyOfRange(start, bytes.size - 36))
    }

    /** Total frame size from the first 16 bytes, so a socket reader knows how much to read. */
    fun frameSize(header: ByteArray): Int {
        if (header.size < 16) throw ProtocolException("Short header")
        val bb = ByteBuffer.wrap(header)
        if (bb.getInt() != PREFIX) throw ProtocolException("Bad prefix")
        bb.getInt(); bb.getInt()
        val len = bb.getInt()
        if (len < 36 || len > 16384) throw ProtocolException("Bad length")
        return 16 + len
    }

    fun sessionKey(localKey: ByteArray, localNonce: ByteArray, remoteNonce: ByteArray): ByteArray {
        val x = ByteArray(16) { (localNonce[it].toInt() xor remoteNonce[it].toInt()).toByte() }
        return ecb(localKey, x, true, pad = false)
    }

    /** Client side of the handshake, step by step, so it can be driven over any transport. */
    class Handshake(private val localKey: ByteArray, private val rnd: SecureRandom = SecureRandom()) {
        private val localNonce = ByteArray(16).also { rnd.nextBytes(it) }
        fun start(seq: Int): ByteArray = encode(CMD_START, seq, ecb(localKey, localNonce, true), localKey)

        /** Reads the device's answer and returns the FINISH frame plus the session key. Fails if the device does not hold the same key. */
        fun finish(answer: ByteArray, seq: Int): Pair<ByteArray, ByteArray> {
            val f = decode(answer, localKey, true)
            if (f.cmd != CMD_RESP) throw ProtocolException("Unexpected answer to the handshake")
            if (f.retcode != null && f.retcode != 0) throw ProtocolException("Device refused the handshake")
            val plain = ecb(localKey, f.payload, false)
            if (plain.size < 48) throw ProtocolException("Handshake answer too short")
            val remoteNonce = plain.copyOfRange(0, 16)
            if (!MessageDigest.isEqual(plain.copyOfRange(16, 48), hmac(localKey, localNonce))) throw ProtocolException("Device proof does not match the key")
            val fin = encode(CMD_FINISH, seq, ecb(localKey, hmac(localKey, remoteNonce), true), localKey)
            return fin to sessionKey(localKey, localNonce, remoteNonce)
        }
    }

    /** Encrypts a JSON body for a command that carries the "3.4" header. The query command does not. */
    fun sealBody(sessionKey: ByteArray, json: String, withHeader: Boolean): ByteArray =
        ecb(sessionKey, (if (withHeader) HEADER34 else ByteArray(0)) + json.toByteArray(), true)

    /** Decrypts a reply body and drops the 15-byte version header when present. */
    fun openBody(sessionKey: ByteArray, payload: ByteArray): String {
        if (payload.isEmpty()) return ""
        var plain = ecb(sessionKey, payload, false)
        if (plain.size >= 15 && String(plain, 0, 3) == "3.4") plain = plain.copyOfRange(15, plain.size)
        return String(plain, Charsets.UTF_8)
    }

    fun queryJson(id: String) = "{\"gwId\":\"$id\",\"devId\":\"$id\"}"
    fun switchJson(epochSec: Long, closed: Boolean) = "{\"protocol\":5,\"t\":$epochSec,\"data\":{\"dps\":{\"16\":$closed}}}"
    fun refreshJson(epochSec: Long) = "{\"protocol\":5,\"t\":$epochSec,\"data\":{\"dps\":{\"106\":true}}}"

    private val dpsObj = Regex("\"dps\"\\s*:\\s*\\{([^}]*)\\}")
    private val pair = Regex("\"(\\d+)\"\\s*:\\s*(true|false|-?\\d+(?:\\.\\d+)?|\"[^\"]*\")")

    /** Pulls the data points out of a reply body. Values are Boolean, Long, Double or String. A body without "dps" gives an empty map. */
    fun parseDps(json: String): Map<String, Any?> {
        val inner = dpsObj.find(json)?.groupValues?.get(1) ?: return emptyMap()
        val out = LinkedHashMap<String, Any?>()
        for (m in pair.findAll(inner)) {
            val v = m.groupValues[2]
            out[m.groupValues[1]] = when {
                v == "true" -> true; v == "false" -> false
                v.startsWith("\"") -> v.trim('"')
                v.contains('.') -> v.toDouble()
                else -> v.toLong()
            }
        }
        return out
    }
}

/** Anything that can carry one frame out and read one frame back: a TCP socket, or a simulated device in tests. */
interface TuyaTransport : AutoCloseable {
    /** Sends one frame and returns the one frame the device answers with. */
    fun exchange(frame: ByteArray): ByteArray
    /** Sends one frame that gets no answer (the handshake's last step). */
    fun send(frame: ByteArray)
}

/**
 * A read-only session with the breaker. It can query the data points and send the sensor refresh, and nothing else:
 * there is no method for switching the breaker or changing any setting.
 */
class TuyaSession(private val transport: TuyaTransport, private val deviceId: String, localKey: String, private val clock: () -> Long = { System.currentTimeMillis() }) {
    private val key = localKey.toByteArray(Charsets.UTF_8)
    private var session: ByteArray? = null
    internal fun nowSec() = clock() / 1000
    private var seq = 1

    fun connect() {
        val h = TuyaProtocol.Handshake(key)
        val answer = transport.exchange(h.start(seq++))
        val (fin, sk) = h.finish(answer, seq++)
        transport.send(fin)          // the device does not answer FINISH; the session key is used from here on
        session = sk
    }

    internal fun call(cmd: Int, json: String, header: Boolean): Map<String, Any?> {
        val sk = session ?: throw TuyaProtocol.ProtocolException("Not connected")
        val answer = transport.exchange(TuyaProtocol.encode(cmd, seq++, TuyaProtocol.sealBody(sk, json, header), sk))
        val f = TuyaProtocol.decode(answer, sk, true)
        if (f.retcode != null && f.retcode != 0) throw TuyaProtocol.ProtocolException("Device returned code ${f.retcode}")
        return TuyaProtocol.parseDps(TuyaProtocol.openBody(sk, f.payload))
    }

    /** Asks for the sensor refresh (DPS 106). Allowed only through the observation allowlist. */
    fun refresh(): Boolean {
        check(TuyaDecode.observationWriteAllowed("106", true))
        call(TuyaProtocol.CMD_CONTROL_NEW, TuyaProtocol.refreshJson(clock() / 1000), true)
        return true
    }

    fun query(): Map<String, Any?> = call(TuyaProtocol.CMD_QUERY, TuyaProtocol.queryJson(deviceId), false)

    fun close() { session = null; try { transport.close() } catch (e: Exception) { } }
}

/** TCP to the breaker on the home network, with short time limits so a dead link never hangs the app. */
class TuyaSocket(host: String, port: Int = TuyaProtocol.PORT, connectMs: Int = 3000, private val readMs: Int = 4000) : TuyaTransport {
    private val socket = java.net.Socket().also { it.connect(java.net.InetSocketAddress(host, port), connectMs); it.soTimeout = readMs; it.tcpNoDelay = true }
    override fun send(frame: ByteArray) { socket.getOutputStream().apply { write(frame); flush() } }
    override fun exchange(frame: ByteArray): ByteArray {
        send(frame)
        val inp = socket.getInputStream()
        val head = readFully(inp, 16)
        val total = TuyaProtocol.frameSize(head)
        return head + readFully(inp, total - 16)
    }
    private fun readFully(i: java.io.InputStream, n: Int): ByteArray {
        val b = ByteArray(n); var off = 0
        while (off < n) { val r = i.read(b, off, n - off); if (r < 0) throw java.io.IOException("Connection closed"); off += r }
        return b
    }
    override fun close() { try { socket.close() } catch (e: Exception) { } }
}
