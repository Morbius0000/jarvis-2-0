// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.service

import com.couchsubs.mobile.core.ProfessionalVoiceProvider
import com.couchsubs.mobile.core.VoiceArchive
import com.couchsubs.mobile.core.VoiceQuote
import com.couchsubs.mobile.core.VoiceRequest
import com.couchsubs.mobile.core.readUpTo
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.math.ceil

internal class ElevenLabsVoice(
    private val key: () -> String?,
    private val timing: (firstAudioMs: Long, completeMs: Long) -> Unit = { _, _ -> },
) : ProfessionalVoiceProvider {
    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    // ProfessionalVoice serializes these calls. A key changed in the UI cannot redirect a reserved request.
    private var verifiedKey: String? = null

    override fun quote(request: VoiceRequest): VoiceQuote? {
        verifiedKey = null
        if (request.modelId !in models || !voiceId.matches(request.voiceId) || request.text.isBlank()) return null
        val secret = key()?.takeIf { it.isNotBlank() } ?: return null
        val account = JSONObject(get("/v1/user", secret)).getJSONObject("subscription")
        if (account.getString("status") != "active" || account.getBoolean("allowed_to_extend_character_limit") ||
            account.getDouble("max_credit_limit_extension") != 0.0 ||
            account.getLong("next_character_count_reset_unix") <= System.currentTimeMillis() / 1000) return null
        val limit = account.getLong("character_limit")
        val used = account.getLong("character_count")
        if (limit <= 0 || used !in 0..limit) return null

        val listed = JSONArray(get("/v1/models", secret))
        val model = (0 until listed.length()).asSequence().map(listed::getJSONObject)
            .firstOrNull { it.optString("model_id") == request.modelId } ?: return null
        val languages = model.getJSONArray("languages")
        if (!model.getBoolean("can_do_text_to_speech") ||
            (0 until languages.length()).none { languages.getJSONObject(it).optString("language_id") == "tr" } ||
            request.text.length > model.getLong("maximum_text_length_per_request")) return null
        val rate = model.getJSONObject("model_rates").getDouble("character_cost_multiplier")
        if (!rate.isFinite() || rate <= 0 || rate > 10) return null

        val voice = JSONObject(get("/v1/voices/${request.voiceId}", secret))
        if (voice.getString("voice_id") != request.voiceId || voice.getString("category") !in safeCategories) return null
        val sharing = voice.optJSONObject("sharing")
        if (voice.has("sharing") && !voice.isNull("sharing") &&
            (sharing == null || sharing.getDouble("fiat_rate") != 0.0 || sharing.getDouble("rate") != 0.0)) return null
        verifiedKey = secret
        return VoiceQuote(ceil(request.text.toByteArray(Charsets.UTF_8).size * rate).toInt(), limit - used)
    }

    override fun synthesize(request: VoiceRequest): ByteArray? {
        val secret = verifiedKey ?: return null
        verifiedKey = null
        val body = JSONObject().put("model_id", request.modelId).put("language_code", "tr")
            .put("inputs", JSONArray().put(JSONObject().put("voice_id", request.voiceId).put("text", request.text)))
        val json = body.toString().toRequestBody("application/json".toMediaType())
        val once = object : RequestBody() {
            override fun contentType() = json.contentType()
            override fun contentLength() = json.contentLength()
            override fun writeTo(sink: BufferedSink) = json.writeTo(sink)
            override fun isOneShot() = true
        }
        val message = request("/v1/text-to-dialogue/stream?output_format=pcm_16000", secret).post(once).build()
        val startedAt = System.nanoTime()
        client.newCall(message).execute().use { reply ->
            val format = reply.header("Content-Type")?.substringBefore(';')?.trim()
            if (!reply.isSuccessful || format !in pcmTypes) return null
            val stream = reply.body?.byteStream() ?: return null
            val first = stream.read()
            if (first < 0) return null
            val firstAt = System.nanoTime()
            val bytes = byteArrayOf(first.toByte()) + stream.readUpTo(VoiceArchive.MAX_BYTES)
            timing((firstAt - startedAt) / 1_000_000, (System.nanoTime() - startedAt) / 1_000_000)
            return bytes
        }
    }

    private fun get(path: String, secret: String): String {
        client.newCall(request(path, secret).build()).execute().use { reply ->
            check(reply.isSuccessful)
            val bytes = checkNotNull(reply.body).byteStream().readUpTo(MAX_METADATA + 1)
            check(bytes.size <= MAX_METADATA)
            return bytes.decodeToString()
        }
    }

    private fun request(path: String, secret: String) =
        Request.Builder().url("https://api.elevenlabs.io$path").header("xi-api-key", secret)

    companion object {
        val models = listOf("eleven_v4_turbo", "eleven_v4")
        val voiceId = Regex("[A-Za-z0-9_-]{8,100}")
        private const val MAX_METADATA = 1_048_576
        private val safeCategories = setOf("premade", "professional")
        private val pcmTypes = setOf("audio/pcm", "audio/x-pcm", "application/octet-stream")
    }
}
