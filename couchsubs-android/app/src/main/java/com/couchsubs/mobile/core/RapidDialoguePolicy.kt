// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

import java.util.Locale

/** A narrow single-frame acceptance path AFTER existing scene / HUD filters. */
internal object RapidDialoguePolicy {
    private val tr = setOf("al", "at", "git", "gel", "dur", "kaç", "koş", "evet", "hayır",
        "yok", "tamam", "çabuk", "bekle", "bak", "sus", "yardım", "hadi", "olmaz", "bırak", "çekil")
    private val en = setOf("no", "go", "run", "stop", "wait", "yes", "okay", "ok", "look",
        "help", "hurry", "move", "stay", "duck", "hide", "come", "leave", "don't", "careful")

    private val hudLabels = setOf("objective", "new objective", "mission", "mission updated", "quest",
        "new quest", "notification", "tutorial", "hint", "hedef", "yeni hedef", "görev", "yeni görev",
        "bildirim", "ipucu", "eğitim", "ayarlar", "settings")

    fun accepts(reading: Reading, area: TextBox, native: Boolean): Boolean {
        val line = reading.lines.singleOrNull() ?: return false
        val box = line.box?.placedIn(area) ?: return false
        val confidence = line.confidence ?: return false
        if (!confidence.isFinite() || confidence < .90f) return false
        if (LiveDubbingPolicy.isHud(line.text) || NativePromptTracker.command(line.text) != null) return false
        val speaker = SpeakerPrefix.split(line.text)
        if (speaker != null && (speaker.name.lowercase(Locale.ROOT) in hudLabels ||
                NativePromptTracker.command(speaker.body) != null)) return false
        val body = (speaker?.body ?: line.text).trim().trimStart('-', '–', '—').trim()
        if (body.isBlank() || OcrNoise.looksGarbled(body)) return false
        val center = (box.left + box.right) / 2
        if (speaker == null && (center !in 0.38..0.62 || (box.top + box.bottom) / 2 < 0.65)) return false
        val word = body.trimEnd('.', '!', '?', '…').lowercase(if (native) Locale.forLanguageTag("tr-TR") else Locale.ROOT)
        if (word in (if (native) tr else en)) return true
        // Longer named dialogue also needs a central, lower box and higher OCR confidence.
        val shortNamed = body.length <= 32
        val longNamed = confidence >= .96f && center in 0.32..0.68 && box.top >= .60 &&
            body.length <= 100 && body.count(Char::isWhitespace) >= 2
        return speaker != null && body.count(Char::isLetter) >= 3 &&
            (shortNamed || longNamed) && SubtitleStabilizer.endsSentence(body)
    }
}
