// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

/** A delayed ready line must not play over a different, more recent visible line. */
internal class ReadyPlaybackFence {
    companion object {
        const val MAX_AGE_MS = 4_000L
        fun expired(now: Long, capturedAt: Long): Boolean = now - capturedAt >= MAX_AGE_MS
    }

    private var generation = Int.MIN_VALUE
    private var latestCapture = Long.MIN_VALUE
    @Synchronized fun mark(generation: Int, capturedAt: Long) {
        if (generation < this.generation) return
        if (generation != this.generation) {
            this.generation = generation
            latestCapture = Long.MIN_VALUE
        }
        latestCapture = maxOf(latestCapture, capturedAt)
    }
    @Synchronized fun overtaken(generation: Int, capturedAt: Long): Boolean =
        generation < this.generation || (generation == this.generation && capturedAt < latestCapture)
}
