// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.service

import android.util.Log
import com.couchsubs.mobile.core.ReadyDubbingPack
import com.couchsubs.mobile.core.ReadyDubbingSession
import com.couchsubs.mobile.core.ReadyPcmCache
import com.couchsubs.mobile.core.ReadyResolution
import com.couchsubs.mobile.core.SpokenLine
import com.couchsubs.mobile.core.TextTranslator
import com.couchsubs.mobile.core.monotonicClock
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Capture-side dispatch is serialized by TranslationService with pause/seek and pack changes. */
internal class ReadyPlayback(
    private val store: ReadyPackStore,
    private val dubber: () -> PhoneDubber,
    private val stopSpeech: () -> Unit,
    private val shown: (ReadyDubbingPack, ReadyResolution.Hit, Long) -> Unit,
    private val translated: (SpokenLine) -> Unit,
    private val played: (ReadyResolution.Hit) -> Unit = {},
    private val failed: (String) -> Unit = {},
    diagnosed: (ReadyResolution) -> Unit = {},
) {
    private val cache = ReadyPcmCache()
    private val warm = ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, ArrayBlockingQueue(1),
        { Thread(it, "JARVIS ready WAV prefetch").apply { isDaemon = true } }, ThreadPoolExecutor.DiscardOldestPolicy())
    private val translations = ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, ArrayBlockingQueue(2),
        { Thread(it, "JARVIS hybrid translation").apply { isDaemon = true } })
    @Volatile private var ticket = Any()
    private var selection = ReadyPackStore.Selection(null)
    var translator: TextTranslator? = null
    val session = ReadyDubbingSession(::cancel, ::admit, ::fallback, diagnosed)

    fun refresh(next: ReadyPackStore.Selection): Boolean {
        if (selection == next) return false
        selection = next
        val before = session.epoch
        session.select(next.pack, next.hybrid)
        if (session.epoch == before) session.interrupt()
        return true
    }

    private fun cancel() {
        ticket = Any()
        cache.activate(session.epoch, selection.pack?.id)
        warm.queue.clear()
        translations.queue.clear()
        stopSpeech()
    }

    private fun admit(pack: ReadyDubbingPack, hit: ReadyResolution.Hit, epoch: Long, capturedAt: Long): Boolean {
        val token = ticket
        val expected = selection
        fun current() = ticket === token && store.state.value.selection == expected
        val asset = pack.assets.getValue(hit.cue.render)
        val phone = dubber()
        // Copy a warm hit for the immediately upcoming line before the next prediction replaces it.
        val cached = if (phone.liveQueueDepth().second < 2) cache.read(epoch, pack.id, hit.cue.render) else null
        val admitted = phone.enqueueReady(asset, capturedAt, ::current,
            load = { cached ?: cache.read(epoch, pack.id, hit.cue.render) ?: pack.pcm(hit.cue.render) },
            onInvalidMedia = { if(current()) failed("media"); store.mediaFailed(pack) },
            onPlayed = { if(current()) played(hit) },
            onPlaybackFailed = { if(current()) failed("playback") })
        if (!admitted) {
            if(current()) failed("queue")
            Log.w(TAG, "Ready cue rejected: id=${hit.cue.id} order=${hit.cue.order}")
            return false
        }
        Log.d(TAG, "Ready cue queued: id=${hit.cue.id} order=${hit.cue.order}")
        warm.execute { cache.warm(epoch, pack, hit.prefetch) }
        shown(pack, hit, capturedAt)
        return true
    }

    private fun fallback(line: SpokenLine, epoch: Long, capturedAt: Long): Boolean {
        val engine = translator ?: return false
        val expected = selection.takeIf { it.hybrid && it.pack != null } ?: return false
        val token = ticket
        val phone = dubber()
        val version = phone.readyVersion()
        fun current() = ticket === token && store.state.value.selection == expected &&
            phone.readyVersion() == version && monotonicClock() - capturedAt < 5_000
        if (session.epoch != epoch || !current()) return false
        return try {
            translations.execute {
                if (!current()) return@execute
                val text = runCatching { engine.translate(line.english) }.getOrNull()?.trim().orEmpty()
                if (text.isEmpty() || !current()) return@execute
                val output = line.copy(turkish = text)
                phone.speakHybrid(output, capturedAt, version)
                if (current()) translated(output)
            }
            true
        } catch (_: RejectedExecutionException) {
            false
        }
    }

    fun close() {
        session.interrupt()
        warm.shutdownNow()
        translations.shutdownNow()
    }

    private companion object {
        const val TAG = "JarvisReadyDubbing"
    }
}
