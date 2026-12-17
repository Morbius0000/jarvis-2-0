// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

import java.util.Locale

/** A conservative, opt-in native Turkish HUD reader. No guessed text, no repeated reading while visible. */
internal class NativePromptTracker {
    private var candidate: String? = null
    private var count = 0
    private var emitted: String? = null
    private var lastSeen = Long.MIN_VALUE

    fun reset() {
        candidate = null
        count = 0
        emitted = null
        lastSeen = Long.MIN_VALUE
    }

    /** Call on fresh OCR only. Mixed dialogue/menu frames must not compete with spoken lines. */
    fun observe(rows: List<String>, now: Long, blocked: Boolean): String? {
        val matches = rows.mapNotNull(::command).distinct()
        val next = matches.singleOrNull()
        if (next == null || blocked) {
            candidate = null
            count = 0
            if (next == null && emitted != null && now - lastSeen >= 1800L) emitted = null
            if (next != null && next == emitted) lastSeen = now
            return null
        }
        if (next == emitted) {
            lastSeen = now
            return null
        }
        if (next == candidate) count++ else {
            candidate = next
            count = 1
        }
        if (count < 2) return null
        emitted = next
        lastSeen = now
        return next
    }

    companion object {
        private val tr = Locale.forLanguageTag("tr-TR")
        private val commands = listOf("Yerdekini al", "Yerdeki eşyayı al", "Eşyayı al", "Al", "Topla",
            "İncele", "Ara", "Yağmala", "Konuş", "Etkileşime geç", "Tut", "Aç", "Tırman")
        private val byKey = commands.associateBy { it.lowercase(tr) }
        private val button = Regex("^(?:[△▲○●□■×✕]|\\[[△▲○●□■×✕XO]\\])\\s*")
        private val spaces = Regex("\\s+")
        fun command(raw: String): String? {
            val clean = raw.trim().replaceFirst(button, "").trim().replace(spaces, " ")
            return byKey[clean.lowercase(tr)]
        }
    }
}
