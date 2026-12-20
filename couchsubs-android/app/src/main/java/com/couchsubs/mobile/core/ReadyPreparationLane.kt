// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Small speculative memory budget for confirmed cues, independent of the serial audio worker. */
internal class ReadyPreparationLane(
    private val countLimit: Int = 2,
    private val byteLimit: Int = 2 * 1024 * 1024,
) : AutoCloseable {
    private val worker = ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, ArrayBlockingQueue(countLimit),
        { Thread(it, "JARVIS confirmed PCM preparation").apply { isDaemon = true } })
    private val live = LinkedHashMap<FutureTask<ByteArray>, Int>()
    private var reserved = 0
    @Synchronized fun offer(bytes: Int, load: () -> ByteArray): FutureTask<ByteArray>? {
        if (bytes <= 0 || bytes > byteLimit - reserved || live.size >= countLimit) return null
        val task = FutureTask {
            load().also { require(it.size == bytes) { "PCM length changed" } }
        }
        live[task] = bytes
        reserved += bytes
        return try {
            worker.execute(task)
            task
        } catch (_: RejectedExecutionException) {
            discard(task)
            null
        }
    }

    @Synchronized fun discard(task: FutureTask<ByteArray>?) {
        if (task == null) return
        val bytes = live.remove(task) ?: return
        reserved -= bytes
        // A native/read operation may finish after cancellation. The one worker bounds that extra
        // transient allocation; its result is discarded, not published across sessions.
        task.cancel(true)
        worker.remove(task)
    }

    @Synchronized fun clear() = live.keys.toList().forEach(::discard)

    @Synchronized override fun close() {
        clear()
        worker.shutdownNow()
    }
}
