// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class MasterReadyAudioTest {
    @Test fun preparationIsByteAndItemBoundedAndClearCancelsQueuedWork() {
        ReadyPreparationLane(2, 8).use { lane ->
            val underway = CountDownLatch(1)
            val release = CountDownLatch(1)
            val delayed = lane.offer(4) { underway.countDown(); release.await(); ByteArray(4) }!!
            assertTrue(underway.await(2, TimeUnit.SECONDS))
            val count = AtomicInteger()
            val queued = lane.offer(4) { count.incrementAndGet(); ByteArray(4) }!!
            assertNull(lane.offer(1) { ByteArray(1) })
            lane.clear()
            assertTrue(delayed.isCancelled)
            assertTrue(queued.isCancelled)
            release.countDown()
            val newer = lane.offer(4) { ByteArray(4) { 9 } }!!
            assertArrayEquals(ByteArray(4) { 9 }, newer.get(2, TimeUnit.SECONDS))
            assertEquals(0, count.get())
            lane.discard(newer)
        }
    }
    @Test fun verifiedPackPcmCanBePreparedWhilePlaybackWorkerIsHeld() {
        val zip = File(System.getProperty("jarvis.readyFixture").orEmpty())
        assumeTrue(zip.isFile)
        val dir = Files.createTempDirectory("jarvis-master").toFile()
        try {
            val pack = ReadyDubbingPack.install(zip,dir)
            val ready = pack.cues.first { it.hasWav }
            val prep = ReadyPreparationLane()
            val playback = java.util.concurrent.Executors.newSingleThreadExecutor()
            val wait = CountDownLatch(1)
            val entered = CountDownLatch(1)
            try {
                playback.execute { entered.countDown(); wait.await() }
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                val future = prep.offer(pack.assets.getValue(ready.render).samples * 2) { pack.pcm(ready.render) }!!
                val played = playback.submit<Int> { future.get().size }
                val pcm = future.get(2,TimeUnit.SECONDS)
                assertFalse(played.isDone)
                assertArrayEquals(pack.pcm(ready.render),pcm)
                wait.countDown()
                assertEquals(pcm.size,played.get(2,TimeUnit.SECONDS))
                prep.discard(future)
            } finally { wait.countDown(); playback.shutdownNow(); prep.close() }
        } finally { dir.deleteRecursively() }
    }
    @Test fun warmIdleCheckoutRetiresOldRouteAndStaleExpiryCannotReleaseNewEntry() {
        var now = 0L
        val closed = mutableListOf<String>()
        val warm = ReadyWarmSlot<String>({ now }, { closed.add(it) }, 2500)
        val old = warm.keep("route:A:44100","T1")
        assertEquals("T1",warm.take("route:A:44100"))
        val current = warm.keep("route:A:44100","T1")
        warm.expire(old)
        assertTrue(closed.isEmpty())
        assertNull(warm.take("route:B:44100"))
        assertEquals(listOf("T1"),closed)
        warm.expire(current)
        warm.keep("route:B:44100","T2")
        now += 2500
        assertNull(warm.take("route:B:44100"))
        assertEquals(listOf("T1","T2"),closed)
        val toClose = warm.keep("route:A:48000","T3")
        warm.expire(toClose)
        warm.clear()
        assertEquals(listOf("T1","T2","T3"),closed)
    }
}
