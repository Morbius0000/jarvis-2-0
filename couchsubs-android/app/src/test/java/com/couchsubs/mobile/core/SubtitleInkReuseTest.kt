// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

import org.junit.Assert.*
import org.junit.Test

class SubtitleInkReuseTest {
    private val width = 96
    private val height = 40
    private fun image(bg: Int = 30) = ByteArray(width * height) { bg.toByte() }
    private fun identity(pixels: ByteArray) = SubtitleFrameIdentity.of(pixels, width, height)!!
    private val longText = "Buradan hemen gidelim."

    @Test fun everyLumaChangeForcesFreshEvenLowContrastOrOffOldGlyph() {
        val a = identity(image())
        val b = image().apply { this[17 * width + 13] = 31 }
        val c = image().apply { this[lastIndex] = 32 }
        assertFalse(a.contentEquals(identity(b)))
        assertFalse(a.contentEquals(identity(c)))
        assertFalse(a.contentEquals(identity(image(45))))
        assertArrayEquals(a, identity(image()))
    }

    @Test fun identityIsIndependentOfMutableInputAndIgnoresNeutralChroma() {
        val raw = image()
        val a = identity(raw)
        raw[0] = 31
        assertFalse(a.contentEquals(identity(raw)))
        val nv21 = image() + ByteArray(width * height / 2) { 128.toByte() }
        assertArrayEquals(a, identity(nv21))
        assertNull(SubtitleFrameIdentity.of(ByteArray(4), width, height))
    }

    @Test fun twoIndependentReadsAndSingleBoundedReuse() {
        val gate = SubtitleInkReuse()
        val frame = identity(image())
        gate.recordFresh("region", frame, longText, 100)
        assertFalse(gate.canReuse("region", frame, 200))
        gate.recordFresh("region", frame, longText, 200)
        assertTrue(gate.canReuse("region", frame, 350))
        assertFalse(gate.canReuse("region", frame, 400))
        gate.recordFresh("region", frame, longText, 600)
        assertFalse(gate.canReuse("region", frame, 850))
        assertFalse(gate.canReuse("other", frame, 700))
    }

    @Test fun changesAndUncertaintyNeverQualify() {
        val gate = SubtitleInkReuse()
        val frame = identity(image())
        val changed = identity(image().apply { this[200] = 31 })
        gate.recordFresh(1, frame, longText, 100)
        gate.recordFresh(1, frame, longText, 200)
        assertFalse(gate.canReuse(1, changed, 250))
        gate.recordFresh(1, changed, "Buradan hemen gidelim?", 300)
        assertFalse(gate.canReuse(1, changed, 350))
        gate.recordFresh(1, changed, null, 400)
        assertFalse(gate.canReuse(1, changed, 450))
    }

    @Test fun shortLowConfidenceAndEmptyDoNotEstablishAnchor() {
        val box = TextBox(.1,.1,.9,.5)
        assertNull(SubtitleInkReuse.confidentText(Reading.Empty))
        assertNull(SubtitleInkReuse.confidentText(Reading(listOf(TextLine("Dur!", box, confidence = .99f)))))
        assertNull(SubtitleInkReuse.confidentText(Reading(listOf(TextLine(longText, box, confidence = .4f)))))
        assertEquals(longText, SubtitleInkReuse.confidentText(Reading(listOf(TextLine(longText, box, confidence = .95f)))))
    }
}
