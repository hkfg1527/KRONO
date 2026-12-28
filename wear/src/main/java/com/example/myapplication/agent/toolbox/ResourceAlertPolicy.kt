package com.example.myapplication.agent.toolbox

/** Severity level emitted by [ResourceAlertPolicy]. */
enum class AlertSeverity {
    INFO,
    WARNING,
    CRITICAL,
}

/** Monitored resource condition identifier. */
enum class ResourceAlertMetric(val id: String) {
    LOW_RAM_PCT("low_ram_pct"),
    LOW_STORAGE_BYTES("low_storage_bytes"),
    HIGH_TEMP_C("high_temp_c"),
    LOW_BATTERY_PCT("low_battery_pct"),
    RAPID_RAM_DROP("rapid_ram_drop_bytes_per_min"),
    RAPID_BATTERY_DROP("rapid_battery_drop_pct_per_hour"),
}

/**
 * Configurable warning/critical thresholds, recovery hysteresis margins, and anti-flap cooldown.
 */
data class ResourceAlertThresholds(
    val lowRamPctWarning: Double = 15.0,
    val lowRamPctCritical: Double = 8.0,
    val lowRamPctRecoverMargin: Double = 5.0,
    val lowStorageBytesWarning: Long = 200L * 1024L * 1024L,
    val lowStorageBytesCritical: Long = 64L * 1024L * 1024L,
    val lowStorageBytesRecoverMargin: Long = 50L * 1024L * 1024L,
    val highTempCWarning: Double = 42.0,
    val highTempCCritical: Double = 46.0,
    val highTempCRecoverMargin: Double = 2.0,
    val lowBatteryPctWarning: Double = 20.0,
    val lowBatteryPctCritical: Double = 10.0,
    val lowBatteryPctRecoverMargin: Double = 5.0,
    val rapidRamDropBytesPerMinWarning: Double = 16.0 * 1024.0 * 1024.0,
    val rapidRamDropBytesPerMinCritical: Double = 40.0 * 1024.0 * 1024.0,
    val rapidRamDropBytesPerMinRecoverMargin: Double = 4.0 * 1024.0 * 1024.0,
    val rapidBatteryDropPctPerHourWarning: Double = 25.0,
    val rapidBatteryDropPctPerHourCritical: Double = 50.0,
    val rapidBatteryDropPctPerHourRecoverMargin: Double = 5.0,
    val cooldownMs: Long = 60_000L,
) {
    init {
        require(lowRamPctWarning.isFinite() && lowRamPctCritical.isFinite() && lowRamPctRecoverMargin.isFinite())
        require(lowRamPctCritical in 0.0..lowRamPctWarning && lowRamPctWarning <= 100.0)
        require(lowRamPctRecoverMargin >= 0.0)

        require(lowStorageBytesCritical in 0L..lowStorageBytesWarning)
        require(lowStorageBytesRecoverMargin >= 0L)

        require(highTempCWarning.isFinite() && highTempCCritical.isFinite() && highTempCRecoverMargin.isFinite())
        require(highTempCCritical >= highTempCWarning && highTempCRecoverMargin >= 0.0)

        require(lowBatteryPctWarning.isFinite() && lowBatteryPctCritical.isFinite() && lowBatteryPctRecoverMargin.isFinite())
        require(lowBatteryPctCritical in 0.0..lowBatteryPctWarning && lowBatteryPctWarning <= 100.0)
        require(lowBatteryPctRecoverMargin >= 0.0)

        require(
            rapidRamDropBytesPerMinWarning.isFinite() &&
                rapidRamDropBytesPerMinCritical.isFinite() &&
                rapidRamDropBytesPerMinRecoverMargin.isFinite(),
        )
        require(
            rapidRamDropBytesPerMinWarning >= 0.0 &&
                rapidRamDropBytesPerMinCritical >= rapidRamDropBytesPerMinWarning &&
                rapidRamDropBytesPerMinRecoverMargin >= 0.0,
        )

        require(
            rapidBatteryDropPctPerHourWarning.isFinite() &&
                rapidBatteryDropPctPerHourCritical.isFinite() &&
                rapidBatteryDropPctPerHourRecoverMargin.isFinite(),
        )
        require(
            rapidBatteryDropPctPerHourWarning >= 0.0 &&
                rapidBatteryDropPctPerHourCritical >= rapidBatteryDropPctPerHourWarning &&
                rapidBatteryDropPctPerHourRecoverMargin >= 0.0,
        )

        require(cooldownMs >= 0L) { "cooldownMs must be non-negative" }
    }
}

/** Structured alert event produced when a metric crosses a threshold or recovers. */
data class ResourceAlert(
    val metric: ResourceAlertMetric,
    val severity: AlertSeverity,
    val currentValue: Double,
    val threshold: Double,
    val messageCode: String,
    val triggeredAtMs: Long,
)

/**
 * Deterministic stateful alert evaluator with hysteresis deadbands and per-metric cooldown.
 *
 * Behavior:
 * - Crossing into `WARNING` or `CRITICAL` emits an alert once per episode, subject to `cooldownMs`
 *   after a prior emission of the same or higher severity.
 * - Escalating directly to `CRITICAL` bypasses cooldown so critical transitions surface immediately.
 * - Recovery requires clearing the threshold plus its hysteresis margin, emitting one `INFO` event
 *   with `<metric_id>_recovered`.
 * - Unavailable (`null` / non-finite) sensors leave existing metric state untouched.
 */
class ResourceAlertPolicy(
    private val thresholds: ResourceAlertThresholds = ResourceAlertThresholds(),
) {
    private data class MetricState(
        var activeSeverity: AlertSeverity? = null,
        var lastEmittedAtMs: Long? = null,
        var lastEmittedSeverity: AlertSeverity? = null,
    )

    private val lock = Any()
    private val states = HashMap<ResourceAlertMetric, MetricState>()

    /** Evaluates [sample] and optional [trend] at [nowMs], returning newly emitted alerts. */
    fun evaluate(
        sample: ResourceSample,
        trend: ResourceTrendSummary? = null,
        nowMs: Long = sample.timestampMs,
    ): List<ResourceAlert> = synchronized(lock) {
        val alerts = ArrayList<ResourceAlert>()

        val availRamPct = computeAvailRamPct(sample)
        evaluateLowIsBad(
            metric = ResourceAlertMetric.LOW_RAM_PCT,
            value = availRamPct,
            warning = thresholds.lowRamPctWarning,
            critical = thresholds.lowRamPctCritical,
            recoverMargin = thresholds.lowRamPctRecoverMargin,
            maxBound = 100.0,
            nowMs = nowMs,
            out = alerts,
        )

        val storageBytes = sample.freeStorageBytes?.takeIf { it >= 0L }?.toDouble()
        evaluateLowIsBad(
            metric = ResourceAlertMetric.LOW_STORAGE_BYTES,
            value = storageBytes,
            warning = thresholds.lowStorageBytesWarning.toDouble(),
            critical = thresholds.lowStorageBytesCritical.toDouble(),
            recoverMargin = thresholds.lowStorageBytesRecoverMargin.toDouble(),
            maxBound = Double.POSITIVE_INFINITY,
            nowMs = nowMs,
            out = alerts,
        )

        val tempC = sample.batteryTempC?.takeIf { it.isFinite() }
        evaluateHighIsBad(
            metric = ResourceAlertMetric.HIGH_TEMP_C,
            value = tempC,
            warning = thresholds.highTempCWarning,
            critical = thresholds.highTempCCritical,
            recoverMargin = thresholds.highTempCRecoverMargin,
            minBound = Double.NEGATIVE_INFINITY,
            nowMs = nowMs,
            out = alerts,
        )

        val batteryPct = sample.batteryPercent?.takeIf { it in 0..100 }?.toDouble()
        evaluateLowIsBad(
            metric = ResourceAlertMetric.LOW_BATTERY_PCT,
            value = batteryPct,
            warning = thresholds.lowBatteryPctWarning,
            critical = thresholds.lowBatteryPctCritical,
            recoverMargin = thresholds.lowBatteryPctRecoverMargin,
            maxBound = 100.0,
            nowMs = nowMs,
            out = alerts,
        )

        val ramDropPerMin = trend?.ramDeltaBytesPerMin?.takeIf { it.isFinite() }?.let { -it }
        evaluateHighIsBad(
            metric = ResourceAlertMetric.RAPID_RAM_DROP,
            value = ramDropPerMin,
            warning = thresholds.rapidRamDropBytesPerMinWarning,
            critical = thresholds.rapidRamDropBytesPerMinCritical,
            recoverMargin = thresholds.rapidRamDropBytesPerMinRecoverMargin,
            minBound = 0.0,
            nowMs = nowMs,
            out = alerts,
        )

        val batteryDropPerHour = trend?.batteryDeltaPctPerHour?.takeIf { it.isFinite() }?.let { -it }
        evaluateHighIsBad(
            metric = ResourceAlertMetric.RAPID_BATTERY_DROP,
            value = batteryDropPerHour,
            warning = thresholds.rapidBatteryDropPctPerHourWarning,
            critical = thresholds.rapidBatteryDropPctPerHourCritical,
            recoverMargin = thresholds.rapidBatteryDropPctPerHourRecoverMargin,
            minBound = 0.0,
            nowMs = nowMs,
            out = alerts,
        )

        alerts
    }

    /** Returns currently active (unrecovered) alerts keyed by metric. */
    fun activeAlerts(): Map<ResourceAlertMetric, AlertSeverity> = synchronized(lock) {
        states.entries
            .mapNotNull { (metric, state) -> state.activeSeverity?.let { metric to it } }
            .toMap()
    }

    /** Clears all tracked hysteresis and cooldown state. */
    fun reset() {
        synchronized(lock) {
            states.clear()
        }
    }

    private fun computeAvailRamPct(sample: ResourceSample): Double? {
        val avail = sample.availRamBytes ?: return null
        val total = sample.totalRamBytes ?: return null
        if (avail < 0L || total <= 0L) return null
        return ((avail.toDouble() / total.toDouble()) * 100.0).coerceIn(0.0, 100.0)
    }

    private fun evaluateLowIsBad(
        metric: ResourceAlertMetric,
        value: Double?,
        warning: Double,
        critical: Double,
        recoverMargin: Double,
        maxBound: Double,
        nowMs: Long,
        out: MutableList<ResourceAlert>,
    ) {
        if (value == null || !value.isFinite()) return
        val warnRecover = minOf(maxBound, warning + recoverMargin)
        val critRecover = minOf(maxBound, critical + recoverMargin)
        applyTransition(
            metric = metric,
            value = value,
            isCritical = value <= critical,
            isWarning = value <= warning,
            isRecoveredFromWarning = value >= warnRecover,
            isRecoveredFromCritical = value >= critRecover,
            warningThreshold = warning,
            criticalThreshold = critical,
            recoverThreshold = warnRecover,
            nowMs = nowMs,
            out = out,
        )
    }

    private fun evaluateHighIsBad(
        metric: ResourceAlertMetric,
        value: Double?,
        warning: Double,
        critical: Double,
        recoverMargin: Double,
        minBound: Double,
        nowMs: Long,
        out: MutableList<ResourceAlert>,
    ) {
        if (value == null || !value.isFinite()) return
        val warnRecover = maxOf(minBound, warning - recoverMargin)
        val critRecover = maxOf(minBound, critical - recoverMargin)
        applyTransition(
            metric = metric,
            value = value,
            isCritical = value >= critical,
            isWarning = value >= warning,
            isRecoveredFromWarning = value <= warnRecover,
            isRecoveredFromCritical = value <= critRecover,
            warningThreshold = warning,
            criticalThreshold = critical,
            recoverThreshold = warnRecover,
            nowMs = nowMs,
            out = out,
        )
    }

    private fun applyTransition(
        metric: ResourceAlertMetric,
        value: Double,
        isCritical: Boolean,
        isWarning: Boolean,
        isRecoveredFromWarning: Boolean,
        isRecoveredFromCritical: Boolean,
        warningThreshold: Double,
        criticalThreshold: Double,
        recoverThreshold: Double,
        nowMs: Long,
        out: MutableList<ResourceAlert>,
    ) {
        val state = states.getOrPut(metric) { MetricState() }
        val current = state.activeSeverity

        val targetSeverity = when (current) {
            null -> when {
                isCritical -> AlertSeverity.CRITICAL
                isWarning -> AlertSeverity.WARNING
                else -> null
            }

            AlertSeverity.WARNING -> when {
                isCritical -> AlertSeverity.CRITICAL
                isRecoveredFromWarning -> null
                else -> AlertSeverity.WARNING
            }

            AlertSeverity.CRITICAL -> when {
                isRecoveredFromWarning -> null
                isRecoveredFromCritical -> AlertSeverity.WARNING
                else -> AlertSeverity.CRITICAL
            }

            AlertSeverity.INFO -> null
        }

        if (targetSeverity == current) return

        // Recovery clears the active episode and emits a single INFO event.
        if (targetSeverity == null) {
            state.activeSeverity = null
            out.add(
                ResourceAlert(
                    metric = metric,
                    severity = AlertSeverity.INFO,
                    currentValue = value,
                    threshold = recoverThreshold,
                    messageCode = "${metric.id}_recovered",
                    triggeredAtMs = nowMs,
                ),
            )
            return
        }

        // De-escalation from CRITICAL to WARNING updates active state silently.
        if (current == AlertSeverity.CRITICAL && targetSeverity == AlertSeverity.WARNING) {
            state.activeSeverity = AlertSeverity.WARNING
            return
        }

        // Escalation to CRITICAL bypasses cooldown so severe degradation is never delayed.
        val isCriticalEscalation = targetSeverity == AlertSeverity.CRITICAL &&
            state.lastEmittedSeverity != AlertSeverity.CRITICAL
        val lastEmit = state.lastEmittedAtMs
        val cooldownSatisfied = lastEmit == null ||
            (nowMs >= lastEmit && (nowMs - lastEmit) >= thresholds.cooldownMs)

        if (!isCriticalEscalation && !cooldownSatisfied) {
            return
        }

        state.activeSeverity = targetSeverity
        state.lastEmittedAtMs = nowMs
        state.lastEmittedSeverity = targetSeverity

        val (threshold, suffix) = if (targetSeverity == AlertSeverity.CRITICAL) {
            criticalThreshold to "critical"
        } else {
            warningThreshold to "warning"
        }
        out.add(
            ResourceAlert(
                metric = metric,
                severity = targetSeverity,
                currentValue = value,
                threshold = threshold,
                messageCode = "${metric.id}_$suffix",
                triggeredAtMs = nowMs,
            ),
        )
    }
}
