// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

/** Only idle resources are stored here; a checked-out resource belongs to the serial worker. */
internal class ReadyWarmSlot<T>(
    private val now: () -> Long,
    private val release: (T) -> Unit,
    private val ttlMs: Long,
) {
    private data class Entry<T>(val key: String, val born: Long, val resource: T, val ticket: Any = Any())
    private var idle: Entry<T>? = null

    @Synchronized fun keep(key: String, resource: T): Any {
        clear()
        return Entry(key, now(), resource).also { idle = it }.ticket
    }

    @Synchronized fun take(key: String): T? {
        val entry = idle ?: return null
        idle = null
        if (entry.key == key && now() - entry.born < ttlMs) return entry.resource
        release(entry.resource)
        return null
    }

    @Synchronized fun expire(ticket: Any) {
        if (idle?.ticket === ticket) clear()
    }

    @Synchronized fun clear() {
        val entry = idle ?: return
        idle = null
        release(entry.resource)
    }
}
