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
    private val voiceWorker = voiceQueue("JARVIS voice preparation")
    private val voicePlayer = voiceQueue("JARVIS voice playback")
    private val generation = AtomicInteger()
    private val playerLock = Any()
    private var player: MediaPlayer? = null
    val voiceArchive = VoiceArchive(File(appContext.filesDir, "JarvisVoice/v1"))
    private val voiceBudget = appContext.getSharedPreferences("jarvis-voice-budget", Context.MODE_PRIVATE)
    private val elevenLabs = ElevenLabsVoice({ Services.settings.secrets.get("elevenlabs") }) { first, complete ->
        Log.d(TAG, "professional first_audio_ms=$first generation_ms=$complete")
    }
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

    fun speak(lines: List<SpokenLine>, castJson: String?, output: DubbingOutput) {
        if (lines.isEmpty()) return
        if (Services.settings.professionalDubbing) {
            val number = generation.get()
            for (line in lines.takeLast(BACKLOG)) {
                voiceWorker.execute {
                    if (generation.get() != number) return@execute
                    val request = Services.settings.professionalRequest(line) ?: run {
                        professional.report("Karakter için ses ataması veya varsayılan Voice ID eksik.")
                        return@execute
                    }
                    if (output == DubbingOutput.TV && server == null) {
                        professional.report("TV ses bağlantısı hazır değil. Telefonda çalmayı seçin.")
                        return@execute
                    }
                    val started = android.os.SystemClock.elapsedRealtime()
                    // Only phone output can play incremental PCM; TV retains the verified WAV protocol.
                    val stream = if (output == DubbingOutput.PHONE) LivePcmBuffer() else null
                    var streamed = false
                    val wav = try {
                        if (stream == null) professional.audio(request) { generation.get() == number }
                        else professional.streamAudio(request, onPcm = { chunk ->
                            if (generation.get() == number && stream.append(chunk) && !streamed) {
                                voicePlayer.execute { playLivePcm(number, stream, started) }
                                streamed = true
                            }
                        }) { generation.get() == number }
                    } catch (error: Exception) {
                        stream?.finish(false)
                        throw error
                    }
                    stream?.finish(wav != null)
                    // A streamed line must not be played a second time as a completed WAV.
                    // Cache hits do not invoke the PCM callback and still use the existing path.
                    if (wav == null || streamed) return@execute
                    val readyAt = android.os.SystemClock.elapsedRealtime()
                    if (generation.get() != number) return@execute
                    voicePlayer.execute {
                        if (generation.get() == number) {
                            Log.d(TAG, "professional prepare_ms=${readyAt - started} playback_queue_ms=${android.os.SystemClock.elapsedRealtime() - readyAt}")
                            playProfessional(number, wav, output)
                        }
                    }
                }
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
        voicePlayer.execute { playProfessional(number, wav, DubbingOutput.PHONE) }
        return true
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
        synchronized(playerLock) {
            generation.incrementAndGet()
            player?.release()
            player = null
        }
        voiceWorker.queue.clear()
        voicePlayer.queue.clear()
        runCatching { tts.stop() }
        done.values.forEach { it.countDown() }
        done.clear()
        server?.stopSpeech()
    }

    /** Runs on the existing serial playback worker, never on the WebSocket callback thread. */
    private fun playLivePcm(number: Int, stream: LivePcmBuffer, started: Long) {
        var track: AudioTrack? = null
        try {
            // A small prebuffer reduces underruns; don't delay very short completed lines.
            while (generation.get() == number) {
                val state = stream.state()
                if (state.failed) return
                if (state.size >= LIVE_PREBUFFER_BYTES || state.finished) break
                Thread.sleep(10)
            }
            if (generation.get() != number || stream.state().failed) return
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
                if (state.failed) return
                val data = stream.read(offset, 4096)
                if (data == null) {
                    if (state.finished && offset == state.size) break
                    Thread.sleep(10)
                    continue
                }
                var at = 0
                while (at < data.size && generation.get() == number && !stream.state().failed) {
                    val n = audio.write(data, at, data.size - at, AudioTrack.WRITE_NON_BLOCKING)
                    check(n >= 0 && n % 2 == 0)
                    if (n == 0) {
                        Thread.sleep(5)
                        continue
                    }
                    at += n
                    offset += n
                    if (!playing) {
                        if (generation.get() != number || stream.state().failed) return
                        audio.play()
                        val speed = Services.settings.professionalPlaybackPercent / 100f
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
        } catch (_: Exception) {
            if (generation.get() == number) professional.report("Canlı ses oynatma hatası. Tamamlanan kayıt varsa WAV arşivinde korunur.")
        } finally {
            track?.let { audio ->
                runCatching { audio.pause() }
                runCatching { audio.flush() }
                runCatching { audio.release() }
            }
        }
    }

    private fun playProfessional(number: Int, wav: ByteArray, output: DubbingOutput) {
        val duration = VoiceArchive.durationMs(wav) ?: return
        if (output == DubbingOutput.TV) {
            synchronized(playerLock) {
                if (generation.get() != number) return
                server?.sendSpeech(wav, duration)
            }
            sleepUnlessStopped(number, duration + 250L)
            return
        }
        val file = runCatching { File.createTempFile("jarvis-voice-", ".wav", appContext.cacheDir) }.getOrNull() ?: run {
            professional.report("Telefon ses için geçici dosya oluşturamadı.")
            return
        }
        var actualSpeed = 1f
        try {
            file.writeBytes(wav)
            synchronized(playerLock) {
                if (generation.get() != number) return
                player = MediaPlayer().apply {
                    setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                }
                player?.apply {
                    setDataSource(file.path)
                    prepare()
                    start()
                    val speed = Services.settings.professionalPlaybackPercent / 100f
                    if (speed != 1f) runCatching {
                        playbackParams = playbackParams.setSpeed(speed).setPitch(1f)
                        actualSpeed = speed
                    }.onFailure { Log.w(TAG, "WAV speed unsupported; normal playback retained", it) }
                }
            }
            sleepUnlessStopped(number, (duration / actualSpeed).toLong() + 100L)
        } catch (_: Exception) {
            professional.report("WAV arşive kaydedildi fakat telefon sesi oynatamadı.")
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

    private fun voiceQueue(name: String) =
        ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, ArrayBlockingQueue(BACKLOG),
            { job -> Thread(job, name).apply { isDaemon = true } }, ThreadPoolExecutor.DiscardOldestPolicy())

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
