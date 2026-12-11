package pk.nisar.solarmaster.data

import pk.nisar.solarmaster.core.*

/** FINAL-08: gathers the readiness inputs from the repositories. Must run off the main thread (one small database read). */
object ReadinessRepository {
    fun inputs(now: Long = System.currentTimeMillis()): ReadinessInputs {
        val link = DeviceLinkRepository.state.value
        val st = pk.nisar.solarmaster.service.Engine.status.value
        val inverterFresh = st != null && st.missing.isEmpty() && st.fetchedAt in 1..now && now - st.fetchedAt < 10 * 60_000L && st.updateAgeMin in 0..10
        val b = pk.nisar.solarmaster.service.TuyaMonitor.state.value
        val breakerFresh = b.reading != null && b.readAt in 1..now && now - b.readAt < 10 * 60_000L
        val db = pk.nisar.solarmaster.data.db.History.meterDatabase()
        val unverified = db?.let { runCatching { pk.nisar.solarmaster.data.db.HistorySources.unverified(it, HistoryIdentity.INVERTER).size }.getOrNull() } ?: 0
        val book = db?.let { runCatching { it.equipmentBook().active("inverter") != null }.getOrNull() } ?: false
        val meters = pk.nisar.solarmaster.data.db.MeterRepository.state.value
        val battery = BatteryRepository.state.value
        val weather = WeatherRepository.state.value
        val maintenance = pk.nisar.solarmaster.data.db.MaintenanceRepository.state.value
        return ReadinessInputs(
            member = DeviceLinkRepository.member, controller = link.status?.youAreController == true, linked = link.linked,
            inverterConfigured = Store.apiKey.isNotBlank(), inverterFresh = inverterFresh,
            breakerConfigured = Store.tuyaId.isNotBlank(), breakerFresh = breakerFresh,
            locationConfirmed = WeatherRepository.site() != null,
            inverterIdentity = EquipmentIdentity.current(EquipmentIdentity.INVERTER) != null, unverifiedHistorySources = unverified, equipmentBookHasInverter = book,
            meterBaselines = (0..1).map { pk.nisar.solarmaster.service.SimController.baseline(it) != null },
            billsPerMeter = (0..1).map { if (meters.latestBills.getOrNull(it) != null) 1 else 0 },
            reconciliationNeeded = (0..1).map { meters.allowance(it).billing?.let { w -> !w.complete } ?: false },
            batteryAnchored = battery.anchor != null, qualifiedNights = battery.nightPlan?.demand?.nights ?: 0, nightsNeeded = NightDemand.MIN_NIGHTS,
            maintenanceUnrecorded = if (maintenance.loaded) maintenance.plans.count { it.lastChecked == null } else 0,
            solarLearnedDays = weather.calibration?.days ?: 0, solarDaysNeeded = SolarForecast.MIN_LEARN_DAYS,
            batteryValidationNeeded = EquipmentProfiles.recalibration?.safetyValidationRequired == true,
        )
    }
    fun steps(now: Long = System.currentTimeMillis()) = Readiness.evaluate(inputs(now))
}
