// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

/** A low-confidence OCR frame needs an independent matching observation before paid dubbing.
 * High-confidence frames and empty frames still pass immediately. No speculative spell correction.
 */
internal class DubbingReadGuard {
    private var suspect: String? = null
    private var since = 0L
    private var supported = false
    private var approved: String? = null
    var needsFreshRead = false
        private set

    fun reset() {
        suspect = null
        since = 0L
        supported = false
        approved = null
        needsFreshRead = false
    }

    fun accept(reading: Reading, now: Long, reused: Boolean): Boolean {
        val lines = reading.lines.filter { it.text.any(Char::isLetter) }
        val key = lines.joinToString("\n") { it.text.trim() }
        if (key.isEmpty()) {
            reset()
            return true
        }
        val low = lines.any { it.confidence != null && it.confidence < 0.78f }
        if (!low) {
            suspect = null
            approved = key
            needsFreshRead = false
            return true
        }
        if (approved == key && suspect == null) return true
        needsFreshRead = true
        if (reused) return false
        val plausible = lines.all { it.confidence == null || it.confidence >= 0.50f }
        if (key == suspect && now >= since && now - since <= 700L && (supported || plausible)) {
            approved = key
            suspect = null
            needsFreshRead = false
            return true
        }
        approved = null
        suspect = key
        since = now
        supported = plausible
        return false
    }
}
