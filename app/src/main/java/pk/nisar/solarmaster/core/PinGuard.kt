package pk.nisar.solarmaster.core

import pk.nisar.solarmaster.data.Store

/** Slows down guessing of the passcode: 5 wrong tries lock it for 1 minute, then 5, then 15 minutes. */
object PinGuard {
    fun lockMillis(fails: Int): Long = when {
        fails < 5 -> 0L
        fails == 5 -> 60_000L
        fails == 6 -> 5 * 60_000L
        else -> 15 * 60_000L
    }

    /** Milliseconds left until another try is allowed, 0 when allowed. */
    fun waitLeft(fails: Int, lastFailAt: Long, now: Long): Long = (lastFailAt + lockMillis(fails) - now).coerceAtLeast(0L)

    fun waitLeft(now: Long = System.currentTimeMillis()) = waitLeft(Store.i("pin_fails", 0), Store.l("pin_last_fail", 0), now)

    fun failed() { Store.set("pin_fails", Store.i("pin_fails", 0) + 1); Store.set("pin_last_fail", System.currentTimeMillis()) }

    fun succeeded() { Store.set("pin_fails", 0) }
}
