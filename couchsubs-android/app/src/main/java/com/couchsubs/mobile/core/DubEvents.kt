// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

/** Numeric identifiers only. Serialization and I/O run on the export worker. */
internal object DubEvents {
    private data class Row(val ns: Long, val stage: String, val turn: Long, val frame: Long, val ms: Long)
    private val ids = java.util.concurrent.atomic.AtomicLong()
    fun next() = ids.incrementAndGet()
    private val rows = ArrayDeque<Row>()
    private var discarded = 0L

    @Synchronized fun log(stage: String, turn: Long = 0, frame: Long = 0, ms: Long = 0) {
        if (!Alpha20.events) return
        if (rows.size >= 65536) {
            rows.removeFirst()
            discarded++
        }
        rows.addLast(Row(System.nanoTime(), stage, turn, frame, ms))
    }

    fun export(out: java.io.Writer) {
        val (lost, snapshot) = synchronized(this) { discarded to rows.toList() }
        out.appendLine("""{"schema":1,"clock":"nanoTime","discarded":$lost}""")
        for (r in snapshot) {
            out.appendLine("""{"ns":${r.ns},"stage":"${r.stage}","turn":${r.turn},"frame":${r.frame},"ms":${r.ms}}""")
        }
    }
}
