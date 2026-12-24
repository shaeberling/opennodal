package com.saschah.opennodal.capture

import com.saschah.opennodal.math.Quaternion

/** One orientation reading: world_from_device at a sensor-clock time. */
data class OrientationSample(val tNs: Long, val q: Quaternion)

/**
 * The last few seconds of orientation, for tagging a frame with the pose at its
 * exposure midpoint. Camera and motion sensors share a clock (Android
 * elapsedRealtimeNanos; iOS host time), so a frame's timestamp indexes this.
 *
 * Thread-safe enough for one writer (the sensor callback) and readers on other
 * threads: every operation takes the lock.
 */
class OrientationBuffer(private val capacity: Int = 1024) {
    private val times = LongArray(capacity)
    private val quats = arrayOfNulls<Quaternion>(capacity)
    private var start = 0
    private var size = 0
    private val lock = SpinLock()

    fun add(sample: OrientationSample) = lock.withLock {
        if (size > 0) {
            val lastT = times[(start + size - 1) % capacity]
            if (sample.tNs <= lastT) return@withLock // out of order or duplicate
        }
        val idx = (start + size) % capacity
        times[idx] = sample.tNs
        quats[idx] = sample.q.normalized()
        if (size < capacity) size++ else start = (start + 1) % capacity
    }

    fun clear() = lock.withLock {
        size = 0
        start = 0
    }

    val count: Int get() = lock.withLock { size }

    fun latest(): OrientationSample? = lock.withLock {
        if (size == 0) null else {
            val i = (start + size - 1) % capacity
            OrientationSample(times[i], quats[i]!!)
        }
    }

    /**
     * The orientation at [tNs], SLERPed between the readings either side. Outside
     * the buffered span it is the nearest end if that is within [maxExtrapolationNs],
     * else null.
     */
    fun at(tNs: Long, maxExtrapolationNs: Long = 50_000_000L): Quaternion? = lock.withLock {
        if (size == 0) return@withLock null
        val first = start
        val last = (start + size - 1) % capacity
        if (tNs <= times[first]) {
            return@withLock if (times[first] - tNs <= maxExtrapolationNs) quats[first] else null
        }
        if (tNs >= times[last]) {
            return@withLock if (tNs - times[last] <= maxExtrapolationNs) quats[last] else null
        }
        // Binary search over the logical order.
        var lo = 0
        var hi = size - 1
        while (hi - lo > 1) {
            val mid = (lo + hi) / 2
            if (times[(start + mid) % capacity] <= tNs) lo = mid else hi = mid
        }
        val a = (start + lo) % capacity
        val b = (start + hi) % capacity
        val span = (times[b] - times[a]).toDouble()
        val t = if (span <= 0) 0.0 else (tNs - times[a]) / span
        Quaternion.slerp(quats[a]!!, quats[b]!!, t)
    }

    /** Angular speed in rad/s around [tNs]; null where the buffer does not reach. */
    fun rateAt(tNs: Long, windowNs: Long = 20_000_000L): Double? {
        val a = at(tNs - windowNs / 2, 0L) ?: return null
        val b = at(tNs + windowNs / 2, 5_000_000L) ?: return null
        return Quaternion.angle(a, b) / (windowNs / 1e9)
    }

    /** Angular speed in rad/s over roughly the last [windowNs], or null with too little history. */
    fun angularRate(windowNs: Long = 60_000_000L): Double? = lock.withLock {
        if (size < 2) return@withLock null
        val lastI = (start + size - 1) % capacity
        val tEnd = times[lastI]
        var k = size - 2
        while (k > 0 && tEnd - times[(start + k) % capacity] < windowNs) k--
        val i = (start + k) % capacity
        val dt = (tEnd - times[i]) / 1e9
        if (dt <= 0) null else Quaternion.angle(quats[i]!!, quats[lastI]!!) / dt
    }
}

/** A minimal lock that works in common code on both platforms. */
expect class SpinLock() {
    fun <T> withLock(block: () -> T): T
}
