// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class Alpha19PerformanceTest {
    @Test fun shortCaptionIsRetainedButOldHistoryDoesNotBlockCurrentCapture() {
        val buffer = RapidFrameBuffer<String>(sampleMs = 10) { a, b -> a == b }
        buffer.offer(1, 0) { "short only" }
        assertEquals("short only", buffer.take(1, 135, 120).sample?.value)

        buffer.offer(1, 150) { "old first" }
        buffer.offer(1, 170) { "old second" }
        buffer.offer(1, 280) { "short recent one" }
        buffer.offer(1, 300) { "short recent two" }
        val taken = buffer.take(1, 320, 120)
        assertEquals(2, taken.dropped)
        assertEquals("short recent one", taken.sample?.value)
        assertEquals("short recent two", buffer.take(1, 330, 120).sample?.value)
        buffer.offer(1, 400) { "still on the screen" }
        buffer.offer(1, 540) { "still on the screen" }
        val visible = buffer.take(1, 550, 120).sample!!
        assertEquals(400L, visible.capturedAt)
        assertEquals(540L, visible.lastSeenAt)
        assertNull(buffer.take(2, 551, 120).sample)
        buffer.offer(2, 600) { "baseline expiry" }
        assertNull(buffer.take(2, 850, 120).sample)
    }

    @Test fun linkedSceneAndOneVerifiedGapDoNotCancelKeptAudio() = withFixture { pack ->
        for (skip in listOf(false, true)) {
            val played = mutableListOf<String>()
            var cancels = 0
            val session = ReadyDubbingSession({ cancels++ }, { _, hit, _, _ -> played.add(hit.cue.id); true }, { _, _, _ -> false })
            session.select(pack, false)
            session.observe(row("Mira: We should leave before sunrise"), 10, true)
            if (!skip) session.observe(row("Arda: Take the key beside the window"), 20, true)
            session.observe(row("Arda: Wait for me outside the station"), 30, true)
            session.observe(row("Arda: Wait for me outside the station"), 40, true)
            assertEquals(if (skip) listOf("a", "c") else listOf("a", "b", "c"), played)
            assertEquals(1, cancels)
            session.interrupt()
            assertEquals(2, cancels)
        }
    }

    @Test fun unlinkedTransitionStillNeedsTwoFreshFramesAndRefusesWrongSpeaker() = withFixture { pack ->
        val played = mutableListOf<String>()
        var cancels = 0
        val session = ReadyDubbingSession({ cancels++ }, { _, hit, _, _ -> played.add(hit.cue.id); true }, { _, _, _ -> false })
        session.select(pack, false)
        session.observe(row("Mira: We should leave before sunrise"), 10, true)
        session.observe(row("Mira: Bring the map along tomorrow"), 20, true)
        session.observe(row("Arda: Bring the map along tomorrow"), 30, true)
        session.observe(row("Arda: Bring the map along tomorrow"), 30, true)
        session.observe(row("Arda: Bring the map along tomorrow"), 35, false)
        assertEquals(listOf("a"), played)
        session.observe(row("Arda: Bring the map along tomorrow"), 40, true)
        assertEquals(listOf("a", "d"), played)
        assertEquals(2, cancels)
    }

    @Test fun noSceneEvidenceCountsAnAppearanceNotEveryRead() = withFixture { pack ->
        ReadyDiagnostics.reset()
        val session = ReadyDubbingSession({}, { _, _, _, _ -> error("Wrongly played a subtitle") }, { _, _, _ -> false })
        session.select(pack, false)
        repeat(20) { session.observe(row("A different subtitle not in the fixture"), it.toLong(), true) }
        repeat(20) { session.observe(row("I already sent the message"), 20L + it, true) }
        val report = ReadyDiagnostics.report()
        assertTrue(report.contains("no_scene=2"))
        assertTrue(report.contains("no_scene_without_exact=1"))
        assertTrue(report.contains("no_scene_exact_ambiguous=1"))
    }

    @Test fun playbackTerminalsAreMutuallyExclusiveAndRepeatIdsKeepDistinctTokens() {
        ReadyDiagnostics.reset()
        val frame = ReadyDiagnostics.frame(15).apply { stage("ocr_recognizer", 40) }
        val done = ReadyDiagnostics.audio("same", 9, 15, frame)
        val seek = ReadyDiagnostics.audio("same", 9, 15, frame)
        val wait = ReadyDiagnostics.audio("same", 9, 15, frame)
        listOf(done, seek, wait).forEach { ReadyDiagnostics.queued(it, 70) }
        ReadyDiagnostics.stage(done, "cue_to_play_request", 80)
        listOf("completed", "cancelled_pause_running").forEach { ReadyDiagnostics.terminal(done, it) }
        ReadyDiagnostics.terminal(seek, "cancelled_seek_or_player")
        val report = ReadyDiagnostics.report()
        listOf("pending=1", "queued=3", "completed=1", "cancelled_seek_or_player=1",
            "cancelled_pause_running=0", "turn=${done.token} cue=same order=9 frame=${frame.id}",
            "turn=${seek.token} cue=same order=9 frame=${frame.id}", "ocr_recognizer=40").forEach {
            assertTrue(it, report.contains(it))
        }
        ReadyDiagnostics.reset()
        ReadyDiagnostics.terminal(wait, "completed")
        assertTrue(ReadyDiagnostics.report().contains("completed=0"))
    }

    @Test fun adaptiveReadyCanReactAfterTwoGapsButKeepsOptInAndCeiling() {
        assertNull(LiveDubbingPolicy.readyCadence(listOf(800)))
        val cadence = LiveDubbingPolicy.readyCadence(listOf(800, 1100))
        assertEquals(1100L, cadence)
        assertEquals(1.25f, LiveDubbingPolicy.timedSpeed(100, 125, true, cadence, 2600, 1800, true), .001f)
        assertEquals(1f, LiveDubbingPolicy.timedSpeed(100, 125, true, cadence, 2600, 0, true), .001f)
        assertEquals(1f, LiveDubbingPolicy.timedSpeed(100, 125, false, cadence, 2600, 1800, true), .001f)
    }

    private fun row(text: String) = Reading(listOf(TextLine(text, confidence = .99f)))

    private fun withFixture(block: (ReadyDubbingPack) -> Unit) {
        val dir = Files.createTempDirectory("alpha19").toFile()
        try {
            val lines = listOf(
                arrayOf("a", "s1", "We should leave before sunrise", "Mira", ""),
                arrayOf("b", "s1", "Take the key beside the window", "Arda", "a"),
                arrayOf("c", "s2", "Wait for me outside the station", "Arda", "b"),
                arrayOf("d", "s3", "Bring the map along tomorrow", "Arda", ""),
                arrayOf("e", "s1", "I already sent the message", "Mira", "b"),
                arrayOf("f", "s3", "I already sent the message", "Arda", "d"),
            )
            val rows = lines.mapIndexed { n, (id, scene, text, speaker, prior) ->
                JSONObject().put("line_id", id).put("scene", scene).put("source_order", n)
                    .put("english_original", text).put("ocr_key", ReadyDubbingResolver.normalize(text))
                    .put("turkish", "Sentetik replik.").put("character", speaker).put("voice_id", "stub")
                    .put("render_ref", JSONObject.NULL).put("wav", JSONObject.NULL)
                    .put("predecessor_id", prior.ifEmpty { null } ?: JSONObject.NULL).put("prefetch_candidates", JSONArray())
            }
            val zip = File(dir, "synthetic.zip")
            val manifest = JSONObject().put("schema", "jarvis.ready-dubbing.2")
                .put("assets", JSONObject()).put("cues", JSONArray(rows))
            ZipOutputStream(zip.outputStream()).use {
                it.putNextEntry(ZipEntry("manifest.json"))
                it.write(manifest.toString().toByteArray())
                it.closeEntry()
            }
            block(ReadyDubbingPack.install(zip, File(dir, "ready")))
        } finally { dir.deleteRecursively() }
    }
}
