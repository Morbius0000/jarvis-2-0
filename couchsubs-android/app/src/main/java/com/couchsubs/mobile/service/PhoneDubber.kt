// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.service

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaPlayer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import com.couchsubs.mobile.Services
import com.couchsubs.mobile.core.ProfessionalVoice
import com.couchsubs.mobile.core.LivePcmBuffer
import com.couchsubs.mobile.core.VoiceArchive
import com.couchsubs.mobile.core.VoiceFailure
import com.couchsubs.mobile.core.VoiceRequest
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
import java.util.concurrent.atomic.AtomicInteger

/**
 * Telefonda Türkçe dublaj: çeviri telefonun kendi Türkçe sesiyle (TextToSpeech) okunur. iPhone PhoneDubber ve Windows'taki
 * "Hızlı" dublajla aynı: indirme yok, karakterler ton ve hızla ayrılır ([DubbingVoice.pitch], [DubbingVoice.rate]), ses
 * atamaları ([VoiceCast]) masaüstüyle aynı kural. Ses ya bu telefondan çalar ya da WAV olarak TV uygulamasına gider
 * ([SubtitleServer.sendSpeech]). Yeni altyazı gelince eski cümleler kesilir: dublaj hep ekrandaki altyazıyı söyler.
 */
class PhoneDubber(context: Context) {
    private val appContext = context.applicationContext
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "CouchSubs dubbing").apply { isDaemon = true } }
    val liveStats = LiveDubbingStats()
    private val voiceWorker = voiceQueue("JARVIS voice preparation", LiveDubbingPolicy.PREPARATION_CAPACITY)
    private val voicePlayer = voiceQueue("JARVIS voice playback", LiveDubbingPolicy.PLAYBACK_CAPACITY)
    fun liveQueueDepth(): Pair<Int, Int> = voiceWorker.queue.size to voicePlayer.queue.size
    private val speechIds = java.util.concurrent.atomic.AtomicLong()
    private val pendingSpeech = java.util.concurrent.ConcurrentHashMap<Long, Long>()
    fun pendingSpeechMs(): Long = pendingSpeech.values.sum()
    private fun adaptiveSpeed(enqueuedAt: Long, id: Long? = null): Float = LiveDubbingPolicy.speed(
        Services.settings.professionalPlaybackPercent, Services.settings.adaptiveDubbingSpeed,
        voiceWorker.queue.size + voicePlayer.queue.size,
        monotonicClock() - enqueuedAt,
        if (id == null) -1 else pendingSpeech.entries.sumOf { if (it.key == id) 0L else it.value })
    private val generation = AtomicInteger()
    private val playerLock = Any()
    private val admissionLock = Any()
    private var player: MediaPlayer? = null
    val voiceArchive = VoiceArchive(File(appContext.filesDir, "JarvisVoice/v1"))
    private val voiceBudget = appContext.getSharedPreferences("jarvis-voice-budget", Context.MODE_PRIVATE)
    private val elevenLabs = ElevenLabsVoice(
        { Services.settings.secrets.get("elevenlabs") },
        useMultiContext = { Services.settings.experimentalMultiContext },
    ) { first, complete ->
        Log.d(TAG, "professional first_audio_ms=$first generation_ms=$complete")
    }
    fun professionalTransportStatus(): String = elevenLabs.transportStatus
    val professional = ProfessionalVoice(
        voiceArchive,
        elevenLabs,
        { voiceBudget.getBoolean("pending", false) },
        { value -> voiceBudget.edit().putBoolean("pending", value).commit() },
    )
    private val ready = CountDownLatch(1)
    @Volatile private var turkish = false
    private val done = java.util.concurrent.ConcurrentHashMap<String, CountDownLatch>()
    private val tts: TextToSpeech = TextToSpeech(appContext) { status ->
        if (status == TextToSpeech.SUCCESS) turkish = setTurkish()
        ready.countDown()
    }

    /** Altyazı sunucusu (çeviri sürerken); yoksa TV'ye ses gitmez. */
    @Volatile var server: SubtitleServer? = null
    /** Yeni bir karaktere ses verildi; ayarlara kaydedilir (JSON, bkz. [VoiceCast.toJson]). */
    @Volatile var onCastChanged: ((String) -> Unit)? = null
    /** Ses atamaları: ayarlardaki JSON değişince yeniden okunur; tireli konuşmanın sırası oturum boyunca korunur. */
    private var cast = VoiceCast()
    private var castJson: String? = null

    init {
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) { utteranceId?.let { done.remove(it)?.countDown() } }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { utteranceId?.let { done.remove(it)?.countDown() } }
            override fun onError(utteranceId: String?, errorCode: Int) { utteranceId?.let { done.remove(it)?.countDown() } }
            override fun onStop(utteranceId: String?, interrupted: Boolean) { utteranceId?.let { done.remove(it)?.countDown() } }
        })
    }

    /** Telefonda Türkçe ses var mı (yoksa ayarlarda ses paketinin nereden ekleneceği yazar). */
    fun hasTurkishVoice(): Boolean {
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
            synchronized(admissionLock) { enqueueProfessional(lines, output, capturedAt) }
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

    private fun enqueueProfessional(lines: List<SpokenLine>, output: DubbingOutput, enqueuedAt: Long) {
        val number = generation.get()
        for (line in lines) {
            liveStats.offered()
            // Capture the assignment at enqueue time; a later settings change stops this generation.
            val request = Services.settings.professionalRequest(line)
            if (request == null) {
                liveStats.fail("Karakter veya varsayılan Voice ID eksik.")
                professional.report("Karakter için ses ataması veya varsayılan Voice ID eksik.")
                continue
            }
            val speechId = speechIds.incrementAndGet()
            // Rough estimate until finalized PCM supplies the actual duration.
            pendingSpeech[speechId] = (request.text.length * 65L).coerceIn(350L, 30_000L)
            try {
                voiceWorker.execute {
                    var handedOff = false
                    try {
                        fun active() = generation.get() == number
                        fun age() = monotonicClock() - enqueuedAt
                        // Backpressure only on the preparation worker, never the OCR/capture thread.
                        // Keep a playback slot available BEFORE submitting potentially paid audio.
                        while (active() && !LiveDubbingPolicy.expired(age()) &&
                            voicePlayer.queue.remainingCapacity() == 0) Thread.sleep(20)
                        if (!active() || LiveDubbingPolicy.expired(age())) {
                            liveStats.skip(if (!active()) "Oturum değişti." else "20 sn geçti; eski replik ücretli üretime gönderilmedi.")
                            return@execute
                        }
                        if (output == DubbingOutput.TV && server == null) {
                            liveStats.fail("TV ses bağlantısı hazır değil.")
                            professional.report("TV ses bağlantısı hazır değil. Telefonda çalmayı seçin.")
                            return@execute
                        }
                        val started = android.os.SystemClock.elapsedRealtime()
                        val stream = if (output == DubbingOutput.PHONE) LivePcmBuffer() else null
                        var streamed = false
                        var rejected = false
                        fun schedulePlayback(task: () -> Boolean): Boolean = synchronized(admissionLock) {
                            if (!active()) {
                                liveStats.skip("Oturum değişti.")
                                return@synchronized false
                            }
                            try {
                                voicePlayer.execute {
                                    try {
                                        if (!active()) liveStats.skip("Oturum değişti.")
                                        else if (age() >= LiveDubbingPolicy.MAX_PLAYBACK_AGE_MS)
                                            liveStats.skip("Replik oynatma sırasındayken güncelliğini yitirdi.")
                                        else if (task()) liveStats.played()
                                        else liveStats.fail("Ses oynatma tamamlanmadı veya oturum durdu.")
                                    } finally { pendingSpeech.remove(speechId) }
                                }
                                handedOff = true
                                true
                            } catch (_: RejectedExecutionException) {
                                liveStats.fail("Oynatma kuyruğu dolu; tamamlanan ses arşivde kalır.")
                                false
                            }
                        }
                        fun maySubmit() = !LiveDubbingPolicy.expired(age())
                        val wav = try {
                            if (stream == null) professional.audio(request, ::active, ::maySubmit)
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
                        stream?.finish(wav != null)
                        if (wav == null) {
                            if (!active()) liveStats.skip("Oturum değişti.")
                            else liveStats.fail(professional.state().issue ?: "Ses hazırlanamadı.")
                            return@execute
                        }
                        VoiceArchive.durationMs(wav)?.let { duration ->
                            pendingSpeech.computeIfPresent(speechId) { _, _ -> duration.toLong() }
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
            if (!ready.await(5, TimeUnit.SECONDS)) return@execute
            tone(voice)
            tts.speak(PREVIEW, TextToSpeech.QUEUE_FLUSH, null, "preview")
        }
    }

    fun stop() {
        val cancelled = mutableListOf<Runnable>()
        synchronized(admissionLock) {
            synchronized(playerLock) {
                generation.incrementAndGet()
                player?.release()
                player = null
            }
            voiceWorker.queue.drainTo(cancelled)
            voicePlayer.queue.drainTo(cancelled)
            pendingSpeech.clear()
        }
        liveStats.skip("Oturum durduruldu; bekleyen işler iptal edildi.", cancelled.size)
        runCatching { tts.stop() }
        done.values.forEach { it.countDown() }
        done.clear()
        server?.stopSpeech()
    }

    /** Runs on the existing serial playback worker, never on the WebSocket callback thread. */
    private fun playLivePcm(number: Int, stream: LivePcmBuffer, started: Long, enqueuedAt: Long,
                            speechId: Long): Boolean {
        var track: AudioTrack? = null
        try {
            // A small prebuffer reduces underruns; don't delay very short completed lines.
            while (generation.get() == number) {
                val state = stream.state()
                if (state.failed || monotonicClock() - enqueuedAt >=
                    LiveDubbingPolicy.MAX_PLAYBACK_AGE_MS) return false
                if (state.size >= LIVE_PREBUFFER_BYTES || state.finished) break
                Thread.sleep(10)
            }
            if (generation.get() != number || stream.state().failed) return false
            val minimum = AudioTrack.getMinBufferSize(VoiceArchive.RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            check(minimum > 0)
            val bufferBytes = maxOf(minimum, 4096)
            val audio = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(VoiceArchive.RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(bufferBytes)
                .setTransferMode(AudioTrack.MODE_STREAM).build()
            track = audio
            check(audio.state == AudioTrack.STATE_INITIALIZED)
            var offset = 0
            var playing = false
            while (generation.get() == number) {
                val state = stream.state()
                if (state.failed) return false
                val data = stream.read(offset, 4096)
                if (data == null) {
                    if (state.finished && offset == state.size) break
                    Thread.sleep(10)
                    continue
                }
                var at = 0
                var lastWriteAt = android.os.SystemClock.elapsedRealtime()
                while (at < data.size && generation.get() == number && !stream.state().failed) {
                    val n = audio.write(data, at, data.size - at, AudioTrack.WRITE_NON_BLOCKING)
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
                        if (generation.get() != number || stream.state().failed) return false
                        audio.play()
                        val speed = adaptiveSpeed(enqueuedAt, speechId)
                        if (speed != 1f) runCatching {
                            audio.playbackParams = audio.playbackParams.setSpeed(speed).setPitch(1f)
                        }.onFailure { Log.w(TAG, "Live PCM speed unsupported; normal playback retained", it) }
                        playing = true
                        Log.d(TAG, "professional streaming_start_ms=${android.os.SystemClock.elapsedRealtime() - started}")
                    }
                }
            }
            // Drain the hardware buffer before releasing it, without blocking stop indefinitely.
            if (playing && generation.get() == number && !stream.state().failed) {
                val deadline = android.os.SystemClock.elapsedRealtime() + maxOf(2000L, bufferBytes * 1000L / (VoiceArchive.RATE * 2) + 1000L)
                while (generation.get() == number && !stream.state().failed &&
                    (audio.playbackHeadPosition.toLong() and 0xffffffffL) < offset / 2L &&
                    android.os.SystemClock.elapsedRealtime() < deadline) Thread.sleep(10)
            }
            return playing && generation.get() == number && !stream.state().failed &&
                (audio.playbackHeadPosition.toLong() and 0xffffffffL) >= offset / 2L
        } catch (_: Exception) {
            if (generation.get() == number) professional.report("Canlı ses oynatma hatası. Tamamlanan kayıt varsa WAV arşivinde korunur.")
            return false
        } finally {
            track?.let { audio ->
                runCatching { audio.pause() }
                runCatching { audio.flush() }
                runCatching { audio.release() }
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
        val file = runCatching { File.createTempFile("jarvis-voice-", ".wav", appContext.cacheDir) }.getOrNull() ?: run {
            professional.report("Telefon ses için geçici dosya oluşturamadı.")
            return false
        }
        var actualSpeed = 1f
        val finished = CountDownLatch(1)
        val success = java.util.concurrent.atomic.AtomicBoolean(false)
        try {
            file.writeBytes(wav)
            synchronized(playerLock) {
                if (generation.get() != number) return false
                player = MediaPlayer().apply {
                    setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                }
                player?.apply {
                    setOnCompletionListener { success.set(true); finished.countDown() }
                    setOnErrorListener { _, _, _ -> finished.countDown(); true }
                    setDataSource(file.path)
                    prepare()
                    start()
                    val speed = enqueuedAt?.let { adaptiveSpeed(it, speechId) } ?: (Services.settings.professionalPlaybackPercent / 100f)
                    if (speed != 1f) runCatching {
                        playbackParams = playbackParams.setSpeed(speed).setPitch(1f)
                        actualSpeed = speed
                    }.onFailure { Log.w(TAG, "WAV speed unsupported; normal playback retained", it) }
                }
            }
            val deadline = android.os.SystemClock.elapsedRealtime() + (duration / actualSpeed).toLong() + 2500L
            while (generation.get() == number && android.os.SystemClock.elapsedRealtime() < deadline) {
                if (finished.await(50, TimeUnit.MILLISECONDS)) break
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
            file.delete()
        }
    }

    private fun voiceQueue(name: String, capacity: Int) =
        ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, ArrayBlockingQueue(capacity),
            { job -> Thread(job, name).apply { isDaemon = true } }, ThreadPoolExecutor.AbortPolicy())

    private fun run(number: Int, lines: List<SpokenLine>, output: DubbingOutput) {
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
