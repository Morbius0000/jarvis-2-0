// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

/** Bounds retained idle bytes; saturation falls back to a private allocation. */
internal class RoiPool(private val limit: Int = 4 * 1024 * 1024) {
    private val idle = ArrayList<ByteArray>()
    private var bytes = 0

    @Synchronized fun borrow(size: Int): Lease {
        val index = idle.indexOfFirst { it.size == size }
        val data = if (index < 0) ByteArray(size) else idle.removeAt(index).also { bytes -= size }
        return Lease(data)
    }

    private fun recycle(data: ByteArray) = synchronized(this) {
        if (idle.size < 8 && data.size <= limit - bytes) {
            idle.add(data)
            bytes += data.size
        }
    }

    inner class Lease(val data: ByteArray) {
        private val owners = java.util.concurrent.atomic.AtomicInteger(1)
        fun retainTask() { check(owners.compareAndSet(1, 2)) }
        fun release() {
            val remaining = owners.decrementAndGet()
            check(remaining >= 0)
            if (remaining == 0) recycle(data)
        }
    }
}
