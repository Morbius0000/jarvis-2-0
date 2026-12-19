// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.service

import com.couchsubs.mobile.core.VoiceFailure
import com.couchsubs.mobile.core.VoiceIssue
import com.couchsubs.mobile.core.VoiceRequest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject

/**
 * Experimental v4 Turbo TTD transport. One context per utterance; explicit
 * close_context + context-scoped is_final, never a turn marker. Reuses the
 * socket for successive utterances, but deliberately does not multiplex paid
 * work until the reservation ledger and real provider behavior are verified.
 */
internal class MultiDialogueSocket(
    client: OkHttpClient, endpoint: String, private val secret: String, private val model: String,
    private val transportMetric: (String, Long) -> Unit = { _, _ -> },
) {
    private val lock = Any()
    private val ready = CountDownLatch(1)
    private var closed = false
    private var opened = false
    private var failureMessage: VoiceFailure? = null
    private val socketStartedAt = System.nanoTime()
    private var lastUsed = socketStartedAt
    private var active: Job? = null

    private class Job(onPcm: (ByteArray) -> Unit) {
        val id = UUID.randomUUID().toString()
        val frames = DialogueFrames(onPcm)
        val done = CountDownLatch(1)
        var submitted = false
        var firstAt: Long? = null
        var sentAt: Long? = null
        var result: Result<ByteArray>? = null
    }

    private fun finishError(message: String) = finishError(VoiceFailure(message))

    private fun finishError(error: VoiceFailure) {
        if (failureMessage == null) failureMessage = error
        closed = true
        ready.countDown()
        active?.let { job ->
            if (job.result == null) {
                job.result = Result.failure(error.atSubmission(job.submitted))
                job.done.countDown()
            }
        }
    }

    private val socket = client.newWebSocket(
        Request.Builder().url("$endpoint/v1/text-to-dialogue/multi-stream-input?model_id=$model&output_format=pcm_16000")
            .header("xi-api-key", secret).build(),
        object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) = synchronized(lock) {
                if (closed) webSocket.cancel() else {
                    opened = true
                    transportMetric("WebSocket kalıcı açılış", System.nanoTime() - socketStartedAt)
                }
                ready.countDown()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                synchronized(lock) {
                    if (closed) return
                    val job = active
                    try {
                        val frame = JSONObject(text)
                        if (frame.has("error")) {
                            // Reuse the sanitizing parser rather than logging provider payloads.
                            DialogueFrames().receive(text)
                            throw VoiceFailure("ElevenLabs Multi-Context sağlayıcı hatası.")
                        }
                        if (job == null || job.result != null || frame.optString("context_id") != job.id) {
                            throw VoiceFailure("ElevenLabs Multi-Context ses kimliği eşleşmedi.")
                        }
                        val pcm = job.frames.receive(text)
                        if (job.firstAt == null && job.frames.hasAudio) {
                            val first = System.nanoTime()
                            job.firstAt = first
                            job.sentAt?.let { transportMetric("metinden ilk PCM", first - it) }
                        }
                        if (pcm != null) {
                            job.result = Result.success(pcm)
                            job.done.countDown()
                        }
                    } catch (error: Exception) {
                        finishError(error as? VoiceFailure ?: VoiceFailure("ElevenLabs Multi-Context mesajı geçersiz."))
                        webSocket.cancel()
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = synchronized(lock) {
                finishError("ElevenLabs Multi-Context beklenmeyen ikili mesaj.")
                webSocket.cancel()
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = synchronized(lock) {
                finishError(VoiceFailure("ElevenLabs Multi-Context bağlantısı kapandı (WS $code).", closeCode = code))
                webSocket.close(1000, null)
                Unit
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = synchronized(lock) {
                finishError(VoiceFailure("ElevenLabs Multi-Context bağlantı hatası" +
                    (response?.code?.let { " (HTTP $it)." } ?: "."),
                    transportFailure = response == null || response.code in 500..599,
                    category = if (response?.code in setOf(401, 402, 403, 429)) VoiceIssue.PROVIDER_REJECTION else VoiceIssue.OTHER))
            }
        })

    fun matches(key: String, modelId: String): Boolean = synchronized(lock) {
        !closed && active == null && secret == key && model == modelId &&
            System.nanoTime() - lastUsed in 0 until IDLE_NS
    }

    fun dispose() = synchronized(lock) {
        finishError("ElevenLabs Multi-Context oturumu kapatıldı.")
        socket.cancel()
    }

    fun disposeIfIdle(): Unit = synchronized(lock) {
        if (active == null && System.nanoTime() - lastUsed >= IDLE_NS) {
            finishError("ElevenLabs Multi-Context boşta kapatıldı.")
            socket.close(1000, null)
        }
        Unit
    }

    fun disposeIfInactive(): Unit = synchronized(lock) {
        if (active == null) {
            finishError("ElevenLabs Multi-Context oturumu durduruldu.")
            socket.close(1000, null)
        }
        Unit
    }

    fun render(
        request: VoiceRequest, stillNeeded: () -> Boolean, maySubmit: () -> Boolean, onPcm: (ByteArray) -> Unit,
        timing: (Long, Long) -> Unit,
    ): ByteArray {
        val started = System.nanoTime()
        val job = Job { chunk -> if (stillNeeded()) runCatching { onPcm(chunk) } }
        if (!ready.await(8, TimeUnit.SECONDS)) {
            dispose()
            throw VoiceFailure("ElevenLabs Multi-Context bağlantı zaman aşımı.", beforeText = true, transportFailure = true)
        }
        transportMetric("WebSocket kalıcı hazır olma beklemesi", System.nanoTime() - started)
        synchronized(lock) {
            if (closed || !opened || active != null || !stillNeeded()) {
                throw (failureMessage ?: VoiceFailure("ElevenLabs Multi-Context bağlantısı hazır değil; ücretli metin gönderilmedi.")).atSubmission(false)
            }
            active = job
            fun send(frame: JSONObject) = socket.send(frame.put("context_id", job.id).toString())
            if (!send(JSONObject().put("voices", JSONArray().put(request.voiceId))) || !maySubmit()) {
                finishError("ElevenLabs Multi-Context başlangıcı durduruldu.")
                socket.cancel()
            } else {
                val input = JSONObject().put("voice_id", request.voiceId).put("text", request.text)
                if (!send(JSONObject().put("inputs", JSONArray().put(input)))) {
                    finishError("ElevenLabs Multi-Context metin gönderilemedi.")
                    socket.cancel()
                } else {
                    job.submitted = true
                    job.sentAt = System.nanoTime()
                    if (!send(JSONObject().put("close_context", true))) {
                        finishError("ElevenLabs Multi-Context kapanış isteği gönderilemedi.")
                        socket.cancel()
                    }
                }
            }
        }
        try {
            if (!job.done.await(18, TimeUnit.SECONDS)) dispose()
            val pcm = synchronized(lock) { checkNotNull(job.result).getOrThrow() }
            timing(((job.firstAt ?: started) - started) / 1_000_000, (System.nanoTime() - started) / 1_000_000)
            return pcm
        } finally {
            synchronized(lock) {
                if (active === job) active = null
                lastUsed = System.nanoTime()
                if (job.result?.isSuccess != true) {
                    closed = true
                    socket.cancel()
                }
            }
        }
    }

    companion object {
        private const val IDLE_NS = 12_000_000_000L
    }
}
