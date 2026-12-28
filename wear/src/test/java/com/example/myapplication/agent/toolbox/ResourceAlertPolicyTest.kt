package com.example.myapplication.agent.toolbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ResourceAlertPolicyTest {

    @Test
    fun healthySampleAndTrendEmitNoAlerts() {
        val policy = ResourceAlertPolicy()
        val alerts = policy.evaluate(
            sample = ResourceSample(
                timestampMs = 1_000L,
                availRamBytes = 300L,
                totalRamBytes = 1_000L,
                freeStorageBytes = 500L * 1024L * 1024L,
                batteryPercent = 80,
                batteryTempC = 32.0,
            ),
            trend = ResourceTrendSummary(
                count = 3,
                windowMs = 60_000L,
                ramFreeBytes = null,
                storageFreeBytes = null,
                batteryPercent = null,
                batteryTempC = null,
                processPssKb = null,
                cpuLoadRatio = null,
                ramDeltaBytesPerMin = -1.0 * 1024.0 * 1024.0,
                batteryDeltaPctPerHour = -5.0,
                tempDeltaCPerMin = 0.1,
                storageDeltaBytesPerMin = 0.0,
            ),
        )
        assertTrue(alerts.isEmpty())
        assertTrue(policy.activeAlerts().isEmpty())
    }

    @Test
    fun hysteresisDeadbandPreventsFlappingAndEmitsSingleRecoveryInfo() {
        val policy = ResourceAlertPolicy(
            ResourceAlertThresholds(
                lowRamPctWarning = 15.0,
                lowRamPctCritical = 8.0,
                lowRamPctRecoverMargin = 5.0, // recover >= 20%
                cooldownMs = 60_000L,
            ),
        )

        // Drops into WARNING at 12%.
        val first = policy.evaluate(ramSample(0L, 120L))
        assertEquals(1, first.size)
        assertEquals(ResourceAlertMetric.LOW_RAM_PCT, first[0].metric)
        assertEquals(AlertSeverity.WARNING, first[0].severity)
        assertEquals("low_ram_pct_warning", first[0].messageCode)
        assertEquals(15.0, first[0].threshold, 1e-6)
        assertEquals(0L, first[0].triggeredAtMs)

        // Flaps inside deadband (18% and 12%): must stay latched with zero spam.
        assertTrue(policy.evaluate(ramSample(5_000L, 180L)).isEmpty())
        assertTrue(policy.evaluate(ramSample(10_000L, 120L)).isEmpty())
        assertTrue(policy.evaluate(ramSample(120_000L, 190L)).isEmpty())
        assertEquals(AlertSeverity.WARNING, policy.activeAlerts()[ResourceAlertMetric.LOW_RAM_PCT])

        // Clears recover margin at 20% -> single INFO recovery event.
        val recovered = policy.evaluate(ramSample(130_000L, 200L))
        assertEquals(1, recovered.size)
        assertEquals(AlertSeverity.INFO, recovered[0].severity)
        assertEquals("low_ram_pct_recovered", recovered[0].messageCode)
        assertEquals(20.0, recovered[0].threshold, 1e-6)
        assertTrue(policy.activeAlerts().isEmpty())
    }

    @Test
    fun cooldownSuppressesRepeatedWarningsWhileCriticalEscalationBypassesCooldown() {
        val policy = ResourceAlertPolicy(
            ResourceAlertThresholds(
                lowRamPctWarning = 15.0,
                lowRamPctCritical = 8.0,
                lowRamPctRecoverMargin = 5.0,
                cooldownMs = 60_000L,
            ),
        )

        assertEquals(AlertSeverity.WARNING, policy.evaluate(ramSample(0L, 140L)).single().severity)
        assertEquals(AlertSeverity.INFO, policy.evaluate(ramSample(5_000L, 250L)).single().severity)

        // Re-enters WARNING within cooldown -> suppressed.
        assertTrue(policy.evaluate(ramSample(10_000L, 140L)).isEmpty())
        assertTrue(policy.activeAlerts().isEmpty())

        // Escalates to CRITICAL within cooldown -> must emit immediately.
        val crit = policy.evaluate(ramSample(15_000L, 60L))
        assertEquals(1, crit.size)
        assertEquals(AlertSeverity.CRITICAL, crit[0].severity)
        assertEquals("low_ram_pct_critical", crit[0].messageCode)

        // De-escalates from CRITICAL to WARNING deadband (14% >= 13%) silently.
        assertTrue(policy.evaluate(ramSample(20_000L, 140L)).isEmpty())
        assertEquals(AlertSeverity.WARNING, policy.activeAlerts()[ResourceAlertMetric.LOW_RAM_PCT])

        // Recovers completely, then re-enters WARNING after cooldown elapsed -> emits again.
        assertEquals(AlertSeverity.INFO, policy.evaluate(ramSample(25_000L, 220L)).single().severity)
        val reAlert = policy.evaluate(ramSample(75_000L, 140L))
        assertEquals(1, reAlert.size)
        assertEquals(AlertSeverity.WARNING, reAlert[0].severity)
    }

    @Test
    fun triggersStorageTempBatteryAndRapidTrendAlerts() {
        val policy = ResourceAlertPolicy(ResourceAlertThresholds(cooldownMs = 10_000L))
        val mib = 1024L * 1024L
        val sample = ResourceSample(
            timestampMs = 5_000L,
            freeStorageBytes = 50L * mib, // critical (< 64 MiB)
            batteryTempC = 43.0, // warning (>= 42 C)
            batteryPercent = 9, // critical (<= 10%)
        )
        val trend = ResourceTrendSummary(
            count = 4,
            windowMs = 120_000L,
            ramFreeBytes = null,
            storageFreeBytes = null,
            batteryPercent = null,
            batteryTempC = null,
            processPssKb = null,
            cpuLoadRatio = null,
            ramDeltaBytesPerMin = -45.0 * mib, // critical drop
            batteryDeltaPctPerHour = -30.0, // warning drop
            tempDeltaCPerMin = null,
            storageDeltaBytesPerMin = null,
        )

        val alerts = policy.evaluate(sample, trend).associateBy { it.metric }
        assertEquals(AlertSeverity.CRITICAL, alerts[ResourceAlertMetric.LOW_STORAGE_BYTES]?.severity)
        assertEquals(AlertSeverity.WARNING, alerts[ResourceAlertMetric.HIGH_TEMP_C]?.severity)
        assertEquals(AlertSeverity.CRITICAL, alerts[ResourceAlertMetric.LOW_BATTERY_PCT]?.severity)
        assertEquals(AlertSeverity.CRITICAL, alerts[ResourceAlertMetric.RAPID_RAM_DROP]?.severity)
        assertEquals(AlertSeverity.WARNING, alerts[ResourceAlertMetric.RAPID_BATTERY_DROP]?.severity)
        assertEquals(45.0 * mib, alerts[ResourceAlertMetric.RAPID_RAM_DROP]!!.currentValue, 1.0)
        assertEquals(30.0, alerts[ResourceAlertMetric.RAPID_BATTERY_DROP]!!.currentValue, 1e-6)
    }

    @Test
    fun unavailableSensorsLeaveExistingStateUnchanged() {
        val policy = ResourceAlertPolicy()
        assertEquals(AlertSeverity.WARNING, policy.evaluate(ramSample(0L, 120L)).single().severity)

        // Missing RAM reading must not trigger false recovery or crash.
        val alerts = policy.evaluate(ResourceSample(timestampMs = 10_000L, availRamBytes = null, totalRamBytes = null))
        assertTrue(alerts.isEmpty())
        assertEquals(AlertSeverity.WARNING, policy.activeAlerts()[ResourceAlertMetric.LOW_RAM_PCT])

        policy.reset()
        assertTrue(policy.activeAlerts().isEmpty())
    }

    @Test
    fun invalidThresholdConfigurationIsRejected() {
        assertThrowsIllegalArg {
            ResourceAlertThresholds(lowRamPctCritical = 20.0, lowRamPctWarning = 15.0)
        }
        assertThrowsIllegalArg {
            ResourceAlertThresholds(highTempCCritical = 40.0, highTempCWarning = 42.0)
        }
        assertThrowsIllegalArg {
            ResourceAlertThresholds(cooldownMs = -1L)
        }
    }

    private fun ramSample(ts: Long, avail: Long): ResourceSample =
        ResourceSample(timestampMs = ts, availRamBytes = avail, totalRamBytes = 1_000L)

    private fun assertThrowsIllegalArg(block: () -> Unit) {
        var threw = false
        try {
            block()
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("Expected IllegalArgumentException", threw)
    }
}
