// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

/**
 * Conservative reuse hint, not an OCR engine. Compare dense, position-sensitive
 * high-contrast strokes over the ENTIRE chosen region (not just old word boxes).
 * No fuzzy equality: uncertain scenes fall back to genuine OCR. Low-contrast
 * glyphs can still escape this mask, so genuine OCR is periodically mandatory.
 * No pixel modification, scaling, additional ML model, or extra frame queue.
 */
internal object SubtitleInkMask {
    const val MAX_PIXELS = 450_000
    fun of(luma: ByteArray, width: Int, height: Int): ByteArray? {
        val size = width.toLong() * height
        if (width < 16 || height < 16 || size > MAX_PIXELS || size > luma.size) return null
        val n = size.toInt()
        val mask = ByteArray((n + 3) / 4)
        var strokes = 0
        for (y in 0 until height) {
            val row = y * width
            val up = maxOf(0, y - 2) * width
            val down = minOf(height - 1, y + 2) * width
            for (x in 0 until width) {
                val i = row + x
                val v = luma[i].toInt() and 255
                if (v in 71..184) continue
                val a = luma[row + maxOf(0, x - 2)].toInt() and 255
                val b = luma[row + minOf(width - 1, x + 2)].toInt() and 255
                val c = luma[up + x].toInt() and 255
                val d = luma[down + x].toInt() and 255
                val bit = when {
                    v >= 185 && v - minOf(a,b,c,d) >= 55 -> 1
                    v <= 70 && maxOf(a,b,c,d) - v >= 55 -> 2
                    else -> 0
                }
                if (bit != 0) {
                    val slot = i ushr 2
                    mask[slot] = (mask[slot].toInt() or (bit shl ((i and 3) * 2))).toByte()
                    strokes++
                }
            }
        }
        // Empty / low-information or highly textured regions never qualify.
        return mask.takeIf { strokes >= maxOf(12, n / 1000) && strokes <= n / 4 }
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
        const val FORCE_FRESH_MS = 400L
        const val MAX_REUSES = 2
        private const val MAX_FRESH_GAP_MS = 1000L

        fun confidentText(reading: Reading): String? {
            val rows = reading.lines
            if (rows.isEmpty() || rows.size > 3 || rows.any { row ->
                row.box == null || row.confidence?.let { it.isFinite() && it >= 0.80f } != true ||
                    row.text.none(Char::isLetter) || OcrNoise.looksGarbled(row.text) ||
                    LiveDubbingPolicy.isHud(row.text) || NativePromptTracker.command(row.text) != null
            }) return null
            // Exact text (including punctuation / speaker) only. Do not normalize away changes.
            return rows.joinToString("\n") { it.text }
        }
    }
}
