// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.service

/**
 * Short-lived, pessimistic account allowance, NOT a replacement for the durable
 * session reservation or the server-side key cap. No new credit is added during
 * a session from a possibly delayed account counter. Previews always query live.
 * Only the serial provider worker uses this object.
 */
internal class CreditWindow {
    private var key: String? = null
    private var epoch = Long.MIN_VALUE
    private var allowance = 0L
    private var checkedAt = 0L
    private var quotes = 0

    @Synchronized fun remaining(secret: String, session: Long, now: Long, refresh: () -> Long): Long {
        val same = key == secret && epoch == session
        if (!same || quotes >= MAX_QUOTES || now - checkedAt !in 0 until TTL_NS || allowance < HEADROOM) {
            val actual = refresh().coerceAtLeast(0)
            allowance = if (same) minOf(allowance, actual) else actual
            key = secret
            epoch = session
            checkedAt = now
            quotes = 0
        }
        return allowance
    }

    @Synchronized fun prime(secret: String, session: Long, now: Long, refresh: () -> Long): Long {
        if (key != secret || epoch != session) return remaining(secret, session, now, refresh)
        return allowance
    }

    @Synchronized fun debit(secret: String, session: Long, amount: Int): Boolean {
        if (key != secret || epoch != session || amount <= 0 || amount > allowance) return false
        allowance -= amount
        quotes++
        return true
    }

    /** Only a transport-confirmed pre-text failure can release this local hold. */
    @Synchronized fun release(secret: String, session: Long, amount: Int) {
        if (key == secret && epoch == session && amount > 0) allowance += amount
    }

    companion object {
        const val MAX_QUOTES = 4
        const val TTL_NS = 5_000_000_000L
        private const val HEADROOM = 100L
    }
}
