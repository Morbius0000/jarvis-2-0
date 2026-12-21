// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

import org.junit.Assert.*
import org.junit.Test

class Alpha20CaptureTest {
    @Test fun timingExportPreservesIdsAndUnits() {
        val turn = DubEvents.next()
        DubEvents.log("verified", turn, 42, 75)
        val out = java.io.StringWriter()
        DubEvents.export(out)
        val rows = out.toString().lineSequence().filter { it.isNotBlank() }.map { org.json.JSONObject(it) }.toList()
        assertEquals("nanoTime", rows.first().getString("clock"))
        val row = rows.last()
        assertEquals(turn, row.getLong("turn"))
        assertEquals(42L, row.getLong("frame"))
        assertEquals(75L, row.getLong("ms"))
    }

    @Test fun taskOwnsBufferPastTimeout() {
        val pool = RoiPool(64)
        val image = pool.borrow(64)
        image.retainTask()
        image.release()
        val newer = pool.borrow(64)
        assertNotSame(image.data, newer.data)
        image.release()
        val borrowed = pool.borrow(64)
        assertSame(image.data, borrowed.data)
        assertThrows(IllegalStateException::class.java) { image.release() }
        borrowed.release()
        newer.release()
    }

    @Test fun allDiscardsReleaseExactlyOnce() {
        val released = mutableListOf<Int>()
        val buffer = RapidFrameBuffer<Int>(capacity = 2, discard = { released.add(it) }) { a, b -> a == b }
        for ((i, v) in listOf(1, 1, 2, 3).withIndex()) buffer.offer(1, i * 50L) { v }
        assertEquals(2, buffer.take(1, 170).sample?.value)
        buffer.offer(1, 420) { 4 }
        buffer.clear()
        assertEquals(listOf(1, 1, 3, 4), released)
    }

    @Test fun heldCaptionNeedsFreshEmptyEvidenceAfterInterruption() {
        val gate = YoutubeSubtitleGate()
        val area = TextBox(0.0, 0.0, 1.0, 1.0)
        val subtitle = Reading(listOf(TextLine("Come back!", TextBox(.3, .7, .7, .78))))
        val empty = Reading(emptyList())
        assertEquals(1, gate.filter(subtitle, area).lines.size)
        gate.interrupt()
        gate.observeSource(empty, 12)
        gate.observeSource(empty, 12)
        assertTrue(gate.filter(subtitle, area).lines.isEmpty())
        gate.observeSource(subtitle, 13)
        gate.observeSource(empty, 15)
        gate.observeSource(empty, 20)
        assertEquals(1, gate.filter(subtitle, area).lines.size)
    }
}
