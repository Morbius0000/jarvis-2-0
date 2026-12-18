// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

/**
 * Exact grayscale identity over every pixel of the selected region. Never
 * discard a change because it is low contrast, small, or resembles an old
 * glyph. Background changes also trigger OCR: recall has priority over CPU
 * savings. The ML Kit input uses neutral chroma.
 */
internal object SubtitleFrameIdentity {
    const val MAX_PIXELS = 600_000 // Fits the default 1080p subtitle region.
    fun of(luma: ByteArray, width: Int, height: Int): ByteArray? {
        val size = width.toLong() * height
        if (width < 16 || height < 16 || size > MAX_PIXELS || size > luma.size) return null
        return luma.copyOf(size.toInt())
    }
}

internal class SubtitleInkReuse {
    private var anchor: ByteArray? = null
    private var key: Any? = null
    private var text: String? = null
    private var freshAt = 0L
    private var confirmations = 0
    private var reused = 0

    fun reset() {
        anchor = null; key = null; text = null
        freshAt = 0; confirmations = 0; reused = 0
    }

    /** Only consecutive independent, confident, identical OCR text can establish a reuse anchor. */
    fun recordFresh(newKey: Any, mask: ByteArray?, recognized: String?, now: Long) {
        if (mask == null || recognized.isNullOrBlank()) { reset(); return }
        confirmations = if (key == newKey && text == recognized &&
            now - freshAt in 0..MAX_FRESH_GAP_MS) minOf(2, confirmations + 1) else 1
        key = newKey
        text = recognized
        anchor = mask
        freshAt = now
        reused = 0
    }

    fun canReuse(newKey: Any, mask: ByteArray?, now: Long): Boolean {
        val old = anchor ?: return false
        if (confirmations < 2 || key != newKey || mask == null || reused >= MAX_REUSES ||
            now - freshAt !in 0 until FORCE_FRESH_MS || !old.contentEquals(mask)) return false
        reused++
        return true
    }

    companion object {
        const val FORCE_FRESH_MS = 250L
        const val MAX_REUSES = 1
        private const val MAX_FRESH_GAP_MS = 1000L

        fun confidentText(reading: Reading): String? {
            val rows = reading.lines
            if (rows.isEmpty() || rows.size > 3 || rows.any { row ->
                row.box == null || row.confidence?.let { it.isFinite() && it >= 0.80f } != true ||
                    row.text.count(Char::isLetter) < 12 || OcrNoise.looksGarbled(row.text) ||
                    LiveDubbingPolicy.isHud(row.text) || NativePromptTracker.command(row.text) != null
            }) return null
            // Exact text (including punctuation / speaker) only. Do not normalize away changes.
            return rows.joinToString("\n") { it.text }
        }
    }
}
