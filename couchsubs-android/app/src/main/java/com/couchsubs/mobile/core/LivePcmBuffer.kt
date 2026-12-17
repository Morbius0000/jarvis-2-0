// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

/** Bounded, thread-safe PCM handoff. Only complete 16-bit samples reach the player. */
internal class LivePcmBuffer(private val capacity: Int = VoiceArchive.MAX_BYTES) {
    data class State(val size: Int, val finished: Boolean, val failed: Boolean)
    private val pcm = ByteArray(capacity)
    private var size = 0
    private var finished = false
    private var failed = false

    @Synchronized fun append(chunk: ByteArray): Boolean {
        if (finished || failed || chunk.isEmpty()) return false
        if (chunk.size > capacity - size) {
            failed = true
            finished = true
            return false
        }
        chunk.copyInto(pcm, size)
        size += chunk.size
        return true
    }

    @Synchronized fun state() = State(size, finished, failed)

    @Synchronized fun finish(success: Boolean) {
        if (!success || size < 2 || size % 2 != 0) failed = true
        finished = true
    }

    @Synchronized fun read(offset: Int, maximum: Int): ByteArray? {
        if (failed || offset < 0 || offset % 2 != 0 || offset > size || maximum < 2) return null
        val count = minOf(size - offset, maximum).let { it - it % 2 }
        return if (count == 0) null else pcm.copyOfRange(offset, offset + count)
    }
}
