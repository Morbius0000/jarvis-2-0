// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

/**
 * Owns visible turns and the observed anchor. The caller serializes OCR, selection changes and
 * interruptions, and validates the epoch again at playback. Pack order is never a capture timestamp.
 */
internal class ReadyDubbingSession(
    private val cancelPlayback: () -> Unit,
    private val admit: (ReadyDubbingPack, ReadyResolution.Hit, Long, Long) -> Boolean,
    private val fallback: (SpokenLine, Long, Long) -> Boolean,
    private val diagnosed: (ReadyResolution) -> Unit = {},
    private val guardedFallback: ((SpokenLine, Long, Long, () -> Boolean) -> Boolean)? = null,
    private val timedAdmit: ((ReadyDubbingPack, ReadyResolution.Hit, Long, Long, ReadyFrameProbe?, Long, Long, Long) -> Boolean)? = null,
) {
    private data class Turn(val text: String, val speaker: String?, val confidence: Float) {
        val key = ReadyDubbingResolver.normalize(text)
    }

    private class Appearance(val number: Long, val slot: Int, val key: String, var speaker: String?) {
        fun matches(turn: Turn): Boolean = key == turn.key &&
            (speaker == null || turn.speaker == null ||
                ReadyDubbingResolver.normalize(speaker.orEmpty()) == ReadyDubbingResolver.normalize(turn.speaker))
        val id = DubEvents.next()
        var retry: String? = null
        var retryEpoch = -1L
        var terminal = false
        var observations = 0
        var lastDecision: String? = null
        var firstAt: Long? = null
        var firstIndependentAt: Long? = null
        val notes = mutableSetOf<String>()
    }

    var epoch = 0L
        private set
    private var pack: ReadyDubbingPack? = null
    private var hybrid = false
    private var resolver: ReadyDubbingResolver? = null
    private var cueIndex: ReadyCueIndex? = null
    private var byId = emptyMap<String, ReadyCue>()
    private var byText = emptyMap<String, List<ReadyCue>>()
    private var speakers = emptyMap<String, String>()
    private var anchor: ReadyCue? = null
    private var appearance = 0L
    private var visible = emptyList<Appearance>()
    private var blanks = 0
    private var disappeared = false
    private var lastSeen = Long.MIN_VALUE
    private var lastFreshAt: Long? = null
    private val fragments = YoutubeFragments()
    private var fragmentKeys = emptyMap<String,Int>()
    private var prefixes = java.util.TreeSet<String>()
    private var suffixes = java.util.TreeSet<String>()
    private fun prefixExists(key: String): Boolean = prefixes.ceiling("$key ")?.startsWith("$key ") == true
    private fun suffixExists(key: String): Boolean = suffixes.ceiling("${key.reversed()} ")?.startsWith("${key.reversed()} ") == true

    fun select(next: ReadyDubbingPack?, allowHybrid: Boolean, index: ReadyCueIndex? = null) {
        if (pack === next && hybrid == allowHybrid && cueIndex === index) return
        pack = next
        hybrid = allowHybrid
        cueIndex = index
        resolver = next?.let { ReadyDubbingResolver(it.cues, index) }
        byId = next?.cues.orEmpty().associateBy { it.id }
        byText = next?.cues.orEmpty().groupBy { ReadyDubbingResolver.normalize(it.english) }
        fragmentKeys = byText.mapValues { it.value.size }
        prefixes = java.util.TreeSet(fragmentKeys.keys)
        suffixes = java.util.TreeSet(fragmentKeys.keys.map(String::reversed))
        fragments.reset()
        val names = next?.cues.orEmpty().map { it.character }.distinct()
        speakers = names.associateBy(ReadyDubbingResolver::normalize) +
            names.groupBy { ReadyDubbingResolver.normalize(it).substringBefore(' ') }
                .mapNotNull { (name, full) -> full.singleOrNull()?.let { name to it } }.toMap()
        interrupt()
    }

    fun interrupt(keepVisible: Boolean = false) {
        advance()
        if (keepVisible) visible.forEach { it.terminal = true }
        else visible = emptyList()
        lastSeen = Long.MIN_VALUE
        lastFreshAt = null
        blanks = 0
        disappeared = false
    }

    private fun advance() {
        fragments.reset()
        epoch++
        resolver?.activate(epoch)
        anchor = null
        cancelPlayback()
    }

    fun matches(reading: Reading): Boolean = turns(reading).any { it.key in byText }

    // Pure crop-filter hint. The fragment state machine alone can admit a full reconstructed cue.
    fun matchesYoutube(reading: Reading): Boolean {
        val turns = turns(reading)
        if (turns.any { it.key in byText }) return true
        val candidate = turns.singleOrNull() ?: return false
        if (candidate.speaker != null || candidate.confidence < .85f || candidate.key.length < 6) return false
        return prefixExists(candidate.key) || suffixExists(candidate.key)
    }

    fun unknown() {
        blanks = 0
        fragments.reset()
    }

    fun observe(reading: Reading, capturedAt: Long, fresh: Boolean, youtube: Boolean = false, trace: ReadyFrameProbe? = null) {
        val current = pack ?: return
        val matcher = resolver ?: return
        if (capturedAt < lastSeen) return
        lastSeen = capturedAt
        // Replaying the same capture timestamp is not independent OCR evidence.
        val independent = fresh && lastFreshAt != capturedAt
        if (independent) lastFreshAt = capturedAt
        val parsed = turns(reading)
        val row = reading.lines.singleOrNull()
        val turn = parsed.singleOrNull()
        val fragmentBox = row?.box
        var completed = false
        val turns = if (youtube && independent && turn != null && turn.speaker == null && fragmentBox != null &&
            turn.confidence >= .85f) {
            val key = fragments.complete(turn.key, fragmentBox, capturedAt, fragmentKeys, ::prefixExists)
            if(key != null) {
                completed = true
                listOf(turn.copy(text = byText.getValue(key).single().english))
            } else parsed
        } else {
            if (youtube && independent) fragments.reset()
            parsed
        }
        if (turns.isEmpty()) {
            if (independent && reading.lines.isEmpty() && ++blanks == 2) {
                visible = emptyList()
                disappeared = true
            }
            return
        }
        blanks = 0
        val keys = turns.map { it.key }
        val previousKeys = visible.map { it.key }
        // A truncated OCR block retains its slots. When the old suffix scrolls upward, only
        // the appended turns obtain new slots. A blank must be observed on two fresh reads.
        fun matches(first: List<Appearance>, second: List<Turn>) =
            first.zip(second).all { (event, turn) -> event.matches(turn) }
        val retainedAt = visible.windowed(turns.size).indexOfFirst { matches(it, turns) }
        val active = if (retainedAt >= 0) {
            visible.subList(retainedAt, retainedAt + keys.size)
        } else {
            // A one-frame OCR revision must not erase an already played visible turn.
            if (keys.none(byText::containsKey) && keys.size == 1 &&
                previousKeys.any { near(it, keys.single()) }) return
            val shared = (minOf(keys.size, previousKeys.size) downTo 1).firstOrNull {
                matches(visible.takeLast(it), turns.take(it))
            } ?: 0
            val kept = visible.takeLast(shared)
            val last = kept.lastOrNull()
            val extend = last != null && shared == visible.size && kept.first().number == last.number &&
                last.slot + turns.size - shared < 32
            val number = if (extend) checkNotNull(last).number else ++appearance
            val firstSlot = if (extend) checkNotNull(last).slot + 1 else 0
            (kept + turns.drop(shared).mapIndexed { index, turn ->
                Appearance(number, firstSlot + index, turn.key, turn.speaker)
            }).also { visible = it }
        }
        for ((index, turn) in turns.withIndex()) {
            val event = active[index]
            if (event.terminal) continue
            trace?.turn = event.id
            trace?.full = false
            if (event.firstAt == null) DubEvents.log("detected", event.id, trace?.id ?: 0)
            if (event.retry != null) {
                if (event.retryEpoch != epoch || ReadyPlaybackFence.expired(capturedAt, event.firstAt!!)) {
                    event.terminal = true
                    DubEvents.log("retry_expired", event.id)
                    continue
                }
                if (!independent) continue
            }
            if (turn.speaker != null) event.speaker = turn.speaker
            if (independent) {
                event.observations++
                if (event.firstIndependentAt == null) event.firstIndependentAt = capturedAt
            }
            val firstAt = event.firstAt ?: (trace?.firstSeenAt ?: capturedAt).also { event.firstAt = it }
            fun note(tag: String) {
                if (event.notes.add(tag)) {
                    ReadyDiagnostics.count(tag)
                    trace?.let { ReadyDiagnostics.decision(it, event.number, event.slot, tag) }
                }
            }
            val matchStarted = System.nanoTime()
            fun mark(decision: ReadyResolution) {
                val tag = when(decision) {
                    is ReadyResolution.Hit -> "hit"
                    ReadyResolution.Miss -> "miss"
                    ReadyResolution.Ambiguous -> "ambiguous"
                    ReadyResolution.AlreadyPlayed -> return
                }
                if (event.lastDecision != tag) {
                    val elapsed = (System.nanoTime() - matchStarted) / 1_000_000
                    ReadyDiagnostics.record("match", elapsed)
                    DubEvents.log("match_$tag", event.id, trace?.id ?: 0, elapsed)
                    event.lastDecision = tag
                    trace?.let { ReadyDiagnostics.decision(it, event.number, event.slot, tag) }
                    diagnosed(decision)
                }
            }
            val exact = cueIndex?.exact(turn.key) ?: byText[turn.key].orEmpty()
            if (exact.size > ReadyCueIndex.LIMIT) { ReadyDiagnostics.count("index_overflow"); mark(ReadyResolution.Ambiguous); continue }
            val observedSpeaker = event.speaker
            val speaker = observedSpeaker?.let { speakers[ReadyDubbingResolver.normalize(it)] }
            if (observedSpeaker != null && speaker == null) {
                note("speaker_conflict"); mark(ReadyResolution.Ambiguous); continue
            }
            val relevant = if (speaker == null) exact else exact.filter { it.character == speaker }
            if (exact.isNotEmpty() && relevant.isEmpty()) {
                note("speaker_conflict"); mark(ReadyResolution.Ambiguous); continue
            }
            val candidate = relevant.singleOrNull()
            val previous = anchor
            val scene = relevant.map { it.scene }.distinct().singleOrNull() ?: previous?.scene
            if (scene == null) {
                note("no_scene")
                note(if (exact.isEmpty()) "no_scene_without_exact" else "no_scene_exact_ambiguous")
                mark(if (exact.isEmpty()) ReadyResolution.Miss else ReadyResolution.Ambiguous)
                continue
            }
            if (speaker == null && ReadyDubbingResolver.isGeneric(turn.key) &&
                (previous == null || scene != previous.scene || relevant.none { it.predecessor == previous.id })) {
                mark(ReadyResolution.Ambiguous); continue
            }
            val backward = candidate != null && previous != null && scene == previous.scene && candidate.order < previous.order
            val crossesScene = previous != null && scene != previous.scene
            if (crossesScene && candidate == null) { mark(ReadyResolution.Ambiguous); continue }
            val skipped = candidate?.predecessor?.let(byId::get)
            val verifiedGap = crossesScene && candidate != null && previous != null && skipped != null &&
                exact.size == 1 && independent && turn.confidence >= .85f && turn.key.count { it == ' ' } >= 3 &&
                (skipped.scene == previous.scene && skipped.order > previous.order ||
                    skipped.scene == candidate.scene && skipped.order < candidate.order) &&
                skipped.predecessor == previous.id
            val linkedTransition = crossesScene && (candidate?.predecessor == previous?.id || verifiedGap)
            if ((backward || (crossesScene && !linkedTransition)) &&
                (!independent || event.observations < 2 || turn.confidence < .85f)) {
                mark(ReadyResolution.Ambiguous); continue
            }
            // A verified forward predecessor across scenes is continuous speech.
            // Do not flush admitted audio for this transition (a seek still interrupts).
            if (backward || (crossesScene && !linkedTransition)) {
                note("reanchor_confirmed")
                advance()
            } else if (linkedTransition) note("reanchor_linked")
            else if (previous == null && candidate != null && independent && turn.confidence >= .85f &&
                turn.key.count { it == ' ' } >= 3) note("anchor_exact")

            val observedAnchor = anchor?.takeUnless { linkedTransition || (disappeared && candidate?.id == it.id) }?.id
            val resolution = matcher.resolve(turn.text, epoch, event.number, scene, speaker,
                observedAnchor, turn = event.slot)
            if (resolution is ReadyResolution.Hit && resolution.fuzzy &&
                (turn.confidence < .85f || event.observations < 2)) {
                note("ocr_near_pending")
                mark(ReadyResolution.Ambiguous)
                continue
            }
            if (resolution == ReadyResolution.Miss) note("no_candidate_in_context")
            mark(resolution)
            if (event.retry != null && (resolution !is ReadyResolution.Hit ||
                    resolution.cue.id != event.retry || !resolution.cue.hasWav || epoch != event.retryEpoch)) continue
            when (resolution) {
                is ReadyResolution.Hit -> {
                    ReadyDiagnostics.cue("matched", resolution.cue.id, resolution.cue.order, capturedAt)
                    DubEvents.log("verified", event.id, trace?.id ?: 0)
                    val admissionTime = if (event.retry == null) capturedAt else firstAt
                    val accepted = timedAdmit?.invoke(current, resolution, epoch, admissionTime, trace,
                        firstAt, (capturedAt - (event.firstIndependentAt ?: capturedAt)).coerceAtLeast(0),
                        (System.nanoTime() - matchStarted) / 1_000_000)
                        ?: admit(current, resolution, epoch, capturedAt)
                    if (accepted) {
                        check(matcher.commit(epoch, event.number, event.slot))
                        anchor = resolution.cue
                        disappeared = false
                    }
                    if (!accepted && Alpha20.retryLocal && event.retry == null &&
                        resolution.cue.hasWav && trace?.full == true) {
                        event.retry = resolution.cue.id
                        event.retryEpoch = epoch
                        DubEvents.log("capacity_retry_pending", event.id, trace.id)
                        return // Preserve order when two turns share the same frame.
                    }
                    if (!accepted) DubEvents.log("rejected", event.id)
                    event.terminal = true
                }
                ReadyResolution.Miss -> {
                    // The known scene, independent OCR observations and an explicit speaker label
                    // are all required before a single independently parsed turn can leave the device.
                    if (!completed && turns.size == 1 && speaker != null && anchor != null && turn.confidence >= .85f &&
                        event.observations >= 2 && turn.key.count { it == ' ' } >= 3 &&
                        resolution.allowsLiveFallback(hybrid)) {
                        val snapshot = byText.keys
                        val allowed = { snapshot.none { near(it, turn.key) } }
                        val line = SpokenLine(turn.text, "", speaker).also { it.appearanceId = event.id }
                        val accepted = guardedFallback?.invoke(line, epoch, capturedAt, allowed)
                            ?: (allowed() && fallback(line, epoch, capturedAt))
                        if (accepted) {
                            check(matcher.commit(epoch, event.number, event.slot))
                        }
                        event.terminal = true
                    }
                }
                ReadyResolution.AlreadyPlayed -> event.terminal = true
                ReadyResolution.Ambiguous -> Unit
            }
        }
    }

    private fun turns(reading: Reading): List<Turn> {
        val rows = reading.lines.flatMap { line ->
            line.text.lines().flatMap { row ->
                val parts = SENTENCE_BOUNDARY.split(row.trim())
                val split = mutableListOf<String>()
                for (part in parts) {
                    if (split.isEmpty() || SpeakerPrefix.split(part.trimStart('-', '–', '—', ' ')) != null) split.add(part)
                    else split[split.lastIndex] += " $part"
                }
                split.map { it to (line.confidence ?: 0f) }
            }
        }.filter { it.first.isNotEmpty() }
        if (rows.isEmpty() || rows.size > 32) return emptyList()
        val result = mutableListOf<Turn>()
        var nameOnly: String? = null
        for ((row, confidence) in rows) {
            val trimmed = row.trimStart('-', '–', '—', ' ')
            val label = SpeakerPrefix.split(trimmed)
            val name = SpeakerPrefix.nameOnly(trimmed)
            if (label != null || nameOnly != null && name == null) {
                val speaker = label?.name ?: nameOnly
                val spoken = label?.body ?: trimmed
                val exact = if (label == null) "$speaker: $spoken" else trimmed
                result.add(Turn(exact.takeIf { ReadyDubbingResolver.normalize(it) in byText } ?: spoken, speaker, confidence))
                nameOnly = null
            } else if (name != null) {
                nameOnly = name
            } else if (trimmed != row) {
                // An unlabeled dash does not verify a speaker in a multi-turn block.
                return emptyList()
            } else {
                val previous = result.removeLastOrNull()
                result.add(if (previous == null) Turn(row, null, confidence)
                    else previous.copy(text = "${previous.text} $row", confidence = minOf(previous.confidence, confidence)))
            }
        }
        if (nameOnly != null) return emptyList()
        return result.filter { it.key.isNotEmpty() }
    }

    private fun near(first: String, second: String): Boolean {
        if (first.isBlank() || second.isBlank()) return false
        if (first.contains(second) || second.contains(first)) return true
        val (short, long) = if (first.length <= second.length) first to second else second to first
        if (long.length - short.length > 1) return false
        val mismatch = short.indices.firstOrNull { short[it] != long[it] } ?: return true
        return short.regionMatches(mismatch + (if (short.length == long.length) 1 else 0),
            long, mismatch + 1, short.length - mismatch - (if (short.length == long.length) 1 else 0))
    }

    private companion object {
        val SENTENCE_BOUNDARY = Regex("""(?<=[.!?])\s+""")
    }
}
