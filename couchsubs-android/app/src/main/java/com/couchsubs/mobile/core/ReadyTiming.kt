// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

/** Per-read timings contain no image, OCR string or provider fields. */
internal class ReadyFrameProbe(val id: Long, val firstSeenAt: Long) {
    var turn = 0L
    var full = false
    private val values = linkedMapOf<String, Long>()

    fun stage(name: String, elapsed: Long) {
        val ms = elapsed.coerceAtLeast(0)
        DubEvents.log(name, turn, id, ms)
        values[name] = ms
        ReadyDiagnostics.record(name, ms)
    }

    fun snapshot(): String = values.entries.joinToString(" ") { (name, ms) -> "$name=$ms" }
}

internal class ReadyAudioTrace(
    val token: Long, val reportEpoch: Long, val cueId: String, val order: Int,
    val firstAt: Long, val frameId: Long?, val frameStages: String, val turn: Long = 0,
)
