// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

import org.junit.Assert.*
import org.junit.Test

class RapidDialogueCaptureTest {
    @Test fun busyOcrKeepsShortFrameInTimestampOrder() {
        val buffer = RapidFrameBuffer<String> { a,b -> a == b }
        assertTrue(buffer.offer("area", 100) { "Dur!" }.stored)
        assertFalse(buffer.offer("area", 130) { "not sampled" }.stored)
        assertTrue(buffer.offer("area", 150) { "Kaç!" }.stored)
        assertTrue(buffer.offer("area", 200) { "Gidelim!" }.stored)
        assertEquals("Dur!", buffer.take("area", 220).sample?.value)
        assertEquals(150L, buffer.take("area", 220).sample?.capturedAt)
        assertEquals("Gidelim!", buffer.take("area", 220).sample?.value)
    }
    @Test fun boundedAgeCapacityAndRegionChange() {
        val buffer = RapidFrameBuffer<Int>(capacity = 2) { a,b -> a == b }
        buffer.offer("a", 0) { 1 }
        buffer.offer("a", 50) { 2 }
        assertEquals(1, buffer.offer("a", 100) { 3 }.dropped)
        assertEquals(2, buffer.take("a", 120).sample?.value)
        assertEquals(1, buffer.take("a", 350).dropped)
        buffer.offer("a", 400) { 4 }
        assertNull(buffer.take("b", 410).sample)
    }
    @Test fun visibleDuplicateSurvivesExpiryOfItsFirstObservation() {
        val buffer = RapidFrameBuffer<String> { a,b -> a == b }
        for (time in 0L..200L step 50) buffer.offer("region", time) { "Bekle!" }
        buffer.offer("region", 250) { "Koş!" }
        val first = buffer.take("region", 250).sample!!
        assertEquals("Bekle!", first.value)
        assertEquals(0L, first.capturedAt)
        assertEquals(200L, first.lastSeenAt)
        assertEquals("Koş!", buffer.take("region", 250).sample!!.value)
    }

    @Test fun exactDuplicateOnlyAndTinyContrastChange() {
        val buffer = RapidFrameBuffer<ByteArray> { a,b -> a.contentEquals(b) }
        assertTrue(buffer.offer(1, 0) { byteArrayOf(30,30) }.stored)
        assertFalse(buffer.offer(1, 50) { byteArrayOf(30,30) }.stored)
        assertTrue(buffer.offer(1, 100) { byteArrayOf(30,31) }.stored)
        assertArrayEquals(byteArrayOf(30,30), buffer.take(1, 120).sample?.value)
        assertArrayEquals(byteArrayOf(30,31), buffer.take(1, 120).sample?.value)
    }
    @Test fun rapidGateAllowsShortDialogueButNotHudOrLowConfidence() {
        val area = TextBox(0.0,0.0,1.0,1.0)
        fun reading(s: String, c: Float = .98f, box: TextBox = TextBox(.4,.8,.6,.9)) =
            Reading(listOf(TextLine(s, box, confidence=c)))
        assertFalse(RapidDialoguePolicy.accepts(reading("Al"), area, true))
        assertTrue(RapidDialoguePolicy.accepts(reading("Al!"), area, true))
        assertTrue(RapidDialoguePolicy.accepts(reading("No"), area, false))
        assertTrue(RapidDialoguePolicy.accepts(reading("Kaç!"), area, true))
        assertFalse(RapidDialoguePolicy.accepts(reading("32 m"), area, true))
        assertFalse(RapidDialoguePolicy.accepts(reading("Al!", .4f), area, true))
        assertFalse(RapidDialoguePolicy.accepts(reading("Al!", box=TextBox(.0,.0,.1,.1)), area, true))
        assertTrue(RapidDialoguePolicy.accepts(reading("NO"), area, false))
        val uppercase = reading("NO")
        assertTrue(uppercase.subtitleBlock(area).lines.isEmpty())
        assertEquals("NO", uppercase.subtitleBlock(area, rapidDialogue = { RapidDialoguePolicy.accepts(it, area, false) }).text)
        assertFalse(RapidDialoguePolicy.accepts(reading("Ayarlar"), area, true))
    }
    @Test fun stableGatePreservesDefaultAndAcceptsTrustedTwoLetters() {
        val ordinary = SubtitleStabilizer()
        assertEquals(StabilizerKind.NONE, ordinary.feed("No").kind)
        val fast = SubtitleStabilizer()
        assertEquals(StabilizerKind.TRANSLATE, fast.feed("No", rapidDialogue=true).kind)
        assertEquals(StabilizerKind.NONE, fast.feed("No", rapidDialogue=true).kind)
    }
    @Test fun durationAwareSpeedDoesNotAccelerateOneTinyLineLikeLongBacklog() {
        assertEquals(1.10f, LiveDubbingPolicy.speed(105,true,1,0,500), .001f)
        assertEquals(1.25f, LiveDubbingPolicy.speed(105,true,1,0,9000), .001f)
        assertEquals(1.05f, LiveDubbingPolicy.speed(105,false,5,9000,9000), .001f)
    }
}
