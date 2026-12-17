// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

import org.junit.Assert.*
import org.junit.Test

class DubbingReadGuardTest {
    private fun row(text: String, confidence: Float?) = Reading(listOf(TextLine(text, confidence = confidence)))

    @Test fun cleanFastLinePassesImmediately() {
        val guard = DubbingReadGuard()
        assertTrue(guard.accept(row("Aloy: Hayır!", 0.95f), 0, false))
        assertFalse(guard.needsFreshRead)
    }

    @Test fun reusedFrameDoesNotConfirmMisreadAndCleanReplacementWins() {
        val guard = DubbingReadGuard()
        val bad = row("Kargirna gikan", 0.63f)
        assertFalse(guard.accept(bad, 0, false))
        assertTrue(guard.needsFreshRead)
        assertFalse(guard.accept(bad, 150, true))
        assertTrue(guard.accept(row("Karşıma çıkan", 0.95f), 200, false))
        assertFalse(guard.needsFreshRead)
    }

    @Test fun independentAgreementAndVeryLowConfidence() {
        val guard = DubbingReadGuard()
        val mid = row("Aloy: Buradan ayrılabilirim.", 0.70f)
        assertFalse(guard.accept(mid, 0, false))
        assertTrue(guard.accept(mid, 150, false))
        assertTrue(guard.accept(mid, 200, true))
        val bad = row("Gkdiken fopla", 0.20f)
        assertFalse(guard.accept(bad, 300, false))
        assertFalse(guard.accept(bad, 450, false))
        assertTrue(guard.accept(Reading.Empty, 600, false))
        assertFalse(guard.needsFreshRead)
    }

    @Test fun staleAgreementCannotConfirm() {
        val guard = DubbingReadGuard()
        val mid = row("Bekle.", 0.7f)
        assertFalse(guard.accept(mid, 0, false))
        assertFalse(guard.accept(mid, 800, false))
        assertTrue(guard.accept(mid, 950, false))
    }
}
