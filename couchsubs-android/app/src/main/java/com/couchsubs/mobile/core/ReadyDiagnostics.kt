// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

/** Bounded, local-only acceptance metrics. Never exports OCR text, voice IDs or credentials. */
internal object ReadyDiagnostics {
    private const val LIMIT = 1024
    private val samples = linkedMapOf<String, ArrayDeque<Long>>()
    private val counts = linkedMapOf<String, Long>()
    private val cueEvents = ArrayDeque<String>()
    private var firstAt: Long? = null
    private var inventory: Pair<Int, Int>? = null
    private val safeId = Regex("[A-Za-z0-9_.:-]{1,240}")
    private val stages = setOf("ocr", "match", "audio_prepare", "queue_wait", "play_start", "observed_pcm_timestamp", "pcm_read_verify", "track_open_cold", "track_open_warm")
    private val outcomes = setOf("ocr_attempt", "ocr_nonempty", "region_filtered", "hit", "miss_unknown",
        "ambiguous", "no_scene", "speaker_conflict", "index_overflow", "ready_text", "queued", "completed", "failure_media", "failure_queue", "failure_playback", "failure_stale", "prep_ahead", "prep_at_head", "track_warm", "track_cold")

    @Synchronized fun reset() {
        samples.clear()
        counts.clear()
        cueEvents.clear()
        firstAt = null
    }

    @Synchronized fun pack(cues: Int, waves: Int) { inventory = cues to waves }

    @Synchronized fun record(stage: String, elapsedMs: Long) {
        if (stage !in stages || elapsedMs < 0) return
        val entries = samples.getOrPut(stage) { ArrayDeque() }
        if (entries.size == LIMIT) entries.removeFirst()
        entries.addLast(elapsedMs)
    }

    @Synchronized fun count(outcome: String) {
        if (outcome !in outcomes) return
        counts[outcome] = (counts[outcome] ?: 0) + 1
    }

    @Synchronized fun cue(stage: String, id: String, order: Int, at: Long) {
        if (stage !in setOf("matched", "queued", "completed") || !safeId.matches(id)) return
        val start = firstAt ?: at.also { firstAt = it }
        if (cueEvents.size == 256) cueEvents.removeFirst()
        cueEvents.addLast("${at - start}ms $stage $id order=$order")
    }

    @Synchronized fun report(): String = buildString {
        appendLine("JARVIS ready acceptance v1")
        inventory?.let { appendLine("pack_cues=${it.first} pack_wavs=${it.second}") }
        appendLine("Game coverage and audible start: external reference required.")
        appendLine("Miss: source absence, OCR error, or context not established.")
        appendLine("Playback completion is software-only; not proof of audible output.")
        outcomes.forEach { appendLine("$it=${counts[it] ?: 0}") }
        stages.forEach { stage ->
            val sorted = samples[stage].orEmpty().sorted()
            if (sorted.isNotEmpty()) {
                fun percentile(p: Int) = sorted[(sorted.size * p + 99) / 100 - 1]
                appendLine("$stage n=${sorted.size} p50_ms=${percentile(50)} p95_ms=${percentile(95)}")
            } else appendLine("$stage n=0")
        }
        if (cueEvents.isNotEmpty()) {
            appendLine("Cue events (relative capture clock, last 256):")
            cueEvents.forEach { appendLine(it) }
        }
    }
}
