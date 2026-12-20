// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

/** Capture never waits for a paid request. Old unsubmitted work expires before spending. */
object LiveDubbingPolicy {
    const val PREPARATION_CAPACITY = 24
    const val PLAYBACK_CAPACITY = 3
    const val MAX_UNSUBMITTED_AGE_MS = 20_000L
    const val MAX_PLAYBACK_AGE_MS = 25_000L

    fun expired(ageMs: Long): Boolean = ageMs >= MAX_UNSUBMITTED_AGE_MS

    /** Pitch-preserving playback rate; not a change to the provider request or WAV identity. */
    fun speed(basePercent: Int, adaptive: Boolean, pending: Int, ageMs: Long,
              pendingSpeechMs: Long = -1L): Float {
        val base = basePercent.coerceIn(100, 115)
        if (!adaptive) return base / 100f
        val target = if (pendingSpeechMs >= 0) when {
            pendingSpeechMs >= 7000 || ageMs >= 8000 -> 125
            pendingSpeechMs >= 4500 || ageMs >= 5000 -> 120
            pendingSpeechMs >= 2500 || ageMs >= 3000 -> 115
            pendingSpeechMs >= 700 || pending >= 1 -> 110
            else -> base
        } else when {
            pending >= 5 || ageMs >= 10_000 -> 125
            pending >= 3 || ageMs >= 6_000 -> 120
            pending >= 2 || ageMs >= 4_000 -> 115
            pending >= 1 -> 110
            else -> base
        }
        return maxOf(base, target) / 100f
    }

    fun timedSpeed(basePercent: Int, ceilingPercent: Int, adaptive: Boolean, cadenceMs: Long?,
                   remainingMs: Long, queuedMs: Long, canAccelerate: Boolean): Float {
        val ceiling = ceilingPercent.coerceIn(100, 150) / 100f
        val manual = basePercent.coerceIn(100, 150) / 100f
        if (!adaptive) return manual
        val base = minOf(manual, ceiling)
        if (!canAccelerate || cadenceMs == null || cadenceMs <= 0 || queuedMs <= cadenceMs / 2) return base
        return requiredSpeed(cadenceMs, remainingMs, queuedMs).coerceIn(base, ceiling)
    }

    // With verified ready WAVs, two observed arrival gaps are enough to react to an
    // early burst. One interval is still too little evidence; long pauses reset it.
    internal fun readyCadence(intervals: List<Long>): Long? =
        intervals.takeIf { it.size >= 2 }?.sorted()?.let { it[it.size / 2] }

    internal fun requiredSpeed(cadenceMs: Long, remainingMs: Long, queuedMs: Long): Float {
        val safeWindow = (cadenceMs - (queuedMs - cadenceMs).coerceAtLeast(0L) / 4)
            .coerceAtLeast(cadenceMs / 2).coerceAtLeast(1)
        return remainingMs.toFloat() / safeWindow
    }

    // Narrow native Turkish HUD exclusions: leave named dialogue and ordinary short utterances intact.
    private val distance = Regex("^\\s*\\d+(?:[.,]\\d+)?\\s*(?:m|km)\\s*$", RegexOption.IGNORE_CASE)
    private val tutorial = Regex("\\b(?:R[123]|L[123]|[xX]|[△○□×])\\s+ile\\s+basılı\\s+tutarak\\b", RegexOption.IGNORE_CASE)
    private val uiLabels = setOf("son hikâye noktasında yeniden doğ", "son hikaye noktasında yeniden doğ",
        "geçiş yapma aracı", "hızlı seyahat (ücretsiz)")
    fun isHud(text: String): Boolean {
        val clean = text.trim()
        if (SpeakerPrefix.split(clean) != null) return false
        return distance.matches(clean) || tutorial.containsMatchIn(clean) ||
            clean.lowercase(java.util.Locale.forLanguageTag("tr-TR")) in uiLabels
    }
}

/** Process-lifetime counters; no subtitle content or secrets retained. */
class LiveDubbingStats {
    data class Snapshot(val frames: Int, val pairs: Int, val offered: Int, val queued: Int,
                        val prepared: Int, val played: Int, val skipped: Int, val failed: Int,
                        val hud: Int, val lastIssue: String,
                        val smartFresh: Int = 0, val smartReused: Int = 0,
                        val bufferedFrames: Int = 0, val recoveredFrames: Int = 0, val droppedFrames: Int = 0,
                        val translationDropped: Int = 0, val translationReasons: Map<String, Int> = emptyMap())
    private var value = Snapshot(0,0,0,0,0,0,0,0,0,"")
    private val voiceIssues = mutableMapOf<VoiceIssue, Int>()

    @Synchronized fun recordVoiceIssue(issue: VoiceIssue) {
        voiceIssues[issue] = (voiceIssues[issue] ?: 0) + 1
    }

    @Synchronized fun voiceIssueCounts(): Map<VoiceIssue, Int> = voiceIssues.toMap()
    @Synchronized fun snapshot() = value
    @Synchronized fun smartOcr(reused: Boolean) {
        value = if (reused) value.copy(smartReused = value.smartReused + 1)
            else value.copy(smartFresh = value.smartFresh + 1)
    }
    @Synchronized fun bufferOffer(stored: Boolean, dropped: Int) {
        value = value.copy(bufferedFrames = value.bufferedFrames + if (stored) 1 else 0,
            droppedFrames = value.droppedFrames + dropped)
    }
    @Synchronized fun bufferTake(recovered: Boolean, dropped: Int) {
        value = value.copy(recoveredFrames = value.recoveredFrames + if (recovered) 1 else 0,
            droppedFrames = value.droppedFrames + dropped)
    }
    @Synchronized fun translationDrop(count: Int, reason: String = "Çeviri sırası") {
        if (count > 0) value = value.copy(translationDropped = value.translationDropped + count,
            translationReasons = value.translationReasons + (reason to ((value.translationReasons[reason] ?: 0) + count)))
    }
    @Synchronized fun frame() { value = value.copy(frames = value.frames + 1) }
    @Synchronized fun pair() { value = value.copy(pairs = value.pairs + 1) }
    @Synchronized fun offered() { value = value.copy(offered = value.offered + 1) }
    @Synchronized fun queued() { value = value.copy(queued = value.queued + 1) }
    @Synchronized fun prepared() { value = value.copy(prepared = value.prepared + 1) }
    @Synchronized fun played() { value = value.copy(played = value.played + 1) }
    @Synchronized fun hud(count: Int) { value = value.copy(hud = value.hud + count) }
    @Synchronized fun skip(reason: String, count: Int = 1) {
        if (count > 0) value = value.copy(skipped = value.skipped + count, lastIssue = reason)
    }
    @Synchronized fun fail(reason: String) { value = value.copy(failed = value.failed + 1, lastIssue = reason) }
}
