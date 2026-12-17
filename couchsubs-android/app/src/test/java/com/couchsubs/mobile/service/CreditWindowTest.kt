// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.service

import org.junit.Assert.*
import org.junit.Test

class CreditWindowTest {
    @Test fun fourQuotesAndFiveSecondsBoundReuseWithoutRestoringStaleBalance() {
        val window = CreditWindow()
        var calls = 0
        fun remaining(now: Long, balance: Long = 1000) = window.remaining("key", 1, now) { calls++; balance }
        assertEquals(1000L, remaining(0))
        repeat(4) {
            if (it > 0) assertEquals(1000L - it * 10, remaining(it.toLong()))
            window.debit("key", 1, 10)
        }
        assertEquals(1, calls)
        assertEquals(960L, remaining(4))
        assertEquals(2, calls)
        assertEquals(900L, remaining(CreditWindow.TTL_NS + 4, 900))
        assertEquals(3, calls)
    }
    @Test fun primeDoesNotDuplicateFetchAndRejectedDebitDoesNotConsume() {
        val window = CreditWindow()
        var calls = 0
        window.prime("key", 1, 0) { calls++; 200L }
        window.prime("key", 1, 1) { calls++; 500L }
        assertEquals(1, calls)
        assertFalse(window.debit("key", 1, 201))
        assertEquals(200L, window.remaining("key", 1, 2) { error("unexpected fetch") })
        assertTrue(window.debit("key", 1, 20))
        window.release("key", 1, 20)
        assertEquals(200L, window.remaining("key", 1, 3) { error("unexpected fetch") })
        window.release("key", 2, 20)
        assertEquals(200L, window.remaining("key", 1, 4) { error("unexpected fetch") })
    }
    @Test fun keyAndEpochChangesForceFreshCheck() {
        val window = CreditWindow()
        assertEquals(200L, window.remaining("key", 1, 0) { 200 })
        window.debit("key", 1, 30)
        assertEquals(500L, window.remaining("key", 2, 1) { 500 })
        assertEquals(70L, window.remaining("new", 2, 2) { 70 })
        assertEquals(60L, window.remaining("new", 2, 3) { 60 })
    }
}
