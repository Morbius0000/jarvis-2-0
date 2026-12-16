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
class VoiceArchive(private val directory: File) {
    fun read(request: VoiceRequest): ByteArray? = read(File(directory, "${request.archiveId}.wav"))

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

interface ProfessionalVoiceProvider {
    fun quote(request: VoiceRequest): VoiceQuote?
    fun synthesize(request: VoiceRequest): ByteArray?
}

/** A durable pending marker blocks new paid requests after an ambiguous result or process restart. */
class ProfessionalVoice(
    private val archive: VoiceArchive,
    private val provider: ProfessionalVoiceProvider,
    private val pending: () -> Boolean,
    private val writePending: (Boolean) -> Boolean,
) {
    data class State(val enabled: Boolean, val limit: Int, val reserved: Int, val uncertain: Boolean) {
        val remaining get() = if (uncertain) 0 else limit - reserved
    }

    private val lock = Any()
    private var enabled = false
    private var limit = 0
    private var reserved = 0
    private var generation = 0
    private var busy = false

    fun enable(creditLimit: Int): Boolean = synchronized(lock) {
        if (creditLimit !in 1..100_000 || busy || enabled || pending()) return false
        limit = creditLimit
        reserved = 0
        enabled = true
        generation++
        true
    }

    fun stop() = synchronized(lock) {
        enabled = false
        generation++
    }

    fun state(): State = synchronized(lock) { State(enabled, limit, reserved, pending() && !busy) }

    fun audio(request: VoiceRequest, stillNeeded: () -> Boolean = { true }): ByteArray? {
        archive.read(request)?.let { return it }
        val ticket = synchronized(lock) {
            if (!enabled || reserved >= limit || busy || pending() || !stillNeeded()) return null
            busy = true
            generation
        }
        try {
            archive.read(request)?.let { return it }
            val quote = runCatching { provider.quote(request) }.getOrNull() ?: return null
            val allowed = synchronized(lock) {
                if (ticket != generation || !enabled || !stillNeeded() || quote.credits <= 0 ||
                    quote.credits > limit - reserved || quote.credits > quote.accountRemaining) false
                else if (!writePending(true)) false
                else {
                    reserved += quote.credits
                    true
                }
            }
            if (!allowed) return null
            val wav = runCatching { provider.synthesize(request) }.getOrNull()?.let(VoiceArchive::fromPcm) ?: return null
            if (!archive.save(request, wav)) return null
            synchronized(lock) { writePending(false) }
            return wav
        } finally {
            synchronized(lock) {
                busy = false
                if (pending()) enabled = false
            }
        }
    }
}
