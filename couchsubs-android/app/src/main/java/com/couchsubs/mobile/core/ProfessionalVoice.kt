// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale
import org.json.JSONObject
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

data class VoiceRequest(val text: String, val voiceId: String, val modelId: String) {
    val archiveId: String
        get() {
            val digest = MessageDigest.getInstance("SHA-256")
            for (part in listOf("elevenlabs:tr:pcm_16000:provider-defaults:v1", voiceId, modelId, text)) {
                val bytes = part.toByteArray(Charsets.UTF_8)
                digest.update(ByteBuffer.allocate(4).putInt(bytes.size).array())
                digest.update(bytes)
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
}

object ProfessionalVoiceProfiles {
    fun request(line: SpokenLine, model: String, profilesJson: String, assignmentsJson: String): VoiceRequest? {
        val profiles = runCatching { JSONObject(profilesJson) }.getOrNull() ?: return null
        val assignments = runCatching { JSONObject(assignmentsJson) }.getOrNull() ?: return null
        val speaker = line.speaker?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val id = profiles.optString(assignments.optString(speaker)).ifBlank {
            profiles.optString(assignments.optString(""))
        }.takeIf { it.isNotBlank() } ?: return null
        return VoiceRequest(line.turkish, id, model)
    }
}

/** Archive format v1 is canonical mono 16-bit PCM, 16 kHz. */
class VoiceArchive(private val directory: File, private val lookupNanos: (Long) -> Unit = {}) {
    fun read(request: VoiceRequest): ByteArray? {
        val started = System.nanoTime()
        try {
            return read(File(directory, "${request.archiveId}.wav"))
        } finally {
            lookupNanos(System.nanoTime() - started)
        }
    }

    fun save(request: VoiceRequest, wav: ByteArray) = save("${request.archiveId}.wav", wav)

    fun exportTo(output: OutputStream) {
        ZipOutputStream(output).use { zip ->
            for (file in directory.listFiles().orEmpty().sortedBy { it.name }) {
                if (!NAME.matches(file.name)) continue
                val wav = read(file) ?: continue
                zip.putNextEntry(ZipEntry(file.name))
                zip.write(wav)
                zip.closeEntry()
            }
        }
    }

    fun importFrom(input: InputStream): Int {
        var count = 0
        var total = 0L
        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                require(count < 10_000 && !entry.isDirectory && NAME.matches(entry.name))
                val wav = zip.readUpTo(MAX_BYTES + HEADER + 1)
                total += wav.size
                require(total <= 512L * 1024 * 1024 && valid(wav))
                check(save(entry.name, wav))
                zip.closeEntry()
                count++
            }
        }
        return count
    }

    private fun read(file: File): ByteArray? = runCatching {
        file.inputStream().use { it.readUpTo(MAX_BYTES + HEADER + 1) }.takeIf(::valid)
    }.getOrNull()

    @Synchronized
    private fun save(name: String, wav: ByteArray): Boolean {
        if (!valid(wav)) return false
        val target = File(directory, name)
        if (read(target) != null) return true
        return runCatching {
            directory.mkdirs()
            val temp = File.createTempFile("voice-", ".part", directory)
            try {
                temp.outputStream().use { it.write(wav); it.fd.sync() }
                temp.renameTo(target)
            } finally {
                temp.delete()
            }
        }.getOrDefault(false)
    }

    companion object {
        const val RATE = 16_000
        const val MAX_BYTES = RATE * 2 * 30
        private const val HEADER = 44
        private val NAME = Regex("[a-f0-9]{64}\\.wav")

        fun fromPcm(pcm: ByteArray): ByteArray? {
            if (pcm.size !in 2..MAX_BYTES || pcm.size % 2 != 0) return null
            return ByteBuffer.allocate(HEADER + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".toByteArray()).putInt(36 + pcm.size)
                .put("WAVEfmt ".toByteArray()).putInt(16)
                .putShort(1).putShort(1).putInt(RATE).putInt(RATE * 2)
                .putShort(2).putShort(16)
                .put("data".toByteArray()).putInt(pcm.size).put(pcm).array()
        }

        fun durationMs(wav: ByteArray): Int? =
            if (valid(wav)) ((wav.size - HEADER) * 1000L / (RATE * 2)).toInt().coerceAtLeast(1) else null

        private fun valid(wav: ByteArray): Boolean {
            val size = wav.size - HEADER
            if (size !in 2..MAX_BYTES || size % 2 != 0) return false
            val expected = fromPcm(ByteArray(2))!!
            val header = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
            return header.getInt(4) == wav.size - 8 && header.getInt(40) == size &&
                (0 until HEADER).all { i -> i in 4..7 || i in 40..43 || wav[i] == expected[i] }
        }
    }
}

internal fun InputStream.readUpTo(limit: Int): ByteArray {
    val result = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (result.size() < limit) {
        val count = read(buffer, 0, minOf(buffer.size, limit - result.size()))
        if (count < 0) break
        if (count > 0) result.write(buffer, 0, count)
    }
    return result.toByteArray()
}

data class VoiceQuote(val credits: Int, val accountRemaining: Long)

enum class VoiceIssue { LOCAL_LIMIT, PROVIDER_REJECTION, UNCERTAIN_SUBMISSION, ARCHIVE, BLOCKED, PLAYBACK, BEHIND_CEILING, OTHER }

class VoiceFailure(
    val userMessage: String,
    val beforeText: Boolean = false,
    val transportFailure: Boolean = false,
    val providerId: String? = null,
    val jsonCode: Int? = null,
    val closeCode: Int? = null,
    val category: VoiceIssue = VoiceIssue.OTHER,
) : Exception(userMessage) {
    fun atSubmission(submitted: Boolean) =
        VoiceFailure(userMessage, !submitted, transportFailure, providerId, jsonCode, closeCode, category)
}

interface ProfessionalVoiceProvider {
    fun quote(request: VoiceRequest): VoiceQuote?
    fun quote(request: VoiceRequest, live: Boolean): VoiceQuote? = quote(request)
    fun beginLiveSession() {}
    fun endLiveSession() {}
    fun synthesize(request: VoiceRequest): ByteArray?
    fun synthesize(request: VoiceRequest, stillNeeded: () -> Boolean): ByteArray? =
        if (stillNeeded()) synthesize(request) else throw VoiceFailure("Ses isteği durduruldu.", beforeText = true)
    /** Chunks are for playback only; the returned, finalized PCM is still required for archiving. */
    fun synthesizeStreaming(request: VoiceRequest, stillNeeded: () -> Boolean, onPcm: (ByteArray) -> Unit): ByteArray? =
        synthesize(request, stillNeeded)?.also { onPcm(it) }

    fun synthesizeStreaming(request: VoiceRequest, stillNeeded: () -> Boolean, maySubmit: () -> Boolean,
                            onPcm: (ByteArray) -> Unit): ByteArray? {
        if (!maySubmit()) throw VoiceFailure("Replik gönderim süresini aştı.", beforeText = true)
        return synthesizeStreaming(request, stillNeeded, onPcm)
    }
}

/** A durable pending marker blocks new paid requests after an ambiguous result or process restart. */
class ProfessionalVoice(
    private val archive: VoiceArchive,
    private val provider: ProfessionalVoiceProvider,
    private val pending: () -> Boolean,
    private val writePending: (Boolean) -> Boolean,
    private val onIssue: (VoiceIssue) -> Unit = {},
    private val wasFinalizedWithoutArchive: (VoiceRequest) -> Boolean = { false },
    private val rememberFinalizedWithoutArchive: (VoiceRequest) -> Boolean = { false },
) {
    data class State(val enabled: Boolean, val limit: Int, val reserved: Int, val uncertain: Boolean, val issue: String?) {
        val remaining get() = if (uncertain) 0 else limit - reserved
    }

    private val lock = Any()
    private var enabled = false
    private var limit = 0
    private var reserved = 0
    private var generation = 0
    private var busy = false
    private var issue: String? = null

    fun report(message: String?) = synchronized(lock) { if (!pending() || issue == null) issue = message }

    fun enable(creditLimit: Int): Boolean = synchronized(lock) {
        if (creditLimit !in 1..100_000 || busy || enabled || pending()) return false
        limit = creditLimit
        reserved = 0
        enabled = true
        issue = null
        generation++
        provider.beginLiveSession()
        true
    }

    fun stop(reason: String = "Ücretli oturum kullanıcı veya ayar değişikliğiyle durduruldu.") = synchronized(lock) {
        if (enabled && !pending()) issue = reason
        enabled = false
        generation++
        provider.endLiveSession()
    }

    fun state(): State = synchronized(lock) { State(enabled, limit, reserved, pending() && !busy, issue) }

    /** Explicit acknowledgement only, after a successful metadata-only check.
     * A recovery never submits audio, refunds credits, or starts a paid session. */
    fun recoverAfterReview(verify: () -> Unit): Boolean {
        val ticket = synchronized(lock) {
            if (busy || enabled || !pending()) return false
            busy = true
            generation
        }
        try {
            verify()
            return synchronized(lock) {
                if (ticket != generation || enabled || !pending()) return@synchronized false
                if (!writePending(false)) {
                    issue = "Güvenlik kaydı kaldırılamadı."
                    return@synchronized false
                }
                limit = 0
                reserved = 0
                issue = null
                true
            }
        } catch (error: VoiceFailure) {
            report(error.userMessage)
            return false
        } catch (_: Exception) {
            report("Hesap doğrulanamadı; güvenlik kilidi korundu.")
            return false
        } finally {
            synchronized(lock) { busy = false }
        }
    }

    fun audio(request: VoiceRequest, stillNeeded: () -> Boolean = { true }, maySubmit: () -> Boolean = { true }): ByteArray? =
        render(request, previewLimit = null, stillNeeded, null, maySubmit)

    /** Cache hits return the WAV without invoking onPcm or making a provider request. */
    fun streamAudio(request: VoiceRequest, onPcm: (ByteArray) -> Unit, stillNeeded: () -> Boolean = { true },
                    maySubmit: () -> Boolean = { true }): ByteArray? =
        render(request, previewLimit = null, stillNeeded, onPcm, maySubmit)

    /** A preview authorizes this one request and cannot open a live session. */
    fun preview(request: VoiceRequest, creditLimit: Int, stillNeeded: () -> Boolean): ByteArray? =
        render(request, creditLimit, stillNeeded, null, { true })

    private fun render(request: VoiceRequest, previewLimit: Int?, stillNeeded: () -> Boolean, onPcm: ((ByteArray) -> Unit)?, maySubmit: () -> Boolean): ByteArray? {
        archive.read(request)?.let { return it }
        val ticket = synchronized(lock) {
            if (!stillNeeded() || busy) return null
            issue = when {
                wasFinalizedWithoutArchive(request) -> {
                    onIssue(VoiceIssue.BLOCKED)
                    issue ?: "Bu replik tamamlandı fakat WAV arşivine yazılamadı."
                }
                pending() -> {
                    onIssue(VoiceIssue.BLOCKED)
                    issue ?: "Önceki ses isteğinin harcama durumu belirsiz."
                }
                previewLimit != null && enabled -> "Önce canlı seslendirme oturumunu durdurun."
                previewLimit != null && previewLimit !in 1..100_000 -> "Deneme için geçerli bir kredi üst sınırı girin."
                previewLimit == null && !enabled -> "Canlı seslendirme kapalı. Arşivde bu replik bulunamadı."
                previewLimit == null && reserved >= limit -> {
                    onIssue(VoiceIssue.LOCAL_LIMIT)
                    "Oturum kredi sınırı doldu."
                }
                else -> null
            }
            if (issue != null) return null
            busy = true
            generation
        }

        fun authorized() = synchronized(lock) {
            ticket == generation && (previewLimit != null || enabled) && stillNeeded()
        }

        try {
            archive.read(request)?.let { return it }
            val quote = provider.quote(request, live = previewLimit == null) ?: throw VoiceFailure("ElevenLabs kredi tahmini oluşturulamadı.")
            synchronized(lock) {
                if (!authorized()) return null
                if (!maySubmit()) throw VoiceFailure("Replik kredi ayrılmadan önce güncelliğini yitirdi.", beforeText = true)
                val available = previewLimit ?: (limit - reserved)
                if (quote.credits <= 0) throw VoiceFailure("ElevenLabs kredi tahmini geçersiz.")
                if (quote.credits > quote.accountRemaining) {
                    throw VoiceFailure("ElevenLabs hesap kredisi yetersiz: ${quote.accountRemaining} kaldı, ${quote.credits} gerekiyor.")
                }
                if (quote.credits > available) {
                    throw VoiceFailure("Oturum kredi sınırı yetersiz: $available kaldı, ${quote.credits} gerekiyor.", category = VoiceIssue.LOCAL_LIMIT)
                }
                if (!writePending(true)) throw VoiceFailure("Kredi rezervasyonu kaydedilemedi.")
                if (previewLimit != null) {
                    limit = previewLimit
                    reserved = 0
                }
                reserved += quote.credits
            }

            val pcm = try {
                provider.synthesizeStreaming(request, ::authorized, maySubmit, onPcm ?: {})
            } catch (error: VoiceFailure) {
                if (error.beforeText) synchronized(lock) {
                    if (writePending(false)) reserved -= quote.credits
                }
                throw error
            }
            val wav = pcm?.let(VoiceArchive::fromPcm) ?: throw VoiceFailure("ElevenLabs tamamlanmış PCM ses döndürmedi.")
            if (!archive.save(request, wav)) {
                // Playback can finish. Retain the durable guard against paying for an unarchived line again.
                onIssue(VoiceIssue.ARCHIVE)
                synchronized(lock) {
                    val recorded = runCatching { rememberFinalizedWithoutArchive(request) }.getOrDefault(false)
                    issue = if (recorded && writePending(false)) {
                        "Ses tamamlandı fakat WAV arşivine yazılamadı. Bu replik tekrar ücretlendirilmez."
                    } else {
                        "Ses tamamlandı fakat WAV arşivine yazılamadı. Yeni ücretli istekler incelemeye kadar durduruldu."
                    }
                }
                return wav
            }
            synchronized(lock) {
                if (!writePending(false)) issue = "Ses kaydedildi fakat kredi rezervasyonu kapatılamadı."
            }
            return wav
        } catch (error: VoiceFailure) {
            synchronized(lock) {
                val reason = if (pending() && error.category == VoiceIssue.OTHER)
                    VoiceIssue.UNCERTAIN_SUBMISSION else error.category
                onIssue(reason)
                issue = error.userMessage
                if (reason == VoiceIssue.PROVIDER_REJECTION && enabled) {
                    enabled = false
                    provider.endLiveSession()
                }
            }
            return null
        } catch (_: Exception) {
            report("ElevenLabs isteği beklenmedik bir hatayla durdu.")
            return null
        } finally {
            synchronized(lock) {
                busy = false
                if (pending()) {
                    enabled = false
                    provider.endLiveSession()
                }
            }
        }
    }
}
