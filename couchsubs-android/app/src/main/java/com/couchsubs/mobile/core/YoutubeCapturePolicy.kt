// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

import java.net.URI
import java.util.Locale
import kotlin.math.roundToInt

internal object YoutubeVideoLink {
    private val videoId = Regex("[A-Za-z0-9_-]{11}")

    /** Launch only canonical HTTPS video links. Strip tracking, playlists and redirect parameters. */
    fun canonical(input: String): String? {
        val uri = runCatching { URI(input.trim()) }.getOrNull() ?: return null
        if (uri.scheme != "https" || uri.rawUserInfo != null || uri.port != -1) return null
        val path = uri.rawPath.orEmpty()
        val id = when (uri.host?.lowercase(Locale.ROOT)) {
            "youtu.be" -> path.removePrefix("/")
            "youtube.com", "www.youtube.com", "m.youtube.com" -> when {
                path == "/watch" -> uri.rawQuery.orEmpty().split('&').singleOrNull { it.startsWith("v=") }?.removePrefix("v=")
                path.startsWith("/shorts/") -> path.removePrefix("/shorts/")
                path.startsWith("/live/") -> path.removePrefix("/live/")
                else -> null
            }
            else -> null
        } ?: return null
        return if (videoId.matches(id)) "https://www.youtube.com/watch?v=$id" else null
    }
}

/** Real RGBA rows can carry alignment padding, especially after an orientation change. */
internal object YoutubeLuma {
    fun copy(pixels: java.nio.ByteBuffer, width: Int, height: Int, rowStride: Int, pixelStride: Int,
             output: ByteArray, left: Int = 0, top: Int = 0): Boolean {
        if (width <= 0 || height <= 0 || left < 0 || top < 0 ||
            pixelStride < 4 || width.toLong() * height > output.size) return false
        val rowBytes = (left.toLong() + width - 1) * pixelStride + 3
        val base = pixels.position() + top.toLong() * rowStride
        if (rowStride < rowBytes || base + (height - 1L) * rowStride + rowBytes > pixels.limit()) return false
        for (row in 0 until height) {
            var at = (base + row.toLong() * rowStride + left.toLong() * pixelStride).toInt()
            for (column in 0 until width) {
                val r = pixels.get(at).toInt() and 255
                val g = pixels.get(at + 1).toInt() and 255
                val b = pixels.get(at + 2).toInt() and 255
                output[row * width + column] = ((77 * r + 150 * g + 29 * b) shr 8).toByte()
                at += pixelStride
            }
        }
        return true
    }
}

internal object YoutubeCaptureSize {
    fun fit(width: Int, height: Int): Pair<Int, Int> {
        require(width > 0 && height > 0)
        val scale = minOf(1.0, 1920.0 / maxOf(width, height))
        return ((width * scale).roundToInt() and -2).coerceAtLeast(2) to
            ((height * scale).roundToInt() and -2).coerceAtLeast(2)
    }
}

internal class YoutubeSubtitleGate {
    // Android ICU rejects the JVM-only (?U) flag. Use an explicit Unicode word boundary.
    private val blocked = Regex(
        """^(?:ads?|advertisement|reklam|sponsored|sponsorlu|skip (?:ads?|trial)|reklamı atla|visit advertiser|siteyi ziyaret et|video will play after|video reklamdan sonra|playback speed|oynatma hızı|autoplay|otomatik oynat|closed captions|altyazılar|more videos|diğer videolar|like and subscribe|beğen ve abone ol|next video|sonraki video|quality|kalite|settings|ayarlar|full screen|tam ekran)(?![\p{L}\p{M}\p{Nl}\p{Nd}\p{Pc}\u200C\u200D])""",
        RegexOption.IGNORE_CASE,
    )
    private val timer = Regex("""^\s*\d{1,2}:\d{2}(?::\d{2})?(?:\s*/\s*\d{1,2}:\d{2}(?::\d{2})?)?\s*$""")
    private val seek = Regex("""^(?:[+−-]\s*)?\d{1,3}\s+(?:seconds?|saniye)$""", RegexOption.IGNORE_CASE)
    private val controls = setOf("pause", "play", "duraklat", "oynat", "seek forward", "seek backward", "ileri sar", "geri sar")
    private var waitingForPlayer = false
    private var clearSince: Long? = null
    private var lastVisible = ""
    private var beforeInterruption = ""

    private var lastEmptyAt: Long? = null

    fun observeSource(reading: Reading, at: Long) {
        if (!Alpha20.distinguishEmpty || waitingForPlayer) return
        if (reading.lines.isNotEmpty()) {
            lastEmptyAt = null
            return
        }
        val previous = lastEmptyAt
        if (previous != null && at > previous) {
            beforeInterruption = ""
            lastVisible = ""
        }
        lastEmptyAt = at
    }

    fun interrupt() {
        lastEmptyAt = null
        if (lastVisible.isNotEmpty()) beforeInterruption = lastVisible
    }

    enum class PlayerFrame { CAPTIONS, HOLD, INTERRUPT }

    fun playerFrame(reading: Reading, capturedAt: Long): PlayerFrame {
        if (isPlayerChrome(reading)) {
            val first = !waitingForPlayer
            waitingForPlayer = true
            clearSince = null
            return if (first) PlayerFrame.INTERRUPT else PlayerFrame.HOLD
        }
        if (!waitingForPlayer) return PlayerFrame.CAPTIONS
        val since = clearSince ?: capturedAt.also { clearSince = it }
        if (capturedAt - since < 350L) return PlayerFrame.HOLD
        waitingForPlayer = false
        clearSince = null
        return PlayerFrame.CAPTIONS
    }

    fun isPlayerChrome(reading: Reading): Boolean = reading.lines.any { line ->
        val text = line.text.trim()
        blocked.containsMatchIn(text) || timer.matches(text) || seek.matches(text) ||
            text.lowercase(Locale.ROOT) in controls
    }

    fun filter(reading: Reading, area: TextBox, maxLines: Int = 3,
               knownLocalCue: ((Reading) -> Boolean)? = null): Reading {
        // A tight, user-selected crop is not necessarily in the global lower-center strip.
        // Relax only for known local cues. Ads/player controls still interrupt before routing.
        val useSelectedCrop = knownLocalCue != null && !isPlayerChrome(reading) &&
            reading.lines.size in 1..maxLines &&
            reading.lines.all { row -> row.box?.let { b ->
                b.left >= 0.0 && b.right <= 1.0 && b.top >= 0.0 && b.bottom <= 1.0 &&
                    b.left < b.right && b.top < b.bottom && row.text.any(Char::isLetter)
            } == true } && knownLocalCue(reading)
        val lines = if (useSelectedCrop) reading.lines else reading.lines.filter { line ->
            val box = line.box?.placedIn(area) ?: return@filter false
            val center = (box.left + box.right) / 2
            line.text.any(Char::isLetter) && center in 0.22..0.78 &&
                box.top >= .45 && box.bottom <= .98 && box.bottom - box.top in 0.014..0.12
        }
        if (lines.size !in 1..maxLines) return Reading(emptyList())
        val key = TextMatch.normalize(lines.joinToString(" ") { it.text })
        lastVisible = key
        if (beforeInterruption.isNotEmpty() && TextMatch.isSameSubtitle(key, beforeInterruption))
            return Reading(emptyList())
        beforeInterruption = ""
        return Reading(lines)
    }
}
