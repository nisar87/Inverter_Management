package pk.nisar.solarmaster.ui

import pk.nisar.solarmaster.data.Status
import pk.nisar.solarmaster.service.Engine

/** Invented sample readings, used only to take screenshots (adb start with --ez demo true). Never talks to the inverter or any device. */
object Demo {
    @Volatile var on = false
    fun enter() {
        on = true
        Engine.status.value = Status(
            acVolt = 0.0, acFreq = 0.0, acWatt = 0.0, acAmp = 0.0, outVolt = 230.0, outFreq = 50.0,
            pvVolt = 310.0, pvWatt = 1850.0, pvAmp = 6.0, pvEff = 0.0, temp1 = 41.0, temp2 = 38.0, fan = 0.0,
            loadW = 1240.0, loadVA = 1300.0, loadPct = 38.0, loadA = 5.4, battVolt = 52.4, battPct = 78.0,
            chgA = 12.0, chgW = 620.0, disA = 0.0, disW = 0.0, mode = "Battery", error = "", chargeMode = "Solar first",
            lastUpdate = "just now", updateAgeMin = 0, fetchedAt = System.currentTimeMillis(), acKnown = true
        )
    }
}
