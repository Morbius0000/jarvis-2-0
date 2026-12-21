// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.service

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.MediaDataSource
import android.media.AudioTimestamp
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import com.couchsubs.mobile.Services
import com.couchsubs.mobile.core.DubEvents
import com.couchsubs.mobile.core.DubPolicy
import com.couchsubs.mobile.core.Alpha20
import com.couchsubs.mobile.core.ProfessionalVoice
import com.couchsubs.mobile.core.LivePcmBuffer
import com.couchsubs.mobile.core.ReadyDiagnostics
import com.couchsubs.mobile.core.ReadyAudioTrace
import com.couchsubs.mobile.core.ReadyPlaybackFence
import com.couchsubs.mobile.core.ReadyPreparationLane
import com.couchsubs.mobile.core.ReadyWarmSlot
import com.couchsubs.mobile.core.VoiceArchive
import com.couchsubs.mobile.core.VoiceFailure
import com.couchsubs.mobile.core.VoiceRequest
import android.util.LruCache
import com.couchsubs.mobile.core.DubbingOutput
import com.couchsubs.mobile.core.DubbingVoice
import com.couchsubs.mobile.core.SpokenLine
import com.couchsubs.mobile.core.SubtitleServer
import com.couchsubs.mobile.core.VoiceCast
import java.io.File
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.RejectedExecutionException
import com.couchsubs.mobile.core.monotonicClock
import com.couchsubs.mobile.core.LiveDubbingPolicy
import com.couchsubs.mobile.core.LiveDubbingStats
import com.couchsubs.mobile.core.ReadyAsset
import com.couchsubs.mobile.core.ProfessionalVoiceProvider
import java.util.concurrent.atomic.AtomicInteger

/**
 * Telefonda Türkçe dublaj: çeviri telefonun kendi Türkçe sesiyle (TextToSpeech) okunur. iPhone PhoneDubber ve Windows'taki
 * "Hızlı" dublajla aynı: indirme yok, karakterler ton ve hızla ayrılır ([DubbingVoice.pitch], [DubbingVoice.rate]), ses
 * atamaları ([VoiceCast]) masaüstüyle aynı kural. Ses ya bu telefondan çalar ya da WAV olarak TV uygulamasına gider
 * ([SubtitleServer.sendSpeech]). Yeni altyazı gelince eski cümleler kesilir: dublaj hep ekrandaki altyazıyı söyler.
 */
class PhoneDubber(context: Context, provider: ProfessionalVoiceProvider? = null) {
    private val appContext = context.applicationContext
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "CouchSubs dubbing").apply { isDaemon = true } }
    val liveStats = LiveDubbingStats()
    internal val latency = com.couchsubs.mobile.core.StageTiming(percentiles = true)
    private val voiceWorker = voiceQueue("JARVIS voice preparation", LiveDubbingPolicy.PREPARATION_CAPACITY)
    private val preloadWorker = voiceQueue("JARVIS WAV preload", 16)
    private val preloaded = object : LruCache<VoiceRequest, ByteArray>(3 * 1024 * 1024) {
        override fun sizeOf(key: VoiceRequest, value: ByteArray) = value.size
    }
    private val preloading = java.util.concurrent.ConcurrentHashMap.newKeySet<VoiceRequest>()
    private val voicePlayer = voiceQueue("JARVIS voice playback", 32)
    private class ReadyJob(val trace: ReadyAudioTrace?) {
        @Volatile var working = false
    }
    private val readyJobs = java.util.concurrent.ConcurrentHashMap<Long, ReadyJob>()
    private val readyVersion = java.util.concurrent.atomic.AtomicLong()
    private val readyFence = ReadyPlaybackFence()
    private val readyPreparation = ReadyPreparationLane()
    private data class IdleTrack(val audio: AudioTrack, val tail: Long, val route: Int?)
    private val readyWarm = ReadyWarmSlot<IdleTrack>(monotonicClock,
        { runCatching { it.audio.release() } }, 2_500)
    private val warmExpiry = android.os.Handler(android.os.Looper.getMainLooper())
    private fun outputStamp(manager: AudioManager): String =
        manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { "${it.type}:${it.id}" }.sorted().joinToString(",")

    internal fun readyVersion(): Long = readyVersion.get()
    fun liveQueueDepth(): Pair<Int, Int> = voiceWorker.queue.size to voicePlayer.queue.size
    private val beyondCeiling = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
    private val pendingSpeech = java.util.concurrent.ConcurrentHashMap<Long, Long>()
    fun pendingSpeechMs(): Long = pendingSpeech.values.sum()
    private val arrivalIntervals = ArrayDeque<Long>()
    private var lastArrival: Long? = null
    @Volatile private var cadenceMs: Long? = null
    @Volatile private var readyCadenceMs: Long? = null

    internal fun dialogueInstruction(original: String?): String? =
        DubPolicy.instruction(original, readyCadenceMs ?: cadenceMs, pendingSpeechMs())

    private fun adaptiveSpeed(id: Long?, remainingMs: Long, canAccelerate: Boolean = true, readyClip: Boolean = false): Float {
        val queued = pendingSpeech.entries.sumOf { if (it.key == id) 0L else it.value }
        val cadence = if (readyClip) readyCadenceMs else cadenceMs
        val ceiling = Services.settings.professionalAdaptiveCeilingPercent
        val adaptive = Services.settings.adaptiveDubbingSpeed
        if (id != null && adaptive && canAccelerate && cadence != null && queued > cadence / 2 &&
            LiveDubbingPolicy.requiredSpeed(cadence, remainingMs, queued) > ceiling / 100f && beyondCeiling.add(id)) {
            liveStats.recordVoiceIssue(com.couchsubs.mobile.core.VoiceIssue.BEHIND_CEILING)
        }
        val speed = LiveDubbingPolicy.timedSpeed(Services.settings.professionalPlaybackPercent,
            ceiling, adaptive, cadence, remainingMs, queued, canAccelerate)
        return DubPolicy.speed(speed, Services.settings.professionalPlaybackPercent, adaptive)
    }
    private val generation = AtomicInteger()
    private val playerLock = Any()
    private val admissionLock = Any()
    private var player: MediaPlayer? = null
    val voiceArchive = VoiceArchive(File(appContext.filesDir, "JarvisVoice/v1")) { elapsed ->
        latency.add("WAV disk eşleşmesi", elapsed)
    }
    private val voiceBudget = appContext.getSharedPreferences("jarvis-voice-budget", Context.MODE_PRIVATE)
    private val elevenLabs = ElevenLabsVoice(
        { Services.settings.secrets.get("elevenlabs") },
        useMultiContext = { Services.settings.experimentalMultiContext },
        warmModel = { Services.settings.professionalModel },
        failureDiagnostic = { Log.w(TAG, it) },
        transportMetric = latency::add,
    ) { first, complete ->
        Log.d(TAG, "professional first_audio_ms=$first generation_ms=$complete")
    }
    fun professionalTransportStatus(): String = elevenLabs.transportStatus
    val professional = ProfessionalVoice(
        voiceArchive,
        provider ?: elevenLabs,
        { voiceBudget.getBoolean("pending", false) },
        { value -> voiceBudget.edit().putBoolean("pending", value).commit() },
        onIssue = liveStats::recordVoiceIssue,
        wasFinalizedWithoutArchive = { request -> voiceBudget.getBoolean("unarchived.${request.archiveId}", false) },
        rememberFinalizedWithoutArchive = { request ->
            voiceBudget.edit().putBoolean("unarchived.${request.archiveId}", true).commit()
        },
    )
    private val ready = CountDownLatch(1)
    @Volatile private var turkish = false
    private val done = java.util.concurrent.ConcurrentHashMap<String, CountDownLatch>()
    private val ttsHolder = lazy {
        TextToSpeech(appContext) { status ->
            if (status == TextToSpeech.SUCCESS) turkish = setTurkish()
            ready.countDown()
        }.also { engine ->
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) { utteranceId?.let { done.remove(it)?.countDown() } }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) { utteranceId?.let { done.remove(it)?.countDown() } }
                override fun onError(utteranceId: String?, errorCode: Int) { utteranceId?.let { done.remove(it)?.countDown() } }
                override fun onStop(utteranceId: String?, interrupted: Boolean) { utteranceId?.let { done.remove(it)?.countDown() } }
            })
        }
    }
    private val tts by ttsHolder

    /** Altyazı sunucusu (çeviri sürerken); yoksa TV'ye ses gitmez. */
    @Volatile var server: SubtitleServer? = null
    /** Yeni bir karaktere ses verildi; ayarlara kaydedilir (JSON, bkz. [VoiceCast.toJson]). */
    @Volatile var onCastChanged: ((String) -> Unit)? = null
    /** Ses atamaları: ayarlardaki JSON değişince yeniden okunur; tireli konuşmanın sırası oturum boyunca korunur. */
    private var cast = VoiceCast()
    private var castJson: String? = null

    /** Telefonda Türkçe ses var mı (yoksa ayarlarda ses paketinin nereden ekleneceği yazar). */
    fun hasTurkishVoice(): Boolean {
        ttsHolder.value
        ready.await(2, TimeUnit.SECONDS)
        return turkish
    }

    private fun setTurkish(): Boolean = try {
        tts.setLanguage(Locale.forLanguageTag("tr-TR")) >= TextToSpeech.LANG_AVAILABLE
    } catch (error: Exception) {
        false
    }

    fun speak(lines: List<SpokenLine>, castJson: String?, output: DubbingOutput,
              capturedAt: Long = monotonicClock()) {
        if (lines.isEmpty()) return
        if (Services.settings.professionalDubbing) {
            synchronized(admissionLock) {
                observeArrival(capturedAt)
                enqueueProfessional(lines, output, capturedAt)
            }
            return
        }
        stop()
        val number = generation.get()
        val queue = lines.takeLast(BACKLOG)
        worker.execute {
            if (castJson != this.castJson) {
                cast = VoiceCast.fromJson(castJson)
                this.castJson = castJson
            }
            run(number, queue, output)
        }
    }

    private fun observeArrival(capturedAt: Long) {
        lastArrival?.let {
            val interval = capturedAt - it
            if (interval in 1..8_000) {
                if (arrivalIntervals.size == 5) arrivalIntervals.removeFirst()
                arrivalIntervals.addLast(interval)
            } else if (interval > 8_000) arrivalIntervals.clear()
        }
        cadenceMs = if (arrivalIntervals.size >= 3) arrivalIntervals.sorted()[arrivalIntervals.size / 2] else null
        readyCadenceMs = LiveDubbingPolicy.readyCadence(arrivalIntervals.toList())
        lastArrival = capturedAt
    }

    internal fun enqueueReady(asset: ReadyAsset, capturedAt: Long, stillCurrent: () -> Boolean,
                              load: () -> ByteArray, onInvalidMedia: () -> Unit,
                              onPlayed: () -> Unit = {}, onPlaybackFailed: () -> Unit = {}, onStale: () -> Unit = {},
                              trace: ReadyAudioTrace? = null, onFull: () -> Unit = {}): Boolean = synchronized(admissionLock) {
        if (!stillCurrent()) return false
        val number = generation.get()
        val speechId = DubEvents.next()
        val loadMs = pendingSpeechMs()
        DubEvents.log("audio_debt_estimate", trace?.turn ?: speechId, ms = loadMs)
        readyCadenceMs?.let { gap ->
            DubEvents.log("overrun_estimate", trace?.turn ?: speechId,
                ms = (loadMs + asset.samples * 1000L / asset.rate - gap).coerceAtLeast(0))
        }
        pendingSpeech[speechId] = asset.samples * 1000L / asset.rate
        val queuedAt = System.nanoTime()
        val job = ReadyJob(trace)
        fun finish(outcome: String) = ReadyDiagnostics.terminal(trace, outcome)
        fun metric(stage: String, ms: Long) {
            if (trace == null) ReadyDiagnostics.record(stage, ms)
            else ReadyDiagnostics.stage(trace, stage, ms)
        }
        val prepared = if (ReadyPlaybackFence.expired(monotonicClock(), capturedAt)) null else readyPreparation.offer(asset.samples * 2) {
            check(generation.get() == number && stillCurrent())
            val ioStart = System.nanoTime()
            load().also { metric("pcm_read_verify", (System.nanoTime() - ioStart) / 1_000_000) }
        }
        ReadyDiagnostics.count(if (prepared == null) "prep_at_head" else "prep_ahead")
        try {
            readyJobs[speechId] = job
            voicePlayer.execute {
                synchronized(admissionLock) { job.working = true }
                try {
                    if (generation.get() != number || !stillCurrent()) return@execute
                    if (ReadyPlaybackFence.expired(monotonicClock(), capturedAt)) {
                        finish("expired_before_play")
                        onStale()
                        return@execute
                    }
                    metric("queue_wait", (System.nanoTime() - queuedAt) / 1_000_000)
                    val preparation = System.nanoTime()
                    val pcm = try {
                        if (prepared == null) {
                            val ioStart = System.nanoTime()
                            load().also { metric("pcm_read_verify", (System.nanoTime() - ioStart) / 1_000_000) }
                        } else {
                            val remaining = (ReadyPlaybackFence.MAX_AGE_MS - (monotonicClock() - capturedAt))
                                .coerceIn(1, ReadyPlaybackFence.MAX_AGE_MS)
                            prepared.get(remaining, TimeUnit.MILLISECONDS)
                        }
                    } catch (_: java.util.concurrent.TimeoutException) {
                        if (generation.get() == number && stillCurrent()) {
                            finish("expired_before_play")
                            onStale()
                        }
                        return@execute
                    } catch (_: java.util.concurrent.CancellationException) {
                        return@execute
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return@execute
                    } catch (_: Exception) {
                        if (generation.get() == number && stillCurrent()) {
                            finish("failure_media")
                            onInvalidMedia()
                        }
                        return@execute
                    } finally {
                        readyPreparation.discard(prepared)
                    }
                    if (ReadyPlaybackFence.expired(monotonicClock(), capturedAt)) {
                        finish("expired_before_play")
                        onStale()
                        return@execute
                    }
                    val stream = LivePcmBuffer(pcm.size)
                    stream.finish(stream.append(pcm))
                    metric("audio_prepare", (System.nanoTime() - preparation) / 1_000_000)
                    if (playLivePcm(number, stream, monotonicClock(), capturedAt, speechId,
                            asset.rate, ready = true, stillCurrent = stillCurrent, trace = trace, readyHeadNs = preparation)) {
                        finish("completed")
                        onPlayed()
                    } else if (generation.get() == number && stillCurrent()) {
                        Log.w(TAG, "Ready PCM playback failed")
                        finish("failure_playback")
                        onPlaybackFailed()
                    }
                } catch (error: Exception) {
                    if (generation.get() == number && stillCurrent()) {
                        Log.w(TAG, "Ready PCM delivery error", error)
                        finish("failure_playback")
                        onPlaybackFailed()
                    }
                } finally {
                    synchronized(admissionLock) {
                        // A cleared generation already has the explicit terminal reason from stop().
                        finish("cancelled_context_running")
                        readyJobs.remove(speechId)
                    }
                    readyPreparation.discard(prepared)
                    pendingSpeech.remove(speechId)
                    beyondCeiling.remove(speechId)
                }
            }
            trace?.let { ReadyDiagnostics.queued(it, monotonicClock()) }
            readyVersion.incrementAndGet()
            observeArrival(capturedAt)
            true
        } catch (_: RejectedExecutionException) {
            if (!voicePlayer.isShutdown && stillCurrent()) onFull()
            readyJobs.remove(speechId)
            readyPreparation.discard(prepared)
            pendingSpeech.remove(speechId)
            false
        }
    }

    /** Preserve the selected voice and quality. Matching pack metadata is not payment consent. */
    private fun packRequest(line: SpokenLine, expectedVoice: String): VoiceRequest? {
        if (expectedVoice.isBlank()) return null
        return Services.settings.professionalRequest(line).takeIf {
            it != null && it.voiceId == expectedVoice && it.modelId == "eleven_v4"
        }
    }

    internal fun canSendHybrid(line: SpokenLine, expectedVoice: String): Boolean =
        Services.settings.professionalDubbing && professional.state().let { it.enabled && !it.uncertain && it.remaining > 0 } &&
            packRequest(line.copy(turkish = line.english), expectedVoice) != null

    internal fun speakReadyText(line: SpokenLine, expectedVoice: String, capturedAt: Long, version: Long,
                                stillCurrent: () -> Boolean, allowNewAudio: Boolean = true, preserveKnown: Boolean = false) = synchronized(admissionLock) {
        if (readyVersion.get() != version || !stillCurrent()) return@synchronized
        val request = packRequest(line, expectedVoice) ?: return@synchronized
        observeArrival(capturedAt)
        // ProfessionalVoice reads the archive before considering a reservation; no separate paid path.
        enqueueProfessional(listOf(line), DubbingOutput.PHONE, capturedAt, version, request, stillCurrent,
            archiveOnly = !allowNewAudio || !Services.settings.professionalDubbing, preserveKnown = preserveKnown)
    }

    /** Local-only and bounded. Actual playback resolves the voice again using the accepted subtitle. */
    internal fun preload(lines: List<SpokenLine>) {
        for (line in lines) {
            val request = Services.settings.professionalRequest(line) ?: continue
            if (preloaded.get(request) != null || !preloading.add(request)) continue
            val number = generation.get()
            try {
                preloadWorker.execute {
                    try {
                        if (generation.get() == number) {
                            val wav = latency.measure("WAV ön yükleme") { voiceArchive.read(request) }
                            synchronized(admissionLock) {
                                if (wav != null && generation.get() == number) preloaded.put(request, wav)
                            }
                        }
                    } finally { preloading.remove(request) }
                }
            } catch (_: RejectedExecutionException) {
                preloading.remove(request)
            }
        }
    }

    internal fun clearPreloaded() = synchronized(admissionLock) { preloaded.evictAll() }

    private fun enqueueProfessional(lines: List<SpokenLine>, output: DubbingOutput, enqueuedAt: Long,
                                    hybridVersion: Long? = null, pinnedRequest: VoiceRequest? = null,
                                    stillCurrent: () -> Boolean = { true }, archiveOnly: Boolean = false, preserveKnown: Boolean = false) {
        val number = generation.get()
        fun active() = generation.get() == number && stillCurrent() &&
            (preserveKnown || hybridVersion == null || readyVersion.get() == hybridVersion)
        for (line in lines) {
            liveStats.offered()
            // Capture the assignment at enqueue time; a later settings change stops this generation.
            val request = pinnedRequest ?: Services.settings.professionalRequest(line)
            if (request == null) {
                liveStats.fail("Karakter veya varsayılan Voice ID eksik.")
                professional.report("Karakter için ses ataması veya varsayılan Voice ID eksik.")
                continue
            }
            val queuedAt = System.nanoTime()
            val speechId = line.appearanceId.takeIf { it > 0 } ?: DubEvents.next()
            DubEvents.log("voice_offered", speechId)
            // Rough estimate until finalized PCM supplies the actual duration.
            pendingSpeech[speechId] = (request.text.length * 65L).coerceIn(350L, 30_000L)
            try {
                voiceWorker.execute {
                    var handedOff = false
                    try {
                        fun age() = monotonicClock() - enqueuedAt
                        // Backpressure only on the preparation worker, never the OCR/capture thread.
                        // Keep a playback slot available BEFORE submitting potentially paid audio.
                        while (active() && !LiveDubbingPolicy.expired(age()) &&
                            voicePlayer.queue.size >= LiveDubbingPolicy.PLAYBACK_CAPACITY) Thread.sleep(20)
                        if (!active() || LiveDubbingPolicy.expired(age())) {
                            liveStats.skip(if (!active()) "Oturum değişti." else "20 sn geçti; eski replik ücretli üretime gönderilmedi.")
                            return@execute
                        }
                        if (output == DubbingOutput.TV && server == null) {
                            liveStats.fail("TV ses bağlantısı hazır değil.")
                            professional.report("TV ses bağlantısı hazır değil. Telefonda çalmayı seçin.")
                            return@execute
                        }
                        latency.add("ses hazırlama kuyruğu", System.nanoTime() - queuedAt)
                        val started = android.os.SystemClock.elapsedRealtime()
                        // Only finished hybrid audio reaches playback, so provider stalls cannot hold up local PCM.
                        val stream = if (output == DubbingOutput.PHONE && hybridVersion == null) LivePcmBuffer() else null
                        var streamed = false
                        var rejected = false
                        fun schedulePlayback(task: () -> Boolean): Boolean = synchronized(admissionLock) {
                            if (!active() || voicePlayer.queue.size >= LiveDubbingPolicy.PLAYBACK_CAPACITY) {
                                liveStats.skip("Oturum değişti veya oynatma kuyruğu dolu.")
                                return@synchronized false
                            }
                            try {
                                val playbackQueuedAt = System.nanoTime()
                                voicePlayer.execute {
                                    DubEvents.log("voice_wait", speechId, ms = (System.nanoTime() - playbackQueuedAt) / 1_000_000)
                                    latency.add("oynatma kuyruğu", System.nanoTime() - playbackQueuedAt)
                                    try {
                                        if (!active()) liveStats.skip("Oturum değişti.")
                                        else if (hybridVersion != null && (ReadyPlaybackFence.expired(monotonicClock(), enqueuedAt) ||
                                                readyFence.overtaken(number, enqueuedAt))) {
                                            ReadyDiagnostics.count("failure_stale")
                                            liveStats.skip("Hazır konuşmanın oynatma sırası geçti.")
                                        } else if (age() >= LiveDubbingPolicy.MAX_PLAYBACK_AGE_MS)
                                            liveStats.skip("Replik oynatma sırasındayken güncelliğini yitirdi.")
                                        else if (task()) {
                                            DubEvents.log("voice_completed", speechId)
                                            liveStats.played()
                                        }
                                        else {
                                            if (active()) liveStats.recordVoiceIssue(com.couchsubs.mobile.core.VoiceIssue.PLAYBACK)
                                            liveStats.fail("Ses oynatma tamamlanmadı veya oturum durdu.")
                                        }
                                    } finally {
                                        beyondCeiling.remove(speechId)
                                        pendingSpeech.remove(speechId)
                                    }
                                }
                                DubEvents.log("voice_accepted", speechId)
                                handedOff = true
                                true
                            } catch (_: RejectedExecutionException) {
                                liveStats.fail("Oynatma kuyruğu dolu; tamamlanan ses arşivde kalır.")
                                false
                            }
                        }
                        fun maySubmit() = active() && !LiveDubbingPolicy.expired(age()) &&
                            (hybridVersion == null || (readyVersion.get() == hybridVersion &&
                                !ReadyPlaybackFence.expired(monotonicClock(), enqueuedAt)))
                        val preparationNs = System.nanoTime()
                        val wav = try {
                            val cached = latency.measure("WAV RAM eşleşmesi") { preloaded.get(request) }
                            if (cached != null) {
                                cached
                            } else if (archiveOnly || (pinnedRequest != null && (!Services.settings.professionalDubbing || !maySubmit()))) voiceArchive.read(request)
                            else if (stream == null) professional.audio(request, ::active, ::maySubmit)
                            else professional.streamAudio(request, onPcm = { chunk ->
                                if (active() && stream.append(chunk) && !streamed && !rejected) {
                                    streamed = schedulePlayback { playLivePcm(number, stream, started, enqueuedAt, speechId) }
                                    rejected = !streamed
                                }
                            }, stillNeeded = ::active, maySubmit = ::maySubmit)
                        } catch (_: Exception) {
                            stream?.finish(false)
                            liveStats.fail("Ses hazırlama işlemi hata verdi.")
                            return@execute
                        }
                        DubEvents.log("voice_prepare", speechId, ms = (System.nanoTime() - preparationNs) / 1_000_000)
                        stream?.finish(wav != null)
                        if (wav == null) {
                            if (!active()) liveStats.skip("Oturum değişti.")
                            else if (archiveOnly) liveStats.skip("Hazır Türkçe metin var, yerel WAV yok.")
                            else liveStats.fail(professional.state().issue ?: "Ses hazırlanamadı.")
                            return@execute
                        }
                        VoiceArchive.durationMs(wav)?.let { duration ->
                            pendingSpeech.computeIfPresent(speechId) { _, _ -> duration.toLong() }
                        }
                        synchronized(admissionLock) {
                            if (active()) preloaded.put(request, wav)
                        }
                        liveStats.prepared()
                        if (!streamed && !rejected) schedulePlayback { playProfessional(number, wav, output, enqueuedAt, speechId) }
                    } finally { if (!handedOff) pendingSpeech.remove(speechId) }
                }
                liveStats.queued()
            } catch (_: RejectedExecutionException) {
                pendingSpeech.remove(speechId)
                liveStats.skip("Hazırlama kuyruğu dolu; yeni replik için kredi harcanmadı.")
            }
        }
    }

    fun recoverProfessional(request: VoiceRequest): Boolean =
        professional.recoverAfterReview { elevenLabs.checkConnection(request) }

    fun checkProfessionalConnection(request: VoiceRequest?): String = try {
        elevenLabs.checkConnection(request)
    } catch (error: VoiceFailure) {
        error.userMessage
    } catch (_: Exception) {
        "ElevenLabs bağlantı denetimi tamamlanamadı."
    }

    /** Called after the settings dialog authorizes one example on the phone. */
    fun previewProfessional(request: VoiceRequest, limit: Int): Boolean {
        val number = generation.get()
        val wav = professional.preview(request, limit) { generation.get() == number } ?: return false
        if (generation.get() != number) return false
        return try {
            voicePlayer.execute { playProfessional(number, wav, DubbingOutput.PHONE) }
            true
        } catch (_: RejectedExecutionException) {
            professional.report("Oynatma kuyruğu dolu; deneme sesi arşivde korunuyor.")
            false
        }
    }

    /** Ayarlardaki "Dinle": deneme cümlesi her zaman bu telefondan çalar. */
    fun preview(voice: DubbingVoice) {
        stop()
        worker.execute {
            ttsHolder.value
            if (!ready.await(5, TimeUnit.SECONDS)) return@execute
            tone(voice)
            tts.speak(PREVIEW, TextToSpeech.QUEUE_FLUSH, null, "preview")
        }
    }

    fun stop() = stop("stop")

    internal fun stop(readyReason: String) {
        val cancelled = mutableListOf<Runnable>()
        synchronized(admissionLock) {
            synchronized(playerLock) {
                generation.incrementAndGet()
                readyVersion.incrementAndGet()
                readyWarm.clear()
                player?.release()
                player = null
            }
            readyJobs.values.forEach { job ->
                ReadyDiagnostics.terminal(job.trace, "cancelled_" + readyReason + if (job.working) "_running" else "")
            }
            readyJobs.clear()
            readyPreparation.clear()
            voiceWorker.queue.drainTo(cancelled)
            voicePlayer.queue.drainTo(cancelled)
            pendingSpeech.clear()
            beyondCeiling.clear()
            arrivalIntervals.clear()
            lastArrival = null
            cadenceMs = null
            readyCadenceMs = null
            preloaded.evictAll()
        }
        liveStats.skip("Oturum durduruldu; bekleyen işler iptal edildi.", cancelled.size)
        if (ttsHolder.isInitialized()) runCatching { tts.stop() }
        done.values.forEach { it.countDown() }
        done.clear()
        server?.stopSpeech()
    }

    private fun openTrack(rate: Int, bufferBytes: Int): AudioTrack = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(bufferBytes)
                .setTransferMode(AudioTrack.MODE_STREAM).build()

    private fun bufferSize(rate: Int): Int {
        val minimum = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(minimum > 0)
        return maxOf((minimum * 3 / 2 + 3) and -2, 4096)
    }

    // Only silence, on the existing player. Never read a pack or start a provider here.
    internal fun primeReady(rate: Int) {
        if (!Alpha20.prime || !Alpha20.continuous || !Services.settings.experimentalReadyWarmAudio) return
        val number = generation.get()
        try {
            voicePlayer.execute {
                if (number != generation.get() || pendingSpeech.isNotEmpty()) return@execute
                val manager = appContext.getSystemService(AudioManager::class.java) ?: return@execute
                var temporary: AudioTrack? = null
                try {
                    val bytes = bufferSize(rate)
                    val stamp = outputStamp(manager)
                    val audio = openTrack(rate, bytes)
                    temporary = audio
                    if (android.os.Build.VERSION.SDK_INT >= 31) audio.setStartThresholdInFrames(1)
                    val silence = ShortArray(minOf(rate / 50, bytes / 2))
                    val n = audio.write(silence, 0, silence.size, AudioTrack.WRITE_NON_BLOCKING)
                    if (n <= 0 || number != generation.get()) return@execute
                    audio.play()
                    val route = audio.routedDevice ?: return@execute
                    DubEvents.log("prime_route_" + route.type)
                    if (route.type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) return@execute
                    synchronized(playerLock) {
                        if (number == generation.get() && stamp == outputStamp(manager) &&
                            Services.settings.experimentalReadyWarmAudio) {
                            val idle = IdleTrack(audio, n.toLong(), route.id)
                            val token = readyWarm.keep("$number:$rate:$bytes:$stamp", idle)
                            temporary = null
                            warmExpiry.postDelayed({ readyWarm.expire(token) }, 2_500L)
                        }
                    }
                } catch (_: Exception) {
                    DubEvents.log("prime_failed")
                } finally {
                    temporary?.release()
                }
            }
        } catch (_: RejectedExecutionException) {
            DubEvents.log("prime_skipped")
        }
    }

    /** Runs on the existing serial playback worker, never on the WebSocket callback thread. */
    private fun playLivePcm(number: Int, stream: LivePcmBuffer, started: Long, enqueuedAt: Long,
                            speechId: Long, rate: Int = VoiceArchive.RATE, ready: Boolean = false,
                            stillCurrent: () -> Boolean = { true }, trace: ReadyAudioTrace? = null, readyHeadNs: Long = 0L): Boolean {
        fun active() = generation.get() == number && stillCurrent()
        var track: AudioTrack? = null
        var warmKey: String? = null
        var warmManager: AudioManager? = null
        var warmStamp: String? = null
        var finishingOnSpeaker = false
        var tail = 0L
        var routeId: Int? = null
        try {
            // A small prebuffer reduces underruns; don't delay very short completed lines.
            while (active()) {
                val state = stream.state()
                if (state.failed || (!ready && monotonicClock() - enqueuedAt >=
                    LiveDubbingPolicy.MAX_PLAYBACK_AGE_MS)) return false
                if (state.size >= LIVE_PREBUFFER_BYTES || state.finished) break
                Thread.sleep(10)
            }
            if (!active() || stream.state().failed) return false
            val bufferBytes = bufferSize(rate)
            val openAt = System.nanoTime()
            warmManager = if (ready && Services.settings.experimentalReadyWarmAudio)
                appContext.getSystemService(AudioManager::class.java) else null
            warmStamp = warmManager?.let { manager -> runCatching { outputStamp(manager) }.getOrNull() }
            warmKey = warmStamp?.let { stamp -> "$number:$rate:$bufferBytes:$stamp" }
            val reused = warmKey?.let { key -> synchronized(playerLock) { if (active()) readyWarm.take(key) else null } }
            val usable = reused?.takeIf {
                it.route == null || it.route == runCatching { it.audio.routedDevice?.id }.getOrNull()
            }
            if (usable == null) reused?.audio?.release()
            val audio = usable?.audio ?: openTrack(rate, bufferBytes)
            val base = usable?.tail ?: 0L
            track = audio
            if (ready) {
                ReadyDiagnostics.count(if (usable == null) "track_cold" else "track_warm")
                val stage = if (usable == null) "track_open_cold" else "track_open_warm"
                val ms = (System.nanoTime() - openAt) / 1_000_000
                if (trace == null) ReadyDiagnostics.record(stage, ms) else ReadyDiagnostics.stage(trace, stage, ms)
            }
            check(audio.state == AudioTrack.STATE_INITIALIZED)
            if (base == 0L && android.os.Build.VERSION.SDK_INT >= 31) runCatching {
                audio.setStartThresholdInFrames(minOf(audio.bufferSizeInFrames, LIVE_PREBUFFER_BYTES / 2,
                    if (ready) stream.state().size / 2 else Int.MAX_VALUE))
            }
            var actualSpeed = 1f
            var lastSpeedCheck = 0L
            var speedSupported = true
            fun updateSpeed(state: LivePcmBuffer.State, initial: Boolean = false) {
                val now = monotonicClock()
                // Ready PCM has its complete duration; react sooner when the next cue
                // joins mid-speech. Live PCM keeps its existing streaming cadence.
                val speedCheckMs = if (ready) 200 else 750
                if (!speedSupported || (!initial && now - lastSpeedCheck < speedCheckMs)) return
                lastSpeedCheck = now
                val playedFrames = ((audio.playbackHeadPosition.toLong() and 0xffffffffL) - base).coerceAtLeast(0)
                val receivedMs = state.size * 1000L / (rate * 2)
                val remainingMs = (receivedMs - playedFrames * 1000L / rate).coerceAtLeast(0)
                if (Alpha20.timing && state.finished) {
                    pendingSpeech.computeIfPresent(speechId) { _, _ ->
                        DubPolicy.remaining(receivedMs, playedFrames, rate, actualSpeed)
                    }
                }
                val requested = adaptiveSpeed(speechId, remainingMs, state.finished, readyClip = ready)
                if (kotlin.math.abs(requested - actualSpeed) < if (initial) .01f else .05f) return
                runCatching {
                    audio.playbackParams = audio.playbackParams.setSpeed(requested).setPitch(1f)
                    actualSpeed = audio.playbackParams.speed
                }.onFailure {
                    speedSupported = false
                    Log.w(TAG, "PCM speed rejected; actual_speed=$actualSpeed")
                }
                Log.d(TAG, "PCM requested_speed=$requested actual_speed=$actualSpeed")
            }
            var offset = 0
            var playing = false
            var firstOutput = false
            var startedTrackNs = Long.MAX_VALUE
            val timestamp = AudioTimestamp()
            fun observeOutput() {
                if (!firstOutput && audio.getTimestamp(timestamp) && timestamp.framePosition > base && timestamp.nanoTime >= startedTrackNs) {
                    val observed = System.nanoTime() - timestamp.nanoTime
                    if (observed >= 0) {
                        latency.add(if (ready) "Hazır PCM ilk kare çıkış zaman damgası" else "PCM ilk kare çıkış zaman damgası", (monotonicClock() - enqueuedAt) * 1_000_000 - observed)
                        if (ready) ReadyDiagnostics.record("observed_pcm_timestamp", ((monotonicClock() - enqueuedAt) - observed / 1_000_000).coerceAtLeast(0))
                        trace?.let {
                            ReadyDiagnostics.stage(it, "cue_to_pcm_observed",
                                (monotonicClock() - it.firstAt - observed / 1_000_000).coerceAtLeast(0))
                            ReadyDiagnostics.stage(it, "play_to_pcm_observed", (timestamp.nanoTime - startedTrackNs) / 1_000_000)
                        }
                        firstOutput = true
                    }
                }
            }
            val writeAt = System.nanoTime()
            val data = ByteArray(4096)
            while (active()) {
                val state = stream.state()
                if (state.failed) return false
                if (playing) {
                    observeOutput()
                    updateSpeed(state)
                }
                val count = stream.readInto(offset, data)
                if (count == 0) {
                    if (state.finished && offset == state.size) break
                    Thread.sleep(10)
                    continue
                }
                var at = 0
                var lastWriteAt = android.os.SystemClock.elapsedRealtime()
                while (at < count && active() && !stream.state().failed) {
                    val n = audio.write(data, at, count - at, AudioTrack.WRITE_NON_BLOCKING)
                    check(n >= 0 && n % 2 == 0)
                    if (n == 0) {
                        if (android.os.SystemClock.elapsedRealtime() - lastWriteAt >= 2000L) return false
                        Thread.sleep(5)
                        continue
                    }
                    lastWriteAt = android.os.SystemClock.elapsedRealtime()
                    at += n
                    offset += n
                    if (!playing) {
                        DubEvents.log(if (ready) "ready_first_write" else "live_first_write",
                            trace?.turn ?: speechId, ms = monotonicClock() - enqueuedAt)
                        if (!active() || stream.state().failed) return false
                        updateSpeed(stream.state(), initial = true)
                        synchronized(playerLock) {
                            if (!active()) return false
                            startedTrackNs = System.nanoTime()
                            if (audio.playState != AudioTrack.PLAYSTATE_PLAYING) audio.play()
                            val route = audio.routedDevice
                            routeId = route?.id
                            DubEvents.log("route_" + (route?.type ?: -1), trace?.turn ?: speechId)
                            DubEvents.log(if (ready) "ready_play_request" else "live_play_request",
                                trace?.turn ?: speechId, ms = monotonicClock() - enqueuedAt)
                            if (ready) readyFence.mark(number, enqueuedAt)
                        }
                        if (ready) {
                            val requestedAt = monotonicClock()
                            ReadyDiagnostics.record("play_start", (requestedAt - enqueuedAt).coerceAtLeast(0))
                            trace?.let {
                                ReadyDiagnostics.stage(it, "head_to_play_request", (System.nanoTime() - readyHeadNs) / 1_000_000)
                                ReadyDiagnostics.stage(it, "pcm_first_write", (startedTrackNs - writeAt) / 1_000_000)
                                ReadyDiagnostics.stage(it, "cue_to_play_request", (requestedAt - it.firstAt).coerceAtLeast(0))
                            }
                        }
                        latency.add("PCM play çağrısı", (monotonicClock() - enqueuedAt) * 1_000_000)
                        playing = true
                        if (!ready) Log.d(TAG, "professional streaming_start_ms=${android.os.SystemClock.elapsedRealtime() - started}")
                    }
                }
            }
            val contentEnd = base + offset / 2L
            tail = contentEnd
            if (playing && active() && warmKey != null && Alpha20.continuous &&
                audio.routedDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                // A short nonblocking guard protects the final speech samples. Account only accepted frames.
                val guard = ShortArray(rate / 50)
                val written = audio.write(guard, 0, guard.size, AudioTrack.WRITE_NON_BLOCKING)
                if (written > 0) tail += written
            }
            // Drain the hardware buffer before releasing it, without blocking stop indefinitely.
            val drainAt = System.nanoTime()
            if (playing && active() && !stream.state().failed) {
                val deadline = android.os.SystemClock.elapsedRealtime() + maxOf(2000L, bufferBytes * 1000L / (rate * 2) + 1000L)
                while (active() && !stream.state().failed &&
                    (audio.playbackHeadPosition.toLong() and 0xffffffffL) < contentEnd &&
                    android.os.SystemClock.elapsedRealtime() < deadline) {
                    observeOutput()
                    Thread.sleep(5)
                }
                observeOutput()
            }
            val completed = playing && active() && !stream.state().failed &&
                (audio.playbackHeadPosition.toLong() and 0xffffffffL) >= contentEnd
            if (playing) ReadyDiagnostics.stage(trace, "pcm_drain", (System.nanoTime() - drainAt) / 1_000_000)
            finishingOnSpeaker = completed && warmKey != null &&
                runCatching { audio.routedDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }.getOrDefault(false)
            return completed
        } catch (_: Exception) {
            if (!ready && active()) professional.report("Canlı ses oynatma hatası. Tamamlanan kayıt varsa WAV arşivinde korunur.")
            return false
        } finally {
            track?.let { audio ->
                val reset = runCatching {
                    if (!Alpha20.continuous || !finishingOnSpeaker) {
                        audio.pause()
                        audio.flush()
                    }
                    if (!finishingOnSpeaker) false else {
                        audio.playbackParams = android.media.PlaybackParams().allowDefaults().setSpeed(1f).setPitch(1f)
                        if (Alpha20.continuous) routeId != null && routeId == audio.routedDevice?.id &&
                            tail < Int.MAX_VALUE else audio.playbackHeadPosition == 0
                    }
                }.getOrDefault(false)
                val manager = warmManager
                val key = warmKey
                val stamp = warmStamp
                val kept = synchronized(playerLock) {
                    if (reset && finishingOnSpeaker && manager != null && key != null && active() &&
                        Services.settings.experimentalReadyWarmAudio &&
                        runCatching { stamp == outputStamp(manager) }.getOrDefault(false)) {
                        val idle = if (Alpha20.continuous) IdleTrack(audio, tail, routeId)
                            else IdleTrack(audio, 0, null)
                        val token = readyWarm.keep(key, idle)
                        warmExpiry.postDelayed({ readyWarm.expire(token) }, 2_500L)
                        true
                    } else false
                }
                if (!kept) runCatching { audio.release() }
            }
        }
    }

    private fun playProfessional(number: Int, wav: ByteArray, output: DubbingOutput,
                                 enqueuedAt: Long? = null, speechId: Long? = null): Boolean {
        val duration = VoiceArchive.durationMs(wav) ?: return false
        if (output == DubbingOutput.TV) {
            synchronized(playerLock) {
                if (generation.get() != number || server == null) return false
                server?.sendSpeech(wav, duration)
            }
            sleepUnlessStopped(number, duration + 250L)
            return generation.get() == number
        }
        val source = object : MediaDataSource() {
            override fun getSize() = wav.size.toLong()
            override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                if (size == 0) return 0
                if (position !in 0L until wav.size.toLong()) return -1
                val start = position.toInt()
                val count = minOf(size, wav.size - start)
                wav.copyInto(buffer, offset, start, start + count)
                return count
            }
            override fun close() = Unit
        }
        var actualSpeed = 1f
        val finished = CountDownLatch(1)
        val success = java.util.concurrent.atomic.AtomicBoolean(false)
        try {
            synchronized(playerLock) {
                if (generation.get() != number) return false
                player = MediaPlayer().apply {
                    setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                }
                player?.apply {
                    setOnCompletionListener { success.set(true); finished.countDown() }
                    setOnErrorListener { _, _, _ -> finished.countDown(); true }
                    setDataSource(source)
                    prepare()
                    val speed = enqueuedAt?.let { adaptiveSpeed(speechId, duration.toLong()) } ?: (Services.settings.professionalPlaybackPercent / 100f)
                    if (speed != 1f) runCatching {
                        playbackParams = playbackParams.setSpeed(speed).setPitch(1f)
                        actualSpeed = playbackParams.speed
                    }.onFailure { Log.w(TAG, "WAV speed unsupported; normal playback retained", it) }
                    if (!isPlaying) start()
                    if (speechId != null) DubEvents.log("wav_play_request", speechId)
                    enqueuedAt?.let { latency.add("WAV start çağrısı", (monotonicClock() - it) * 1_000_000) }
                }
            }
            Log.d(TAG, "WAV actual_speed=$actualSpeed")
            var lastPosition = 0
            var lastAdjustment = monotonicClock()
            var canAdjust = true
            var deadline = android.os.SystemClock.elapsedRealtime() + 2500L
            var firstOutput = false
            while (generation.get() == number && android.os.SystemClock.elapsedRealtime() < deadline) {
                val position = synchronized(playerLock) { runCatching { player?.currentPosition }.getOrNull() }
                if (position != null && position > lastPosition) {
                    if (Alpha20.timing && speechId != null) {
                        pendingSpeech.computeIfPresent(speechId) { _, _ ->
                            ((duration - position).coerceAtLeast(0) / actualSpeed).toLong()
                        }
                    }
                    lastPosition = position
                    deadline = android.os.SystemClock.elapsedRealtime() + 2500L
                }
                if (position != null && canAdjust && enqueuedAt != null && monotonicClock() - lastAdjustment >= 750) {
                    lastAdjustment = monotonicClock()
                    val desired = adaptiveSpeed(speechId, (duration - position).coerceAtLeast(0).toLong())
                    if (kotlin.math.abs(desired - actualSpeed) >= .05f) {
                        synchronized(playerLock) {
                            if (generation.get() == number) player?.let { audio ->
                                runCatching {
                                    audio.playbackParams = audio.playbackParams.setSpeed(desired).setPitch(1f)
                                    actualSpeed = audio.playbackParams.speed
                                }.onFailure { canAdjust = false }
                            }
                        }
                        Log.d(TAG, "WAV requested_speed=$desired actual_speed=$actualSpeed")
                    }
                }
                if (!firstOutput && enqueuedAt != null) {
                    val timestamp = synchronized(playerLock) { runCatching { player?.timestamp }.getOrNull() }
                    if (timestamp != null && timestamp.anchorMediaTimeUs > 0 && timestamp.mediaClockRate > 0) {
                        val sinceAnchor = System.nanoTime() - timestamp.anchorSystemNanoTime
                        if (sinceAnchor >= 0) {
                            latency.add("WAV ilk medya zaman damgası", (monotonicClock() - enqueuedAt) * 1_000_000 - sinceAnchor)
                            firstOutput = true
                        }
                    }
                }
                if (finished.await(if (firstOutput || enqueuedAt == null) 50 else 10, TimeUnit.MILLISECONDS)) break
            }
            return generation.get() == number && success.get()
        } catch (_: Exception) {
            professional.report("WAV arşive kaydedildi fakat telefon sesi oynatamadı.")
            return false
        } finally {
            synchronized(playerLock) {
                if (generation.get() == number) {
                    player?.release()
                    player = null
                }
            }
            source.close()
        }
    }

    private fun voiceQueue(name: String, capacity: Int) =
        ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, ArrayBlockingQueue(capacity),
            { job -> Thread(job, name).apply { isDaemon = true } }, ThreadPoolExecutor.AbortPolicy())

    private fun run(number: Int, lines: List<SpokenLine>, output: DubbingOutput) {
        ttsHolder.value
        if (!ready.await(5, TimeUnit.SECONDS)) return
        for (line in lines) {
            if (generation.get() != number) return
            val before = cast.assignments
            val voice = cast.voiceFor(line)
            if (cast.assignments != before) cast.toJson().let { json -> castJson = json; onCastChanged?.invoke(json) }
            tone(voice)
            val id = "line-$number-${System.nanoTime()}"
            val finished = CountDownLatch(1).also { done[id] = it }
            when (output) {
                DubbingOutput.PHONE -> {
                    tts.speak(line.turkish, TextToSpeech.QUEUE_ADD, null, id)
                    finished.await(30, TimeUnit.SECONDS)
                }
                DubbingOutput.TV -> {
                    val file = File(appContext.cacheDir, "speech.wav")
                    if (tts.synthesizeToFile(line.turkish, null, file, id) != TextToSpeech.SUCCESS) { done.remove(id); continue }
                    finished.await(30, TimeUnit.SECONDS)
                    if (generation.get() != number) return
                    val wav = runCatching { file.readBytes() }.getOrNull() ?: continue
                    val milliseconds = wavDurationMs(wav) ?: continue
                    server?.sendSpeech(wav, milliseconds)
                    // TV sesi ağdan alıp çalmaya biraz geç başlar; sıradaki cümle bunu kesmesin.
                    sleepUnlessStopped(number, milliseconds + 250L)
                }
            }
        }
    }

    private fun tone(voice: DubbingVoice) {
        tts.setPitch(voice.pitch)
        tts.setSpeechRate(voice.rate)
    }

    private fun sleepUnlessStopped(number: Int, milliseconds: Long) {
        val until = android.os.SystemClock.elapsedRealtime() + milliseconds
        while (generation.get() == number && android.os.SystemClock.elapsedRealtime() < until) Thread.sleep(50)
    }

    companion object {
        private const val TAG = "CouchSubsDubbing"
        /** Bekleyen en çok cümle (masaüstüyle aynı): fazlası eskiden başlayarak atlanır. */
        const val BACKLOG = 3
        private const val LIVE_PREBUFFER_BYTES = 1280 // 40 ms at 16 kHz mono PCM16
        const val PREVIEW = "Merhaba, oyundaki karakterleri Türkçe seslendireceğim."

        /** RIFF/WAVE başlığından süre (ms); PCM değilse ya da başlık bozuksa null. */
        fun wavDurationMs(wav: ByteArray): Int? {
            fun int(at: Int) = (wav[at].toInt() and 0xff) or ((wav[at + 1].toInt() and 0xff) shl 8) or
                ((wav[at + 2].toInt() and 0xff) shl 16) or ((wav[at + 3].toInt() and 0xff) shl 24)
            if (wav.size < 44 || String(wav, 0, 4, Charsets.US_ASCII) != "RIFF" || String(wav, 8, 4, Charsets.US_ASCII) != "WAVE") return null
            var at = 12
            var byteRate = 0
            while (at + 8 <= wav.size) {
                val id = String(wav, at, 4, Charsets.US_ASCII)
                val size = int(at + 4)
                if (id == "fmt " && at + 16 <= wav.size) byteRate = int(at + 16)
                if (id == "data") {
                    if (byteRate <= 0) return null
                    val bytes = minOf(size.toLong() and 0xffffffffL, (wav.size - at - 8).toLong())
                    return (bytes * 1000 / byteRate).toInt()
                }
                at += 8 + size
                if (size < 0) return null
            }
            Log.w(TAG, "WAV: veri parçası yok")
            return null
        }
    }
}
