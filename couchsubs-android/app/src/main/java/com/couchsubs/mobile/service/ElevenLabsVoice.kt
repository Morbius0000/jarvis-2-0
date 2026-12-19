// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.service

import com.couchsubs.mobile.core.ProfessionalVoiceProvider
import com.couchsubs.mobile.core.VoiceArchive
import com.couchsubs.mobile.core.VoiceFailure
import com.couchsubs.mobile.core.VoiceIssue
import com.couchsubs.mobile.core.VoiceQuote
import com.couchsubs.mobile.core.VoiceRequest
import com.couchsubs.mobile.core.readUpTo
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.ceil
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal class ElevenLabsVoice(
    private val key: () -> String?,
    private val endpoint: String = "https://api.elevenlabs.io",
    private val useMultiContext: () -> Boolean = { false },
    private val warmModel: () -> String? = { null },
    private val failureDiagnostic: (String) -> Unit = {},
    private val transportMetric: (String, Long) -> Unit = { _, _ -> },
    private val timing: (firstAudioMs: Long, completeMs: Long) -> Unit = { _, _ -> },
) : ProfessionalVoiceProvider {
    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    private data class Model(val rate: Double, val maxChars: Long)
    private data class Cached<T>(val value: T, val at: Long) {
        fun fresh(now: Long, age: Long) = now - at in 0 until age
    }

    private val metadataLock = Any()
    private var metadataKey: String? = null
    private var catalogue: Cached<Map<String, Model>>? = null
    private val voices = LinkedHashMap<String, Cached<Unit>>()
    private data class Permit(val request: VoiceRequest, val secret: String, val multi: Boolean,
                              val live: Boolean, val epoch: Long, val credits: Int,
                              val preparedSocket: MultiDialogueSocket?)
    @Volatile private var permit: Permit? = null
    private val creditWindow = CreditWindow()
    private val sessionEpoch = java.util.concurrent.atomic.AtomicLong()
    private var reusable: MultiDialogueSocket? = null
    @Volatile private var disabledMultiEpoch = Long.MIN_VALUE
    @Volatile var transportStatus = "Standart ElevenLabs bağlantısı"
        private set
    private val idleCloser = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { job ->
        Thread(job, "JARVIS dialogue idle cleanup").apply { isDaemon = true }
    }

    override fun beginLiveSession() {
        val epoch = sessionEpoch.incrementAndGet()
        // Metadata only. Overlap the first balance query with game/capture startup.
        idleCloser.execute {
            val secret = key()?.takeIf { it.isNotBlank() } ?: return@execute
            if (sessionEpoch.get() != epoch) return@execute
            val available = runCatching {
                creditWindow.prime(secret, epoch, System.nanoTime()) { checkAccount(secret) }
            }.getOrNull() ?: return@execute
            val model = warmModel()
            if (available > 0 && sessionEpoch.get() == epoch && useMultiContext() && model == "eleven_v4_turbo") {
                // Only upgrade. The quote and durable reservation still gate every context and text frame.
                contextSocket(secret, model).also(::releaseLater)
            }
        }
    }
    override fun endLiveSession() {
        val epoch = sessionEpoch.incrementAndGet()
        idleCloser.execute {
            if (sessionEpoch.get() == epoch) synchronized(this) {
                reusable?.disposeIfInactive()
            }
        }
    }

    @Synchronized private fun contextSocket(secret: String, model: String): MultiDialogueSocket {
        reusable?.takeIf { it.matches(secret, model) }?.let { return it }
        reusable?.dispose()
        return MultiDialogueSocket(client, endpoint, secret, model, transportMetric).also { reusable = it }
    }

    private fun releaseLater(socket: MultiDialogueSocket) {
        idleCloser.schedule({ socket.disposeIfIdle() }, 13, TimeUnit.SECONDS)
    }

    /** Uses metadata GETs only, even when a live session is enabled. */
    fun checkConnection(request: VoiceRequest?): String {
        val secret = secret()
        val remaining = checkAccount(secret)
        if (request == null) return "Hesap bağlantısı doğrulandı. Kalan kredi: $remaining. Model ve ses denetimi için bir Voice ID girin."
        val estimate = metadata(request, secret, refresh = true)
        if (remaining < estimate) throw VoiceFailure("ElevenLabs kredisi yetersiz: $remaining kaldı, $estimate gerekiyor.")
        return "Hesap, model ve Voice ID doğrulandı. Standart tarife. Kalan kredi: $remaining. Örnek replik üst sınırı: $estimate kredi."
    }

    override fun quote(request: VoiceRequest): VoiceQuote = quote(request, live = false)

    override fun quote(request: VoiceRequest, live: Boolean): VoiceQuote {
        permit = null
        val secret = secret()
        val epoch = sessionEpoch.get()
        val remaining = if (live) creditWindow.remaining(secret, epoch, System.nanoTime()) {
            checkAccount(secret)
        } else checkAccount(secret)
        if (remaining == 0L) throw VoiceFailure("ElevenLabs hesap kredisi kalmadı.")
        val estimate = metadata(request, secret, refresh = false)
        // The local session controller must persist its reservation before synthesis.
        // A quote alone is not a spend; debit the allowance when the approved render starts.
        val multi = live && useMultiContext() && request.modelId == "eleven_v4_turbo" && disabledMultiEpoch != epoch
        val preparedSocket = if (multi && estimate <= remaining) {
            // No text is sent here. Overlap the upgrade with the local durable reservation.
            // Keep this exact attempt even if its handshake fails before the reservation is committed.
            contextSocket(secret, request.modelId).also(::releaseLater)
        } else null
        permit = Permit(request, secret, multi, live, epoch, estimate, preparedSocket)
        return VoiceQuote(estimate, remaining)
    }

    override fun synthesize(request: VoiceRequest): ByteArray = synthesize(request) { true }

    override fun synthesize(request: VoiceRequest, stillNeeded: () -> Boolean): ByteArray =
        synthesizeStreaming(request, stillNeeded) { }

    override fun synthesizeStreaming(request: VoiceRequest, stillNeeded: () -> Boolean, onPcm: (ByteArray) -> Unit): ByteArray {
        return synthesizeStreaming(request, stillNeeded, { true }, onPcm)
    }

    override fun synthesizeStreaming(request: VoiceRequest, stillNeeded: () -> Boolean, maySubmit: () -> Boolean,
                                     onPcm: (ByteArray) -> Unit): ByteArray {
        val approved = permit
        permit = null
        if (approved?.request != request || approved.secret != key()) {
            throw VoiceFailure("ElevenLabs anahtarı veya istek doğrulaması değişti.", beforeText = true)
        }
        if (!stillNeeded()) throw VoiceFailure("Ses isteği gönderilmeden durduruldu.", beforeText = true)
        if (approved.live && (sessionEpoch.get() != approved.epoch ||
                !creditWindow.debit(approved.secret, approved.epoch, approved.credits))) {
            throw VoiceFailure("Canlı kredi penceresi değişti veya bütçe yetersiz.", beforeText = true)
        }
        try {
            return renderApproved(approved, request, stillNeeded, {
                stillNeeded() && maySubmit() && key() == approved.secret &&
                    (!approved.live || sessionEpoch.get() == approved.epoch)
            }, onPcm)
        } catch (error: VoiceFailure) {
            if (approved.live && error.beforeText) creditWindow.release(approved.secret, approved.epoch, approved.credits)
            throw error
        }
    }

    private fun renderApproved(approved: Permit, request: VoiceRequest, stillNeeded: () -> Boolean,
                               maySubmit: () -> Boolean,
                               onPcm: (ByteArray) -> Unit): ByteArray {
        val dialogueId = java.util.UUID.randomUUID()
        fun diagnostic(transport: String, error: VoiceFailure, firstPcm: Boolean) {
            val phase = if (error.beforeText) "before_text" else if (firstPcm) "first_pcm" else "sent"
            failureDiagnostic("line=$dialogueId transport=$transport phase=$phase provider=${error.providerId ?: "-"} " +
                "json_code=${error.jsonCode ?: "-"} close_code=${error.closeCode ?: "-"}")
        }
        if (approved.multi) {
            var firstPcm = false
            val socket = approved.preparedSocket ?: contextSocket(approved.secret, request.modelId)
            try {
                transportStatus = "Kalıcı ElevenLabs bağlantısı (deneysel)"
                return socket.render(request, stillNeeded, maySubmit, { firstPcm = true; onPcm(it) }, timing)
            } catch (error: VoiceFailure) {
                diagnostic("persistent", error, firstPcm)
                if (!error.beforeText || !error.transportFailure || !maySubmit()) throw error
                // A confirmed pre-text failure cannot have consumed synthesis credits.
                // Keep the same durable reservation; never retry submitted/ambiguous text.
                disabledMultiEpoch = approved.epoch
                socket.dispose()
                transportStatus = "Kalıcı bağlantı reddedildi; standart bağlantıya güvenli dönüş"
            } finally {
                releaseLater(socket)
            }
        } else if (disabledMultiEpoch != approved.epoch || !approved.live) {
            transportStatus = "Standart ElevenLabs bağlantısı"
        }
        val startedAt = System.nanoTime()
        val dialogue = DialogueFrames { chunk ->
            // A local playback failure must not interrupt the paid provider request or the archive.
            if (stillNeeded()) runCatching { onPcm(chunk) }
        }
        val done = CountDownLatch(1)
        val lock = Any()
        var submitted = false
        var firstAt: Long? = null
        var sentAt: Long? = null
        var result: Result<ByteArray>? = null

        fun fail(error: VoiceFailure) {
            synchronized(lock) {
                if (result != null) return
                val failure = error.atSubmission(submitted)
                diagnostic("standard", failure, dialogue.hasAudio)
                result = Result.failure(failure)
                done.countDown()
            }
        }

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                transportMetric("WebSocket standart açılış", System.nanoTime() - startedAt)
                synchronized(lock) {
                    if (result != null) return
                    if (!stillNeeded()) {
                        fail(VoiceFailure("Ses isteği gönderilmeden durduruldu."))
                        return
                    }
                    val begin = JSONObject().put("voices", JSONArray().put(request.voiceId))
                    val input = JSONObject().put("voice_id", request.voiceId).put("text", request.text)
                    val line = JSONObject().put("inputs", JSONArray().put(input))
                    if (!webSocket.send(begin.toString()) || !maySubmit()) {
                        fail(VoiceFailure("ElevenLabs ses oturumu başlatılamadı veya durduruldu."))
                        return
                    }
                    if (!webSocket.send(line.toString())) {
                        fail(VoiceFailure("ElevenLabs ses isteği gönderilemedi."))
                        return
                    }
                    submitted = true
                    sentAt = System.nanoTime()
                    if (!webSocket.send(JSONObject().put("close_socket", true).toString())) {
                        fail(VoiceFailure("ElevenLabs kapanış isteği gönderilemedi."))
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                synchronized(lock) {
                    if (result != null) return
                    try {
                        val pcm = dialogue.receive(text)
                        if (firstAt == null && dialogue.hasAudio) {
                            val first = System.nanoTime()
                            firstAt = first
                            sentAt?.let { transportMetric("metinden ilk PCM", first - it) }
                        }
                        if (pcm != null) {
                            result = Result.success(pcm)
                            done.countDown()
                        }
                    } catch (error: VoiceFailure) {
                        fail(error)
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                fail(VoiceFailure("ElevenLabs beklenmeyen ikili WebSocket mesajı gönderdi."))
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                fail(VoiceFailure("ElevenLabs ses tamamlanmadan bağlantıyı kapattı (WS $code).", closeCode = code))
                webSocket.close(1000, null)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                fail(VoiceFailure(if (response != null) httpIssue("WebSocket bağlantısı", response.code)
                    else "ElevenLabs WebSocket bağlantısı kesildi veya zaman aşımına uğradı.",
                    transportFailure = response == null || response.code in 500..599,
                    category = if (response?.code in setOf(401, 402, 403, 429)) VoiceIssue.PROVIDER_REJECTION else VoiceIssue.OTHER))
            }
        }

        val url = "$endpoint/v1/text-to-dialogue/stream-input?model_id=${request.modelId}&output_format=pcm_16000"
        val socket = client.newWebSocket(Request.Builder().url(url).header("xi-api-key", approved.secret).build(), listener)
        try {
            if (!done.await(18, TimeUnit.SECONDS)) fail(VoiceFailure("ElevenLabs ses tamamlanmadan zaman aşımına uğradı."))
            val pcm = synchronized(lock) { checkNotNull(result).getOrThrow() }
            timing(((firstAt ?: startedAt) - startedAt) / 1_000_000, (System.nanoTime() - startedAt) / 1_000_000)
            socket.close(1000, null)
            return pcm
        } finally {
            // Abort a failed or incomplete handshake. A finalized stream already has a close frame queued.
            if (synchronized(lock) { result?.isSuccess != true }) socket.cancel()
        }
    }

    private fun secret() = key()?.takeIf { it.isNotBlank() } ?: throw VoiceFailure("ElevenLabs API anahtarı kaydedilmemiş.")

    private fun checkAccount(secret: String): Long = parse("Hesap") {
        val account = JSONObject(get("/v1/user", secret, "Hesap")).getJSONObject("subscription")
        if (account.getString("status") != "active") throw VoiceFailure("ElevenLabs aboneliği aktif değil.")
        // The current overage field is authoritative. Older responses can expose a legacy flag too.
        val extension = account.get("max_credit_limit_extension")
        if (extension !is Number || extension.toDouble() != 0.0 || account.optBoolean("allowed_to_extend_character_limit")) {
            throw VoiceFailure("ElevenLabs ek harcaması açık veya sınırı doğrulanamadı. Hesapta kullanım aşımını kapatın.")
        }
        val limit = account.getLong("character_limit")
        val used = account.getLong("character_count")
        if (limit < 0 || used < 0) throw VoiceFailure("ElevenLabs hesap kredileri doğrulanamadı.")
        (limit - used).coerceAtLeast(0)
    }

    private fun metadata(request: VoiceRequest, secret: String, refresh: Boolean): Int = synchronized(metadataLock) {
        if (request.modelId !in models) throw VoiceFailure("Seçilen ElevenLabs modeli tanınmıyor.")
        if (!voiceId.matches(request.voiceId)) throw VoiceFailure("Voice ID biçimi geçersiz.")
        if (request.text.isBlank()) throw VoiceFailure("Seslendirilecek replik boş.")
        if (secret != metadataKey) {
            metadataKey = secret
            catalogue = null
            voices.clear()
        }
        val now = System.nanoTime()
        val known = catalogue?.takeIf { !refresh && it.fresh(now, TimeUnit.MINUTES.toNanos(2)) }?.value
            ?: fetchModels(secret).also { catalogue = Cached(it, System.nanoTime()) }
        val model = known[request.modelId] ?: throw VoiceFailure("Seçilen ElevenLabs modeli bu hesapta listelenmiyor veya Türkçe sesi desteklemiyor.")
        if (!model.rate.isFinite() || model.rate <= 0 || model.rate > 10 || model.maxChars <= 0) {
            throw VoiceFailure("Seçilen ElevenLabs modelinin tarifesi veya metin sınırı doğrulanamadı.")
        }
        if (request.text.length > model.maxChars) throw VoiceFailure("Replik seçilen modelin metin sınırını aşıyor.")
        if (refresh || voices[request.voiceId]?.fresh(now, TimeUnit.SECONDS.toNanos(45)) != true) {
            voices.remove(request.voiceId)
            checkVoice(request.voiceId, secret)
            while (voices.size >= 16) voices.remove(voices.keys.first())
            voices[request.voiceId] = Cached(Unit, System.nanoTime())
        }
        ceil(request.text.toByteArray(Charsets.UTF_8).size * model.rate).toInt()
    }

    private fun fetchModels(secret: String): Map<String, Model> = parse("Model") {
        val rows = JSONArray(get("/v1/models", secret, "Model"))
        buildMap {
            for (index in 0 until rows.length()) {
                val model = rows.getJSONObject(index)
                val id = model.optString("model_id")
                if (id !in models || !model.optBoolean("can_do_text_to_speech")) continue
                val languages = model.optJSONArray("languages") ?: continue
                if ((0 until languages.length()).none { languages.getJSONObject(it).optString("language_id") == "tr" }) continue
                val rate = model.optJSONObject("model_rates")?.optDouble("character_cost_multiplier") ?: Double.NaN
                val max = model.optLong("maximum_text_length_per_request")
                put(id, Model(rate, max))
            }
        }
    }

    private fun checkVoice(id: String, secret: String) = parse("Voice ID") {
        val voice = JSONObject(get("/v1/voices/$id", secret, "Voice ID"))
        if (voice.getString("voice_id") != id) throw VoiceFailure("ElevenLabs farklı bir Voice ID döndürdü.")
        // The documented v2 voice search supports exact voice IDs and excluding custom rates.
        // Sharing.rate is not the account-specific credit multiplier; fiat_rate is optional.
        // Retain the simple known-premade path. Every other category must be independently
        // confirmed by the provider's standard-rate filter, not guessed from missing fields.
        if (voice.optString("category") == "premade" && (!voice.has("sharing") || voice.isNull("sharing"))) return@parse
        val standard = JSONObject(get("/v2/voices?voice_ids=$id&include_custom_rates=false&include_total_count=false", secret, "Ses tarifesi"))
            .getJSONArray("voices")
        if ((0 until standard.length()).any { standard.getJSONObject(it).optString("voice_id") == id }) return@parse
        val all = JSONObject(get("/v2/voices?voice_ids=$id&include_custom_rates=true&include_total_count=false", secret, "Ses tarifesi"))
            .getJSONArray("voices")
        if ((0 until all.length()).any { all.getJSONObject(it).optString("voice_id") == id }) {
            throw VoiceFailure("Bu ses özel tarifeli. Hesaba özel kredi çarpanı doğrulanamadığı için üretim durduruldu.")
        }
        throw VoiceFailure("Ses hesabın My Voices listesinde bulunamadı veya tarife doğrulanamadı. Sesi hesabına ekleyip ücretsiz bağlantı testini yap.")
    }

    private fun <T> parse(stage: String, block: () -> T): T = try {
        block()
    } catch (_: JSONException) {
        throw VoiceFailure("ElevenLabs $stage yanıtında gerekli alanlar bulunamadı.")
    }

    private fun get(path: String, secret: String, stage: String): String = try {
        val message = Request.Builder().url("$endpoint$path").header("xi-api-key", secret).build()
        client.newCall(message).execute().use { reply ->
            if (!reply.isSuccessful) {
                // Only allowlisted provider status codes are displayed; never echo arbitrary response text or credentials.
                val detail = runCatching {
                    val raw = reply.body?.byteStream()?.readUpTo(8192)?.decodeToString().orEmpty()
                    JSONObject(raw).optJSONObject("detail")?.optString("status").orEmpty()
                }.getOrDefault("")
                val reason = when (detail) {
                    "voice_not_found", "invalid_voice_id" -> "Ses bulunamadı; My Voices listesini kontrol edin."
                    "voice_not_in_library", "voice_not_added" -> "Ses önce My Voices listesine eklenmeli."
                    "missing_permissions", "insufficient_permissions" -> "API anahtarının ses okuma iznini kontrol edin."
                    "quota_exceeded", "insufficient_credits" -> "Hesap veya anahtar kredi sınırı."
                    "invalid_request", "validation_error" -> "Sağlayıcı istek parametrelerini kabul etmedi."
                    else -> if (reply.code == 400 && stage == "Voice ID") "My Voices listesini ve Voice ID erişimini kontrol edin." else ""
                }
                throw VoiceFailure(httpIssue(stage, reply.code) + if (reason.isNotEmpty()) " $reason" else "",
                    category = if (reply.code in setOf(401, 402, 403, 429)) VoiceIssue.PROVIDER_REJECTION else VoiceIssue.OTHER)
            }
            val bytes = reply.body?.byteStream()?.readUpTo(MAX_METADATA + 1)
            if (bytes == null || bytes.size > MAX_METADATA) throw VoiceFailure("ElevenLabs $stage yanıt boyutu geçersiz.")
            bytes.decodeToString()
        }
    } catch (_: IOException) {
        throw VoiceFailure("ElevenLabs $stage bağlantısı kurulamadı veya zaman aşımına uğradı.")
    }

    companion object {
        val models = listOf("eleven_v4_turbo", "eleven_v4")
        val voiceId = Regex("[A-Za-z0-9_-]{8,100}")
        private const val MAX_METADATA = 1_048_576

        private fun httpIssue(stage: String, code: Int): String {
            val reason = when (code) {
                401 -> "API anahtarı veya erişim kapsamı reddedildi"
                402 -> "kredi veya abonelik gerekli"
                403 -> "API anahtarının, hesabın veya planın izni yok"
                404 -> "ses veya uç nokta bulunamadı"
                422 -> "model veya istek parametreleri reddedildi"
                429 -> "kota veya istek sınırı aşıldı"
                in 500..599 -> "sağlayıcı hizmet hatası"
                else -> "istek reddedildi"
            }
            return "ElevenLabs $stage: $reason (HTTP $code)."
        }
    }
}

/** The provider emits Base64 PCM and an explicit socket-final marker. A turn marker alone is insufficient. */
internal class DialogueFrames(private val onPcm: (ByteArray) -> Unit = {}) {
    private val pcm = ByteArrayOutputStream()
    val hasAudio get() = pcm.size() > 0

    fun receive(text: String): ByteArray? {
        if (text.length > MAX_MESSAGE) throw VoiceFailure("ElevenLabs WebSocket mesajı çok büyük.")
        val frame = try {
            JSONObject(text)
        } catch (_: JSONException) {
            throw VoiceFailure("ElevenLabs WebSocket JSON mesajı geçersiz.")
        }
        if (frame.has("error")) {
            // Provider messages can echo input or credentials. Display a stable, recognized identifier only.
            val id = frame.optString("error")
            val reason = when (id) {
                "authentication_required", "invalid_api_key", "invalid_api_key_permissions" -> "kimlik doğrulama veya anahtar izni"
                "quota_exceeded", "insufficient_credits" -> "sağlayıcı kredi kotası"
                "payment_required" -> "ödeme gerekli"
                "voice_not_found", "invalid_voice_id" -> "Voice ID erişimi"
                "model_not_found", "invalid_model_id", "unsupported_model" -> "model erişimi"
                "invalid_message", "validation_error", "invalid_request" -> "mesaj biçimi veya parametre"
                "rate_limit_exceeded", "too_many_requests" -> "istek sınırı"
                else -> "sağlayıcı hatası"
            }
            val code = frame.optInt("code", -1).takeIf { it >= 0 }
            throw VoiceFailure("ElevenLabs WebSocket: $reason.", providerId = id.takeIf { reason != "sağlayıcı hatası" },
                jsonCode = code, category = if (reason != "sağlayıcı hatası") VoiceIssue.PROVIDER_REJECTION else VoiceIssue.OTHER)
        }
        if (frame.has("audio") && !frame.isNull("audio")) {
            val encoded = frame.opt("audio") as? String ?: throw VoiceFailure("ElevenLabs ses parçası geçersiz.")
            val chunk = try {
                Base64.getDecoder().decode(encoded)
            } catch (_: IllegalArgumentException) {
                throw VoiceFailure("ElevenLabs ses parçasının Base64 kodu geçersiz.")
            }
            if (chunk.size > VoiceArchive.MAX_BYTES - pcm.size()) throw VoiceFailure("ElevenLabs ses uzunluğu arşiv sınırını aşıyor.")
            pcm.write(chunk)
            if (chunk.isNotEmpty()) onPcm(chunk)
        }
        if (frame.opt("is_final") != true) return null
        if (pcm.size() < 2 || pcm.size() % 2 != 0) throw VoiceFailure("ElevenLabs tamamlanma mesajı geldi fakat PCM ses boş veya eksik.")
        return pcm.toByteArray()
    }

    companion object {
        private const val MAX_MESSAGE = 1_400_000
    }
}
