package com.example.myapplication.agent.toolbox

/**
 * Single point-in-time resource sample matching `WatchResourceObservation` conventions.
 *
 * All sensor fields are nullable so unavailable or untrustworthy platform readings are ignored
 * during aggregation instead of distorting trends with synthetic zeros.
 */
data class ResourceSample(
    val timestampMs: Long,
    val availRamBytes: Long? = null,
    val totalRamBytes: Long? = null,
    val freeStorageBytes: Long? = null,
    val totalStorageBytes: Long? = null,
    val batteryPercent: Int? = null,
    val batteryTempC: Double? = null,
    val processPssKb: Long? = null,
    val cpuLoadRatio: Double? = null,
)

/** Summary statistics for a Long-valued resource series. */
data class LongSeriesStats(
    val min: Long,
    val max: Long,
    val avg: Double,
    val latest: Long,
    val sampleCount: Int,
)

/** Summary statistics for a Double-valued resource series. */
data class DoubleSeriesStats(
    val min: Double,
    val max: Double,
    val avg: Double,
    val latest: Double,
    val sampleCount: Int,
)

/**
 * Aggregated metrics and ordinary-least-squares linear slope deltas across buffered samples.
 *
 * Slope fields are `null` when fewer than two valid samples exist or all valid samples share
 * the same timestamp.
 */
data class ResourceTrendSummary(
    val count: Int,
    val windowMs: Long,
    val ramFreeBytes: LongSeriesStats?,
    val storageFreeBytes: LongSeriesStats?,
    val batteryPercent: DoubleSeriesStats?,
    val batteryTempC: DoubleSeriesStats?,
    val processPssKb: LongSeriesStats?,
    val cpuLoadRatio: DoubleSeriesStats?,
    val ramDeltaBytesPerMin: Double?,
    val batteryDeltaPctPerHour: Double?,
    val tempDeltaCPerMin: Double?,
    val storageDeltaBytesPerMin: Double?,
)

/**
 * Thread-safe bounded ring buffer retaining recent watch resource samples for trend analysis.
 *
 * Pure Kotlin with no Android or JSON dependencies. Use [WatchResourceObservation] at the call
 * site to normalize Android monitor payloads before constructing [ResourceSample].
 */
class ResourceTrendBuffer(
    val capacity: Int = DEFAULT_CAPACITY,
) {
    init {
        require(capacity in MIN_CAPACITY..MAX_CAPACITY) {
            "capacity must be in $MIN_CAPACITY..$MAX_CAPACITY, got $capacity"
        }
    }

    private val lock = Any()
    private val ring = arrayOfNulls<ResourceSample>(capacity)
    private var head = 0
    private var size = 0

    /** Appends [sample], overwriting the oldest entry when full. */
    fun record(sample: ResourceSample) {
        synchronized(lock) {
            if (size < capacity) {
                ring[(head + size) % capacity] = sample
                size++
            } else {
                ring[head] = sample
                head = (head + 1) % capacity
            }
        }
    }

    /** Returns the number of samples currently retained. */
    fun size(): Int = synchronized(lock) { size }

    /** Returns the most recently recorded sample, or `null` if empty. */
    fun latest(): ResourceSample? = synchronized(lock) {
        if (size == 0) null else ring[(head + size - 1) % capacity]
    }

    /** Returns up to [limit] most recent samples in chronological (oldest-to-newest) order. */
    fun recent(limit: Int = capacity): List<ResourceSample> {
        if (limit <= 0) return emptyList()
        return synchronized(lock) {
            val count = minOf(limit, size)
            val startOffset = size - count
            List(count) { i ->
                checkNotNull(ring[(head + startOffset + i) % capacity])
            }
        }
    }

    /** Returns all retained samples in chronological (oldest-to-newest) order. */
    fun snapshot(): List<ResourceSample> = recent(capacity)

    /** Removes all buffered samples. */
    fun clear() {
        synchronized(lock) {
            for (i in ring.indices) {
                ring[i] = null
            }
            head = 0
            size = 0
        }
    }

    /**
     * Computes summary statistics and linear slopes across retained samples.
     *
     * When [windowMs] is non-null, only samples whose timestamp is within `[maxTs - windowMs, maxTs]`
     * are included.
     */
    fun summary(windowMs: Long? = null): ResourceTrendSummary {
        require(windowMs == null || windowMs >= 0L) { "windowMs must be non-negative" }
        val all = snapshot()
        if (all.isEmpty()) return EMPTY_SUMMARY

        val selected = if (windowMs == null) {
            all
        } else {
            val maxTs = all.maxOf { it.timestampMs }
            all.filter { sample ->
                val delta = maxTs - sample.timestampMs
                sample.timestampMs >= maxTs || (delta >= 0L && delta <= windowMs)
            }
        }
        if (selected.isEmpty()) return EMPTY_SUMMARY

        val minTs = selected.minOf { it.timestampMs }
        val maxTs = selected.maxOf { it.timestampMs }
        val spanMs = if (maxTs >= minTs) maxTs - minTs else 0L

        val ramPoints = selected.mapNotNull { s ->
            s.availRamBytes?.takeIf { it >= 0L }?.let { s.timestampMs to it }
        }
        val storagePoints = selected.mapNotNull { s ->
            s.freeStorageBytes?.takeIf { it >= 0L }?.let { s.timestampMs to it }
        }
        val batteryPoints = selected.mapNotNull { s ->
            s.batteryPercent?.takeIf { it in 0..100 }?.let { s.timestampMs to it.toDouble() }
        }
        val tempPoints = selected.mapNotNull { s ->
            s.batteryTempC?.takeIf { it.isFinite() && it in MIN_TEMP_C..MAX_TEMP_C }
                ?.let { s.timestampMs to it }
        }
        val pssPoints = selected.mapNotNull { s ->
            s.processPssKb?.takeIf { it >= 0L }?.let { s.timestampMs to it }
        }
        val cpuPoints = selected.mapNotNull { s ->
            s.cpuLoadRatio?.takeIf { it.isFinite() && it in 0.0..1.0 }
                ?.let { s.timestampMs to it }
        }

        return ResourceTrendSummary(
            count = selected.size,
            windowMs = spanMs,
            ramFreeBytes = longStats(ramPoints),
            storageFreeBytes = longStats(storagePoints),
            batteryPercent = doubleStats(batteryPoints),
            batteryTempC = doubleStats(tempPoints),
            processPssKb = longStats(pssPoints),
            cpuLoadRatio = doubleStats(cpuPoints),
            ramDeltaBytesPerMin = linearSlopePerUnit(ramPoints.map { it.first to it.second.toDouble() }, MS_PER_MIN),
            batteryDeltaPctPerHour = linearSlopePerUnit(batteryPoints, MS_PER_HOUR),
            tempDeltaCPerMin = linearSlopePerUnit(tempPoints, MS_PER_MIN),
            storageDeltaBytesPerMin = linearSlopePerUnit(storagePoints.map { it.first to it.second.toDouble() }, MS_PER_MIN),
        )
    }

    private fun longStats(points: List<Pair<Long, Long>>): LongSeriesStats? {
        if (points.isEmpty()) return null
        var minVal = Long.MAX_VALUE
        var maxVal = Long.MIN_VALUE
        var sum = 0.0
        for ((_, value) in points) {
            if (value < minVal) minVal = value
            if (value > maxVal) maxVal = value
            sum += value.toDouble()
        }
        return LongSeriesStats(
            min = minVal,
            max = maxVal,
            avg = sum / points.size,
            latest = points.last().second,
            sampleCount = points.size,
        )
    }

    private fun doubleStats(points: List<Pair<Long, Double>>): DoubleSeriesStats? {
        if (points.isEmpty()) return null
        var minVal = Double.POSITIVE_INFINITY
        var maxVal = Double.NEGATIVE_INFINITY
        var sum = 0.0
        for ((_, value) in points) {
            if (value < minVal) minVal = value
            if (value > maxVal) maxVal = value
            sum += value
        }
        return DoubleSeriesStats(
            min = minVal,
            max = maxVal,
            avg = sum / points.size,
            latest = points.last().second,
            sampleCount = points.size,
        )
    }

    /**
     * Computes ordinary-least-squares slope in units of `value / unitMs`.
     * Shifts timestamps relative to the first sample to avoid floating-point cancellation on epoch ms.
     */
    private fun linearSlopePerUnit(points: List<Pair<Long, Double>>, unitMs: Double): Double? {
        if (points.size < 2) return null
        val t0 = points[0].first
        var sumX = 0.0
        var sumY = 0.0
        for ((t, y) in points) {
            sumX += (t - t0).toDouble() / unitMs
            sumY += y
        }
        val meanX = sumX / points.size
        val meanY = sumY / points.size
        var num = 0.0
        var den = 0.0
        for ((t, y) in points) {
            val dx = (t - t0).toDouble() / unitMs - meanX
            val dy = y - meanY
            num += dx * dy
            den += dx * dx
        }
        if (den == 0.0 || !den.isFinite()) return null
        return (num / den).takeIf { it.isFinite() }
    }

    companion object {
        const val MIN_CAPACITY = 1
        const val MAX_CAPACITY = 300
        const val DEFAULT_CAPACITY = 60

        private const val MIN_TEMP_C = -50.0
        private const val MAX_TEMP_C = 100.0
        private const val MS_PER_MIN = 60_000.0
        private const val MS_PER_HOUR = 3_600_000.0

        private val EMPTY_SUMMARY = ResourceTrendSummary(
            count = 0,
            windowMs = 0L,
            ramFreeBytes = null,
            storageFreeBytes = null,
            batteryPercent = null,
            batteryTempC = null,
            processPssKb = null,
            cpuLoadRatio = null,
            ramDeltaBytesPerMin = null,
            batteryDeltaPctPerHour = null,
            tempDeltaCPerMin = null,
            storageDeltaBytesPerMin = null,
        )
    }
}
