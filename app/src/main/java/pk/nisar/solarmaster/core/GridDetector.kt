package pk.nisar.solarmaster.core

/**
 * Decides whether grid power is present, the way the inverter itself does.
 * The inverter drops the grid below its low limit and takes it back 10 V higher (the same
 * on the high side: drops above 280 V, returns at 270 V). The low limit depends on the
 * "AC Input Range" setting: UPS 170 V (return 180 V), Appliance 90 V (return 100 V).
 * Between the two levels the previous state is kept, so the state does not flicker.
 */
object GridDetector {
    const val HIGH_OFF = 280.0
    const val HIGH_BACK = 270.0

    fun lowOff(appliance: Boolean) = if (appliance) 90.0 else 170.0
    fun lowBack(appliance: Boolean) = if (appliance) 100.0 else 180.0

    fun isOn(acVolt: Double, wasOn: Boolean, appliance: Boolean): Boolean = when {
        acVolt < lowOff(appliance) || acVolt > HIGH_OFF -> false
        acVolt >= lowBack(appliance) && acVolt <= HIGH_BACK -> true
        else -> wasOn
    }
}
