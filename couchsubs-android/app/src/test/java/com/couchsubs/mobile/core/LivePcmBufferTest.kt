// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

import org.junit.Assert.*
import org.junit.Test

class LivePcmBufferTest {
    @Test fun oddChunksPreserveSampleOrderAcrossBoundaries() {
        val b = LivePcmBuffer(8)
        assertTrue(b.append(byteArrayOf(1, 2, 3)))
        assertArrayEquals(byteArrayOf(1, 2), b.read(0, 8))
        assertNull(b.read(2, 8))
        assertTrue(b.append(byteArrayOf(4, 5, 6)))
        assertArrayEquals(byteArrayOf(3, 4, 5, 6), b.read(2, 8))
        b.finish(true)
        assertTrue(b.state().finished)
        assertFalse(b.state().failed)
        assertNull(b.read(6, 8))
        assertFalse(b.append(byteArrayOf(7, 8)))
    }

    @Test fun incompleteOrFailedStreamDiscardsUnreadAudio() {
        val b = LivePcmBuffer(8)
        assertTrue(b.append(byteArrayOf(1, 2, 3)))
        b.finish(true)
        assertTrue(b.state().failed)
        assertNull(b.read(0, 8))
        val stopped = LivePcmBuffer(8)
        stopped.append(byteArrayOf(1, 2))
        stopped.finish(false)
        assertNull(stopped.read(0, 8))
    }

    @Test fun capacityIsEnforced() {
        val b = LivePcmBuffer(4)
        assertTrue(b.append(byteArrayOf(1, 2, 3, 4)))
        assertFalse(b.append(byteArrayOf(5, 6)))
        assertTrue(b.state().failed)
        assertNull(b.read(0, 4))
    }
}
