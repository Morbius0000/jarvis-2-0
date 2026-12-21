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
    private var serial = 0L
    private var reportEpoch = 0L
    private val playing = mutableMapOf<Long, ReadyAudioTrace>()
    private val traceEvents = ArrayDeque<String>()
    private val stages = setOf("ocr", "match", "audio_prepare", "queue_wait", "play_start", "observed_pcm_timestamp", "pcm_read_verify", "track_open_cold", "track_open_warm",
        "frame_wait", "buffer_age", "buffer_first_seen_age", "source_capture", "roi_copy", "ocr_executor",
        "ocr_prepare", "ocr_input", "ocr_recognizer", "ocr_map", "dispatch_wait", "caption_filter",
        "verification_wait", "cue_to_admission", "cue_to_play_request", "cue_to_pcm_observed", "pcm_first_write", "pcm_drain", "head_to_play_request", "play_to_pcm_observed")
    private val outcomes = setOf("ocr_attempt", "ocr_nonempty", "region_filtered", "hit", "miss_unknown",
        "ambiguous", "no_scene", "speaker_conflict", "index_overflow", "ready_text", "queued", "completed", "failure_media", "failure_queue", "failure_playback", "failure_stale", "prep_ahead", "prep_at_head", "track_warm", "track_cold",
        "ocr_timeout", "ocr_error", "buffer_discarded", "no_scene_without_exact", "no_scene_exact_ambiguous",
        "no_candidate_in_context", "ocr_near_pending", "anchor_exact", "reanchor_linked", "reanchor_confirmed",
        "cancelled_seek_or_player", "cancelled_pause", "cancelled_stream", "cancelled_session",
        "cancelled_context", "cancelled_geometry", "cancelled_selection", "cancelled_stop",
        "cancelled_seek_or_player_running", "cancelled_pause_running", "cancelled_stream_running", "cancelled_session_running",
        "cancelled_context_running", "cancelled_geometry_running", "cancelled_selection_running", "cancelled_stop_running",
        "expired_before_play")

    @Synchronized fun reset() {
        samples.clear()
        counts.clear()
        cueEvents.clear()
        playing.clear()
        traceEvents.clear()
        reportEpoch++
        firstAt = null
    }

    @Synchronized fun pack(cues: Int, waves: Int) { inventory = cues to waves }

    @Synchronized fun record(stage: String, elapsedMs: Long) {
        if (stage !in stages || elapsedMs < 0) return
        val entries = samples.getOrPut(stage) { ArrayDeque() }
        if (entries.size == LIMIT) entries.removeFirst()
        entries.addLast(elapsedMs)
    }

    @Synchronized fun count(outcome: String, amount: Int = 1) {
        if (outcome !in outcomes) return
        counts[outcome] = (counts[outcome] ?: 0) + amount
    }

    @Synchronized fun cue(stage: String, id: String, order: Int, at: Long) {
        if (stage !in setOf("matched", "queued", "completed") || !safeId.matches(id)) return
        val start = firstAt ?: at.also { firstAt = it }
        if (cueEvents.size == 256) cueEvents.removeFirst()
        cueEvents.addLast("${at - start}ms $stage $id order=$order")
    }

    @Synchronized fun frame(firstAt: Long) = ReadyFrameProbe(++serial, firstAt)

    @Synchronized fun audio(cueId: String, order: Int, firstAt: Long, frame: ReadyFrameProbe?) =
        ReadyAudioTrace(++serial, reportEpoch, cueId.takeIf(safeId::matches) ?: "-", order,
            firstAt, frame?.id, frame?.snapshot().orEmpty(), frame?.turn ?: 0)

    private fun trace(audio: ReadyAudioTrace, event: String, value: Long? = null) {
        DubEvents.log(event, audio.turn, audio.frameId ?: 0, value ?: 0)
        if (traceEvents.size == 512) traceEvents.removeFirst()
        val details = if (event == "queued") " ${audio.frameStages}" else ""
        traceEvents.addLast("turn=${audio.token} cue=${audio.cueId} order=${audio.order} frame=${audio.frameId ?: "-"} " +
            event + (value?.let { "=${it}ms" } ?: "") + details)
    }

    @Synchronized fun decision(frame: ReadyFrameProbe, appearance: Long, slot: Int, outcome: String) {
        if (outcome !in outcomes && outcome != "miss") return
        if (traceEvents.size == 512) traceEvents.removeFirst()
        traceEvents.addLast("frame=${frame.id} appearance=$appearance slot=$slot decision=$outcome ${frame.snapshot()}")
    }

    @Synchronized fun queued(audio: ReadyAudioTrace, admittedAt: Long) {
        if (audio.reportEpoch != reportEpoch) return
        playing[audio.token] = audio
        count("queued")
        val elapsed = (admittedAt - audio.firstAt).coerceAtLeast(0)
        record("cue_to_admission", elapsed)
        trace(audio, "queued", elapsed)
    }

    @Synchronized fun stage(audio: ReadyAudioTrace?, stage: String, ms: Long, aggregate: Boolean = true) {
        if (audio == null || audio.reportEpoch != reportEpoch || stage !in stages) return
        if (aggregate) record(stage, ms)
        trace(audio, stage, ms)
    }

    @Synchronized fun terminal(audio: ReadyAudioTrace?, outcome: String) {
        if (audio == null || audio.reportEpoch != reportEpoch || playing.remove(audio.token) == null) return
        count(outcome)
        trace(audio, outcome)
    }

    @Synchronized fun report(): String = buildString {
        appendLine("JARVIS ready acceptance v2")
        inventory?.let { appendLine("pack_cues=${it.first} pack_wavs=${it.second}") }
        appendLine("Game coverage and audible start: external reference required.")
        appendLine("Miss causes are evidence categories, not proof of corpus absence. Scene counters represent distinct visible decisions.")
        appendLine("Capture clock is the first sampled ROI/appearance, not the first externally visible pixel. PCM timestamps are not acoustic start.")
        appendLine("pending=${playing.size}")
        appendLine("Playback completion is software-only; not proof of audible output.")
        outcomes.forEach { appendLine("$it=${counts[it] ?: 0}") }
        stages.forEach { stage ->
            val sorted = samples[stage].orEmpty().sorted()
            if (sorted.isNotEmpty()) {
                fun percentile(p: Int) = sorted[(sorted.size * p + 99) / 100 - 1]
                appendLine("$stage n=${sorted.size} p50_ms=${percentile(50)} p95_ms=${percentile(95)}")
            } else appendLine("$stage n=0")
        }
        if (traceEvents.isNotEmpty()) {
            appendLine("Correlated events (bounded; milliseconds):")
            traceEvents.forEach { appendLine(it) }
        }
        if (cueEvents.isNotEmpty()) {
            appendLine("Cue events (relative capture clock, last 256):")
            cueEvents.forEach { appendLine(it) }
        }
    }
}
