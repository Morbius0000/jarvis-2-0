// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

import java.net.URI
import java.util.Locale
import kotlin.math.abs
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

/** Playback state adds pause and seek detection to an already authorized screen capture. */
internal class YoutubePlaybackGate {
    data class Playback(val identity: Any, val positionMs: Long, val updatedAtMs: Long, val speed: Float, val playing: Boolean)
    data class Decision(val deliver: Boolean, val flush: Boolean)
    private var previous: Playback? = null
    private var readyAt: Long? = null
    private var paused = false

    fun reset() {
        previous = null
        readyAt = null
        paused = false
    }

    fun update(current: Playback?, now: Long): Decision {
        if (current?.playing == false) {
            val flush = !paused && readyAt != null
            reset()
            paused = true
            return Decision(deliver = false, flush = flush)
        }
        // Do not undo a confirmed pause just because the paused player hid its session.
        if (current == null && paused) return Decision(deliver = false, flush = false)
        paused = false
        val old = previous
        val jumped = old != null && current != null && (old.identity != current.identity ||
            old.positionMs >= 0 && current.positionMs >= 0 && old.speed.isFinite() && old.speed > 0 &&
            current.updatedAtMs > old.updatedAtMs &&
            abs(current.positionMs - (old.positionMs + (current.updatedAtMs - old.updatedAtMs) * old.speed.toDouble())) > 1100)
        if (current != null) previous = current
        val deadline = if (jumped) now + 550 else readyAt ?: (now + 550)
        readyAt = deadline
        return Decision(now >= deadline, flush = jumped)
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
    private val timestamp = Regex("""\b\d{1,2}:\d{2}(?::\d{2})?\b""")
    private var lastVisible = ""
    private var beforeInterruption = ""

    fun interrupt() {
        if (lastVisible.isNotEmpty()) beforeInterruption = lastVisible
    }

    fun isPlayerChrome(reading: Reading, videoTitle: String? = null): Boolean {
        val title = videoTitle?.let(TextMatch::normalize).orEmpty()
        fun isTitle(text: String) = title.length >= 8 && TextMatch.normalize(text) == title
        return isTitle(reading.text) || reading.lines.any { line ->
            val text = line.text.trim()
            blocked.containsMatchIn(text) || timestamp.containsMatchIn(text) || isTitle(text)
        }
    }

    fun filter(reading: Reading, area: TextBox, maxLines: Int = 3): Reading {
        val lines = reading.lines.filter { line ->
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
