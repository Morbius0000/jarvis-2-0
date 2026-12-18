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

/** The external player owns playback. A missing or ambiguous session is treated as paused. */
internal class YoutubePlaybackGate {
    data class Playback(val identity: Any, val positionMs: Long, val updatedAtMs: Long, val speed: Float, val playing: Boolean)
    data class Decision(val deliver: Boolean, val flush: Boolean)
    private var previous: Playback? = null
    private var readyAt = Long.MAX_VALUE

    fun update(current: Playback?, now: Long): Decision {
        val active = current?.takeIf { it.playing && it.speed.isFinite() && it.speed > 0f && it.positionMs >= 0L }
        val old = previous
        previous = active
        if (active == null) {
            readyAt = Long.MAX_VALUE
            return Decision(deliver = false, flush = old != null)
        }
        val jumped = old != null && (old.identity != active.identity ||
            active.updatedAtMs > old.updatedAtMs &&
            abs(active.positionMs - (old.positionMs + (active.updatedAtMs - old.updatedAtMs) * old.speed)) > 1100)
        if (old == null || jumped) readyAt = now + 550
        return Decision(now >= readyAt, flush = jumped)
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
    private val blocked = Regex(
        """(?U)^(?:ads?\b|advertisement\b|reklam\b|sponsored\b|sponsorlu\b|skip (?:ads?|trial)\b|reklamı atla\b|visit advertiser\b|siteyi ziyaret et\b|video will play after|video reklamdan sonra|playback speed|oynatma hızı|autoplay|otomatik oynat|closed captions|altyazılar|more videos|diğer videolar|like and subscribe|beğen ve abone ol|next video|sonraki video|quality|kalite|settings|ayarlar|full screen|tam ekran)\b""",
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

    fun filter(reading: Reading, area: TextBox): Reading {
        val lines = reading.lines.filter { line ->
            val box = line.box?.placedIn(area) ?: return@filter false
            val center = (box.left + box.right) / 2
            line.text.any(Char::isLetter) && center in 0.22..0.78 &&
                box.top >= .45 && box.bottom <= .98 && box.bottom - box.top in 0.014..0.12
        }
        if (lines.size !in 1..3) return Reading(emptyList())
        val key = TextMatch.normalize(lines.joinToString(" ") { it.text })
        lastVisible = key
        if (beforeInterruption.isNotEmpty() && TextMatch.isSameSubtitle(key, beforeInterruption))
            return Reading(emptyList())
        beforeInterruption = ""
        return Reading(lines)
    }
}
