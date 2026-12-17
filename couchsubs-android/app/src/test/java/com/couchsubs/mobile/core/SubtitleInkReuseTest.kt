// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

import org.junit.Assert.*
import org.junit.Test

class SubtitleInkReuseTest {
    private val width = 96
    private val height = 40
    private fun image(bg: Int, changed: Boolean = false, extra: Boolean = false): ByteArray {
        val pixels = ByteArray(width * height) { bg.toByte() }
        // Synthetic bright glyph-like strokes, background changes below edge threshold.
        for (y in 10..24) for (x in 12..44) {
            if (x in 12..14 || x in 27..29 || x in 42..44 || y in 10..12 || y in 22..24) {
                pixels[y * width + x] = 240.toByte()
            }
        }
        if (changed) pixels[17 * width + 12] = bg.toByte()
        if (extra) pixels[29 * width + 67] = 240.toByte()
        return pixels
    }

    @Test fun backgroundBrightnessShiftPreservesStrokeMask() {
        val a = SubtitleInkMask.of(image(30), width, height)
        val b = SubtitleInkMask.of(image(45), width, height)
        assertNotNull(a)
        assertArrayEquals(a, b)
    }

    @Test fun singleGlyphChangeAndNewDotAnywhereForceFresh() {
        val a = SubtitleInkMask.of(image(30), width, height)!!
        assertFalse(a.contentEquals(SubtitleInkMask.of(image(30, changed = true), width, height)!!))
        assertFalse(a.contentEquals(SubtitleInkMask.of(image(30, extra = true), width, height)!!))
        assertNull(SubtitleInkMask.of(ByteArray(width * height), width, height))
    }

    @Test fun twoIndependentReadsAndBoundedReuse() {
        val gate = SubtitleInkReuse()
        val mask = SubtitleInkMask.of(image(30), width, height)!!
        gate.recordFresh("region", mask, "Dur!", 100)
        assertFalse(gate.canReuse("region", mask, 200))
        gate.recordFresh("region", mask, "Dur!", 200)
        assertTrue(gate.canReuse("region", mask, 350))
        assertTrue(gate.canReuse("region", mask, 500))
        assertFalse(gate.canReuse("region", mask, 510))
        gate.recordFresh("region", mask, "Dur!", 600)
        assertFalse(gate.canReuse("region", mask, 1000))
        assertFalse(gate.canReuse("other", mask, 700))
    }

    @Test fun changesAndUncertaintyNeverQualify() {
        val gate = SubtitleInkReuse()
        val mask = SubtitleInkMask.of(image(30), width, height)!!
        val changed = SubtitleInkMask.of(image(30, extra = true), width, height)!!
        gate.recordFresh(1, mask, "Dur!", 100)
        gate.recordFresh(1, mask, "Dur!", 200)
        assertFalse(gate.canReuse(1, changed, 250))
        gate.recordFresh(1, changed, "Dur?", 300)
        assertFalse(gate.canReuse(1, changed, 350))
        gate.recordFresh(1, changed, null, 400)
        assertFalse(gate.canReuse(1, changed, 450))
    }

    @Test fun lowConfidenceAndEmptyDoNotEstablishAnchor() {
        val box = TextBox(.1,.1,.9,.5)
        assertNull(SubtitleInkReuse.confidentText(Reading.Empty))
        assertNull(SubtitleInkReuse.confidentText(Reading(listOf(TextLine("Dur!", box, confidence = .4f)))))
        assertEquals("Dur!", SubtitleInkReuse.confidentText(Reading(listOf(TextLine("Dur!", box, confidence = .95f)))))
    }
}
