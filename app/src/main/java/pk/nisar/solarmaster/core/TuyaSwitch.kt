package pk.nisar.solarmaster.core

/**
 * The only code that can move the breaker (DPS 16). It is a separate file on purpose: the observation session [TuyaSession] still has no
 * switch method. This is used only by [TuyaActuator], which the owner turns on in Settings. Every caller must hold a valid dispatch fence.
 */
object TuyaSwitch {
    /** Sends DPS 16 = [closed] and nothing else. True only if the device accepted the frame; the caller must read the state back. */
    fun send(session: TuyaSession, closed: Boolean, fence: DispatchFence): Boolean {
        if (!fence.valid()) return false
        session.call(TuyaProtocol.CMD_CONTROL_NEW, TuyaProtocol.switchJson(session.nowSec(), closed), true)
        return true
    }
}

/** The real breaker switch. Enabled only by the owner's explicit setting. Needs the LAN address and the device keys already used for reading. */
class TuyaActuator(
    private val enabledNow: () -> Boolean,
    private val open: () -> TuyaSession?,
    private val sessionClose: (TuyaSession) -> Unit = { it.close() },
) : GridActuator {
    override val enabled: Boolean get() = enabledNow()

    override fun readState(): Boolean? {
        if (!enabled) return null
        val s = open() ?: return null
        return try { TuyaDecode.decode(s.query()).closed } catch (e: Exception) { null } finally { sessionClose(s) }
    }

    override fun switchTo(on: Boolean, fence: DispatchFence): Boolean {
        if (!enabled || !fence.valid()) return false
        val s = open() ?: return false
        return try { TuyaSwitch.send(s, on, fence) } catch (e: Exception) { false } finally { sessionClose(s) }
    }
}
