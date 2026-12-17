// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

import org.junit.Assert.*
import org.junit.Test

class NativePromptTrackerTest {
    @Test fun shortPromptNeedsTwoReadsAndDoesNotRepeatWhileVisible() {
        val t = NativePromptTracker()
        assertNull(t.observe(listOf("△ Yerdekini al"), 0, false))
        assertEquals("Yerdekini al", t.observe(listOf("Yerdekini al"), 125, false))
        assertNull(t.observe(listOf("Yerdekini al"), 300, false))
        assertNull(t.observe(emptyList(), 500, false))
        assertNull(t.observe(emptyList(), 2200, false))
        assertNull(t.observe(listOf("Yerdekini al"), 2400, false))
        assertEquals("Yerdekini al", t.observe(listOf("Yerdekini al"), 2550, false))
    }

    @Test fun dialogueAndMenusAreNotPromptSpeech() {
        val t = NativePromptTracker()
        assertNull(NativePromptTracker.command("Aloy: Yerdekini al"))
        assertNull(NativePromptTracker.command("Yerdekini al ve git"))
        assertNull(t.observe(listOf("Al"), 0, true))
        assertNull(t.observe(listOf("Al"), 200, true))
        assertNull(t.observe(listOf("Al", "Topla"), 400, false))
        assertNull(t.observe(listOf("Topla"), 600, false))
        assertEquals("Topla", t.observe(listOf("Topla"), 750, false))
    }

    @Test fun controllerGlyphIsNotSpokenAndObjectCommandsKeepText() {
        assertEquals("Topla", NativePromptTracker.command("X topla"))
        assertEquals("Tıbbi Gökdiken Topla", NativePromptTracker.command("△ Tıbbi Gökdiken Topla"))
        assertEquals("Gökçe Çiçek eşyasını al", NativePromptTracker.command("A Gökçe Çiçek eşyasını al"))
        assertNull(NativePromptTracker.command("Aloy: X topla"))
        assertNull(NativePromptTracker.command("X ışınları burada."))
        assertNull(NativePromptTracker.command("Yerdekini al ve git"))
    }

    @Test fun liveReadingRetainsThermalProtection() {
        assertEquals(50L, ReadPace.waitMs(100, 0L, 0, live = true))
        assertEquals(100L, ReadPace.waitMs(100, 0L, 1, live = true))
        assertEquals(400L, ReadPace.waitMs(100, 0L, 2, live = true))
        assertEquals(900L, ReadPace.waitMs(100, 0L, 3, live = true))
        assertEquals(100L, ReadPace.waitMs(100, 0L, 0))
    }
}
