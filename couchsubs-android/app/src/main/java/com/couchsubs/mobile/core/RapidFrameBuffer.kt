// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

/**
 * Small FIFO of immutable ROI snapshots. Never queue an entire video frame or
 * reuse decoder-owned memory. No contrast / font threshold gates capture.
 * A busy or slower OCR cannot drain an arbitrarily long video history.
 */
internal class RapidFrameBuffer<T>(
    private val capacity: Int = 5,
    private val maxAgeMs: Long = 250,
    private val sampleMs: Long = 50,
    private val discard: (T) -> Unit = {},
    private val identical: (T, T) -> Boolean,
) {
    data class Sample<T>(val capturedAt: Long, val value: T, val lastSeenAt: Long = capturedAt)
    data class Offer(val stored: Boolean, val dropped: Int)
    data class Take<T>(val sample: Sample<T>?, val dropped: Int)
    private val queue = ArrayDeque<Sample<T>>()
    private var key: Any? = null
    private var lastSample: Long? = null

    init { require(capacity > 0 && maxAgeMs > 0 && sampleMs > 0) }

    @Synchronized fun clear() {
        queue.forEach { discard(it.value) }
        queue.clear()
        key = null
        lastSample = null
    }

    private fun prepare(newKey: Any, now: Long): Int {
        var dropped = 0
        if (key != newKey || lastSample?.let { now < it } == true) {
            dropped = queue.size
            clear()
            key = newKey
        }
        while (queue.firstOrNull()?.let { now - it.lastSeenAt >= maxAgeMs } == true) {
            discard(queue.removeFirst().value)
            dropped++
        }
        return dropped
    }

    @Synchronized fun offer(newKey: Any, now: Long, copy: () -> T?): Offer {
        var dropped = prepare(newKey, now)
        if (lastSample?.let { now - it < sampleMs } == true) return Offer(false, dropped)
        lastSample = now
        val frame = copy() ?: return Offer(false, dropped)
        // Repeated pixels keep their initial timestamp, but remain eligible while still visible.
        val previous = queue.lastOrNull()
        if (previous != null && identical(previous.value, frame)) {
            discard(queue.removeLast().value)
            queue.addLast(previous.copy(value = frame, lastSeenAt = now))
            return Offer(false, dropped)
        }
        if (queue.size == capacity) { discard(queue.removeFirst().value); dropped++ }
        queue.addLast(Sample(now, frame))
        return Offer(true, dropped)
    }

    @Synchronized fun take(newKey: Any, now: Long, maxWaitMs: Long = maxAgeMs): Take<T> {
        var dropped = prepare(newKey, now)
        // Ready playback keeps FIFO among recently observed changes, not a backlog of
        // disappeared frames. A still-visible duplicate refreshes lastSeenAt only.
        while (queue.size > 1 && now - queue.last().lastSeenAt < maxWaitMs &&
            now - queue.first().lastSeenAt >= maxWaitMs) {
            discard(queue.removeFirst().value)
            dropped++
        }
        return Take(queue.removeFirstOrNull(), dropped)
    }
}
