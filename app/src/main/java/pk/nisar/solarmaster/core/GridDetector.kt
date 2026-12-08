package pk.nisar.solarmaster.core

/**
 * Decides whether grid power is present, the way the inverter itself does.
 * The inverter drops the grid below its low limit and takes it back 10 V higher (the same
 * on the high side: drops above 280 V, returns at 270 V). The low limit depends on the
 * "AC Input Range" setting: UPS 170 V (return 180 V), Appliance 90 V (return 100 V).
 * Between the two levels the previous state is kept, so the state does not flicker.
 * The levels come from the system profile ([GridLimits]); the defaults are the Yukon 3.2 kW values.
 */
object GridDetector {
    const val HIGH_OFF = 280.0
    const val HIGH_BACK = 270.0

    fun lowOff(appliance: Boolean, g: GridLimits = GridLimits()) = if (appliance) g.appLow else g.upsLow
    fun lowBack(appliance: Boolean, g: GridLimits = GridLimits()) = if (appliance) g.appBack else g.upsBack

    fun isOn(acVolt: Double, wasOn: Boolean, appliance: Boolean, g: GridLimits = GridLimits()): Boolean = when {
        acVolt < lowOff(appliance, g) || acVolt > g.highOff -> false
        acVolt >= lowBack(appliance, g) && acVolt <= g.highBack -> true
        else -> wasOn
    }
}
