// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.service

import android.util.Log
import com.couchsubs.mobile.core.ReadyDiagnostics
import com.couchsubs.mobile.core.ReadyFrameProbe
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
    private val stopWithReason: (String) -> Unit = { stopSpeech() },
    private val shownText: (ReadyDubbingPack, ReadyResolution.Hit, Long) -> Unit = { _, _, _ -> },
) {
    private val cache = ReadyPcmCache()
    private val warm = ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, ArrayBlockingQueue(1),
        { Thread(it, "JARVIS ready WAV prefetch").apply { isDaemon = true } }, ThreadPoolExecutor.DiscardOldestPolicy())
    private val translations = ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, ArrayBlockingQueue(2),
        { Thread(it, "JARVIS hybrid translation").apply { isDaemon = true } })
    @Volatile private var ticket = Any()
    @Volatile private var selection = ReadyPackStore.Selection(null)
    @Volatile private var packVoices = emptyMap<String, String>()
    @Volatile var translator: TextTranslator? = null
    private var cancellationReason = "context"
    val session = ReadyDubbingSession(::cancel, { _, _, _, _ -> false }, { _, _, _ -> false },
        diagnosed, ::fallback, ::admit)

    private inline fun withReason(reason: String, action: () -> Unit) {
        val previous = cancellationReason
        cancellationReason = reason
        try { action() } finally { cancellationReason = previous }
    }

    fun interrupt(keepVisible: Boolean = false, reason: String = "context") =
        withReason(reason) { session.interrupt(keepVisible) }

    fun refresh(next: ReadyPackStore.Selection): Boolean {
        if (selection == next) return false
        if (selection.pack !== next.pack) {
            packVoices = next.pack?.cues.orEmpty().groupBy { it.character }
                .mapNotNull { (name, rows) -> rows.map { it.voiceId }.distinct().singleOrNull()?.let { name to it } }
                .toMap()
        }
        selection = next
        next.pack?.let { ReadyDiagnostics.pack(it.cues.size, it.assets.values.map { asset -> asset.sha }.distinct().size) }
        val before = session.epoch
        withReason("selection") {
            session.select(next.pack, next.hybrid, next.index)
            if (session.epoch == before) session.interrupt()
        }
        next.pack?.assets?.values?.firstOrNull()?.let { dubber().primeReady(it.rate) }
        return true
    }

    private fun cancel() {
        ticket = Any()
        cache.activate(session.epoch, selection.pack?.id)
        warm.queue.clear()
        translations.queue.clear()
        stopWithReason(cancellationReason)
    }

    private fun admit(pack: ReadyDubbingPack, hit: ReadyResolution.Hit, epoch: Long, capturedAt: Long,
                      frame: ReadyFrameProbe?, firstAt: Long, verificationMs: Long, matchMs: Long): Boolean {
        val token = ticket
        val expected = selection
        fun current() = ticket === token && store.state.value.selection == expected
        if (!current()) return false
        if (!hit.cue.hasWav) {
            ReadyDiagnostics.count("ready_text")
            val output = SpokenLine(hit.cue.english, hit.cue.turkish, hit.cue.character)
            output.appearanceId = frame?.turn ?: 0L
            shownText(pack, hit, capturedAt)
            if (current()) dubber().let {
                it.speakReadyText(output, hit.cue.voiceId, capturedAt, it.readyVersion(), ::current,
                    allowNewAudio = expected.hybrid, preserveKnown = true)
            }
            return true // Text is a terminal local match; it can never fall through to translation.
        }
        val trace = ReadyDiagnostics.audio(hit.cue.id, hit.cue.order, firstAt, frame)
        ReadyDiagnostics.stage(trace, "verification_wait", verificationMs)
        ReadyDiagnostics.stage(trace, "match", matchMs, aggregate = false)
        val asset = pack.assets.getValue(hit.cue.render)
        val phone = dubber()
        // Copy a warm hit for the immediately upcoming line before the next prediction replaces it.
        val cached = if (phone.liveQueueDepth().second < 2) cache.read(epoch, pack.id, hit.cue.render) else null
        val admitted = phone.enqueueReady(asset, capturedAt, ::current,
            load = { cached ?: cache.read(epoch, pack.id, hit.cue.render) ?: pack.pcm(hit.cue.render) },
            onInvalidMedia = { if(current()) failed("media"); store.mediaFailed(pack) },
            onPlayed = { if(current()) { ReadyDiagnostics.cue("completed", hit.cue.id, hit.cue.order, capturedAt); played(hit) } },
            onPlaybackFailed = { if(current()) failed("playback") },
            onStale = { if (current()) failed("stale") }, trace = trace, onFull = { frame?.full = true })
        if (!admitted) {
            if(current()) failed("queue")
            Log.w(TAG, "Ready cue rejected: id=${hit.cue.id} order=${hit.cue.order}")
            return false
        }
        ReadyDiagnostics.cue("queued", hit.cue.id, hit.cue.order, capturedAt)
        Log.d(TAG, "Ready cue queued: id=${hit.cue.id} order=${hit.cue.order}")
        warm.execute { cache.warm(epoch, pack, hit.prefetch) }
        shown(pack, hit, capturedAt)
        return true
    }

    private fun fallback(line: SpokenLine, epoch: Long, capturedAt: Long, safe: () -> Boolean): Boolean {
        val engine = translator ?: return false
        val expected = selection.takeIf { it.hybrid && it.pack != null } ?: return false
        val token = ticket
        val phone = dubber()
        val version = phone.readyVersion()
        val approvedVoice = packVoices[line.speaker] ?: return false
        fun current() = ticket === token && store.state.value.selection == expected &&
            phone.readyVersion() == version && monotonicClock() - capturedAt < 5_000
        if (session.epoch != epoch || !current()) return false
        return try {
            translations.execute {
                if (!current() || !safe() || !current() || !phone.canSendHybrid(line, approvedVoice)) return@execute
                val start = System.nanoTime()
                val text = runCatching {
                    com.couchsubs.mobile.core.DubPolicy.dialogue(line.speaker) { engine.translate(line.english) }
                }.getOrNull()?.trim().orEmpty()
                com.couchsubs.mobile.core.DubEvents.log("hybrid_translation", line.appearanceId,
                    ms = (System.nanoTime() - start) / 1_000_000)
                if (text.isEmpty() || !current()) return@execute
                val output = line.copy(turkish = text).also { it.appearanceId = line.appearanceId }
                phone.speakReadyText(output, approvedVoice, capturedAt, version, ::current)
                if (current()) translated(output)
            }
            true
        } catch (_: RejectedExecutionException) {
            false
        }
    }

    fun close() {
        interrupt(reason = "session")
        warm.shutdownNow()
        translations.shutdownNow()
    }

    private companion object {
        const val TAG = "JarvisReadyDubbing"
    }
}
