package com.example.myapplication.agent.toolbox

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ResourceTrendBufferTest {

    @Test
    fun emptyBufferReturnsZeroedSummaryAndNullLatest() {
        val buffer = ResourceTrendBuffer()
        assertEquals(0, buffer.size())
        assertNull(buffer.latest())
        assertTrue(buffer.recent(10).isEmpty())

        val summary = buffer.summary()
        assertEquals(0, summary.count)
        assertEquals(0L, summary.windowMs)
        assertNull(summary.ramFreeBytes)
        assertNull(summary.storageFreeBytes)
        assertNull(summary.batteryPercent)
        assertNull(summary.batteryTempC)
        assertNull(summary.processPssKb)
        assertNull(summary.cpuLoadRatio)
        assertNull(summary.ramDeltaBytesPerMin)
        assertNull(summary.batteryDeltaPctPerHour)
        assertNull(summary.tempDeltaCPerMin)
        assertNull(summary.storageDeltaBytesPerMin)
    }

    @Test
    fun capacityValidationEnforcesConfiguredRange() {
        assertEquals(1, ResourceTrendBuffer(capacity = 1).capacity)
        assertEquals(300, ResourceTrendBuffer(capacity = 300).capacity)
        assertThrowsIllegalArg { ResourceTrendBuffer(capacity = 0) }
        assertThrowsIllegalArg { ResourceTrendBuffer(capacity = -5) }
        assertThrowsIllegalArg { ResourceTrendBuffer(capacity = 301) }
    }

    @Test
    fun ringBufferEvictsOldestAndReturnsChronologicalRecentSlice() {
        val buffer = ResourceTrendBuffer(capacity = 3)
        for (i in 1..5) {
            buffer.record(ResourceSample(timestampMs = i * 1_000L, batteryPercent = 100 - i))
        }
        assertEquals(3, buffer.size())
        assertEquals(listOf(3_000L, 4_000L, 5_000L), buffer.snapshot().map { it.timestampMs })
        assertEquals(listOf(4_000L, 5_000L), buffer.recent(2).map { it.timestampMs })
        assertEquals(5_000L, buffer.latest()?.timestampMs)
        assertTrue(buffer.recent(0).isEmpty())
        assertTrue(buffer.recent(-1).isEmpty())

        buffer.clear()
        assertEquals(0, buffer.size())
        assertNull(buffer.latest())
    }

    @Test
    fun aggregatesStatsAndExactLinearSlopesAcrossValidSamples() {
        val buffer = ResourceTrendBuffer(capacity = 10)
        val base = 1_700_000_000_000L
        // 3 samples spaced 1 minute apart:
        // RAM drops 10 MiB/min; battery drops 30%/hour (0.5%/min); temp rises 1.5 C/min; storage drops 2 MiB/min.
        val mib = 1024L * 1024L
        buffer.record(
            ResourceSample(
                timestampMs = base,
                availRamBytes = 100 * mib,
                totalRamBytes = 512 * mib,
                freeStorageBytes = 500 * mib,
                totalStorageBytes = 1024 * mib,
                batteryPercent = 80,
                batteryTempC = 32.0,
                processPssKb = 40_000L,
                cpuLoadRatio = 0.25,
            ),
        )
        buffer.record(
            ResourceSample(
                timestampMs = base + 60_000L,
                availRamBytes = 90 * mib,
                totalRamBytes = 512 * mib,
                freeStorageBytes = 498 * mib,
                totalStorageBytes = 1024 * mib,
                batteryPercent = 79,
                batteryTempC = 33.5,
                processPssKb = 45_000L,
                cpuLoadRatio = 0.50,
            ),
        )
        buffer.record(
            ResourceSample(
                timestampMs = base + 120_000L,
                availRamBytes = 80 * mib,
                totalRamBytes = 512 * mib,
                freeStorageBytes = 496 * mib,
                totalStorageBytes = 1024 * mib,
                batteryPercent = 79,
                batteryTempC = 35.0,
                processPssKb = 50_000L,
                cpuLoadRatio = 0.75,
            ),
        )

        val summary = buffer.summary()
        assertEquals(3, summary.count)
        assertEquals(120_000L, summary.windowMs)

        assertNotNull(summary.ramFreeBytes)
        val ram = summary.ramFreeBytes!!
        assertEquals(80 * mib, ram.min)
        assertEquals(100 * mib, ram.max)
        assertEquals((90 * mib).toDouble(), ram.avg, 0.01)
        assertEquals(80 * mib, ram.latest)
        assertEquals(3, ram.sampleCount)

        assertNotNull(summary.storageFreeBytes)
        val storage = summary.storageFreeBytes!!
        assertEquals(496 * mib, storage.min)
        assertEquals(500 * mib, storage.max)
        assertEquals(496 * mib, storage.latest)

        assertNotNull(summary.processPssKb)
        val pss = summary.processPssKb!!
        assertEquals(40_000L, pss.min)
        assertEquals(50_000L, pss.max)
        assertEquals(45_000.0, pss.avg, 0.01)
        assertEquals(50_000L, pss.latest)

        assertNotNull(summary.cpuLoadRatio)
        val cpu = summary.cpuLoadRatio!!
        assertEquals(0.25, cpu.min, 1e-6)
        assertEquals(0.75, cpu.max, 1e-6)
        assertEquals(0.50, cpu.avg, 1e-6)
        assertEquals(0.75, cpu.latest, 1e-6)

        assertEquals((-10 * mib).toDouble(), summary.ramDeltaBytesPerMin!!, 1.0)
        assertEquals(-30.0, summary.batteryDeltaPctPerHour!!, 1e-6)
        assertEquals(1.5, summary.tempDeltaCPerMin!!, 1e-6)
        assertEquals((-2 * mib).toDouble(), summary.storageDeltaBytesPerMin!!, 1.0)
    }

    @Test
    fun ignoresNullAndOutOfRangeSensorsWithoutPollutingAggregates() {
        val buffer = ResourceTrendBuffer(capacity = 10)
        buffer.record(
            ResourceSample(
                timestampMs = 0L,
                availRamBytes = null,
                batteryPercent = 120, // invalid
                batteryTempC = Double.NaN, // invalid
                processPssKb = -10L, // invalid
                cpuLoadRatio = 1.5, // invalid
            ),
        )
        buffer.record(
            ResourceSample(
                timestampMs = 60_000L,
                availRamBytes = 500_000L,
                batteryPercent = 65,
                batteryTempC = 36.0,
                processPssKb = 12_345L,
                cpuLoadRatio = 0.4,
            ),
        )

        val summary = buffer.summary()
        assertEquals(2, summary.count)
        assertEquals(1, summary.ramFreeBytes?.sampleCount)
        assertEquals(500_000L, summary.ramFreeBytes?.avg?.toLong())
        assertEquals(1, summary.batteryPercent?.sampleCount)
        assertEquals(65.0, summary.batteryPercent?.latest!!, 1e-6)
        assertEquals(1, summary.batteryTempC?.sampleCount)
        assertEquals(1, summary.processPssKb?.sampleCount)
        assertEquals(1, summary.cpuLoadRatio?.sampleCount)
        // Single valid point per metric -> no linear slope.
        assertNull(summary.ramDeltaBytesPerMin)
        assertNull(summary.batteryDeltaPctPerHour)
        assertNull(summary.tempDeltaCPerMin)
        assertNull(summary.storageFreeBytes)
    }

    @Test
    fun sameTimestampPointsReturnNullSlopeAndWindowFilterRespectsSpan() {
        val buffer = ResourceTrendBuffer(capacity = 10)
        buffer.record(ResourceSample(timestampMs = 1_000L, availRamBytes = 100L))
        buffer.record(ResourceSample(timestampMs = 1_000L, availRamBytes = 80L))
        val flat = buffer.summary()
        assertNull(flat.ramDeltaBytesPerMin)
        assertEquals(0L, flat.windowMs)

        buffer.record(ResourceSample(timestampMs = 61_000L, availRamBytes = 60L))
        buffer.record(ResourceSample(timestampMs = 121_000L, availRamBytes = 40L))
        val recentOnly = buffer.summary(windowMs = 60_000L)
        assertEquals(2, recentOnly.count)
        assertEquals(60_000L, recentOnly.windowMs)
        assertEquals(-20.0, recentOnly.ramDeltaBytesPerMin!!, 1e-6)
    }

    @Test
    fun concurrentWritersAndReadersStayBoundedAndConsistent() {
        val buffer = ResourceTrendBuffer(capacity = 50)
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        val done = CountDownLatch(4)
        try {
            repeat(4) { worker ->
                pool.submit {
                    start.await()
                    repeat(200) { i ->
                        buffer.record(
                            ResourceSample(
                                timestampMs = (worker * 1_000L) + i,
                                availRamBytes = (i + 1) * 1024L,
                                batteryPercent = i % 101,
                            ),
                        )
                        if (i % 20 == 0) {
                            buffer.summary()
                        }
                    }
                    done.countDown()
                }
            }
            start.countDown()
            assertTrue(done.await(10, TimeUnit.SECONDS))
            assertEquals(50, buffer.size())
            assertEquals(50, buffer.summary().count)
        } finally {
            pool.shutdownNow()
        }
    }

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
