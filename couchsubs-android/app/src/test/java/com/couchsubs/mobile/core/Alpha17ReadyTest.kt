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

class Alpha17ReadyTest {
    @Test fun v2TextOnlyIsTerminalAndNeverFallsBackToProviderTranslation() {
        val dir = Files.createTempDirectory("alpha17").toFile()
        try {
            val lines = listOf("We should leave before sunrise", "Take the key beside the window")
            val cueRows = lines.mapIndexed { index, en ->
                JSONObject().put("line_id", "cue$index").put("scene", "synthetic").put("source_order", index)
                    .put("english_original", en).put("ocr_key", ReadyDubbingResolver.normalize(en))
                    .put("turkish", listOf("Gün doğmadan çıkalım.", "Pencerenin yanındaki anahtarı al.")[index])
                    .put("character", listOf("Mira", "Arda")[index]).put("voice_id", "synthetic-voice-$index")
                    .put("render_ref", JSONObject.NULL).put("wav", JSONObject.NULL)
                    .put("predecessor_id", if (index == 0) JSONObject.NULL else "cue0").put("prefetch_candidates", JSONArray())
            }
            val manifest = JSONObject().put("schema", "jarvis.ready-dubbing.2")
                .put("assets", JSONObject()).put("cues", JSONArray(cueRows))
            val zip = File(dir, "synthetic.zip")
            ZipOutputStream(zip.outputStream()).use {
                it.putNextEntry(ZipEntry("manifest.json")); it.write(manifest.toString().toByteArray()); it.closeEntry()
            }
            val root = File(dir, "ready")
            val pack = ReadyDubbingPack.install(zip, root)
            assertEquals(pack.cues, ReadyDubbingPack.openInstalled(root, pack.id).cues)
            val received = mutableListOf<String>()
            val s = ReadyDubbingSession({}, { _, hit, _, _ ->
                assertFalse(hit.cue.hasWav); assertTrue(hit.cue.turkish.isNotEmpty())
                received.add(hit.cue.id); true
            }, { _, _, _ -> error("Known ready text must not be translated remotely") })
            s.select(pack, true, index(pack.cues))
            val fuzzy = Reading(listOf(TextLine("Arda: Take the kez beside the window", confidence = .99f)))
            val pair = Reading(listOf(TextLine("Mira: ${lines[0]}", confidence = .99f),
                TextLine("Arda: ${lines[1]}", confidence = .99f)))
            s.observe(Reading(pair.lines.take(1)), 80, true)
            s.observe(fuzzy, 90, true)
            s.observe(fuzzy, 90, true)
            assertEquals(listOf("cue0"), received)
            s.observe(fuzzy, 91, false)
            assertEquals(listOf("cue0"), received)
            s.observe(fuzzy, 92, true)
            assertEquals(listOf("cue0", "cue1"), received)
            s.interrupt()
            received.clear()
            s.observe(pair, 100, true)
            s.observe(pair, 110, true)
            assertEquals(listOf("cue0","cue1"), received)
            s.interrupt(keepVisible = true)
            s.observe(pair, 120, true)
            assertEquals(listOf("cue0","cue1"), received)
        } finally { dir.deleteRecursively() }
    }

    private fun index(cues: List<ReadyCue>) = object : ReadyCueIndex {
        override fun exact(normalized: String) = cues.filter {
            ReadyDubbingResolver.normalize(it.english) == normalized
        }.take(ReadyCueIndex.BOUND)
        override fun nearby(normalized: String, scene: String) =
            cues.filter { it.scene == scene }.take(ReadyCueIndex.BOUND)
        override fun close() {}
    }

    @Test fun indexedExactAndOcrAbstainOnAmbiguityAndWrongSpeaker() {
        val a = ReadyCue("1", "Open the iron door slowly", "TR", "a", 1, "Mira", "v", "audio",
            null, emptyList())
        val b = a.copy(id = "2", english = "Open the iron door slowly", scene = "b", character = "Arda")
        val r = ReadyDubbingResolver(listOf(a,b), index(listOf(a,b)))
        assertEquals(ReadyResolution.Ambiguous, r.resolve(a.english, 1, 1, "a"))
        assertEquals(ReadyResolution.Ambiguous, r.resolve(a.english, 1, 1, "a", "Arda", trustedOrder = 1))
        assertEquals(ReadyResolution.Ambiguous, r.resolve("Open the iron doot slowly", 1, 1, "a"))

        val single = ReadyDubbingResolver(listOf(a), index(listOf(a)))
        val hit = single.resolve("Open the iron doot slowly", 1, 1, "a", "Mira") as ReadyResolution.Hit
        assertEquals("1", hit.cue.id)
        assertTrue(single.commit(1, 1))
        assertEquals(ReadyResolution.AlreadyPlayed, single.resolve(a.english, 1, 1, "a"))
    }

    @Test fun overflowingIndexNeverMakesADuplicateFalseUnique() {
        val cues = (0..80).map {
            ReadyCue("c$it", "Look behind the other door", "TR", "s", it, "Mira", "v", "audio",
                null, emptyList())
        }
        val r = ReadyDubbingResolver(cues, index(cues))
        assertEquals(ReadyResolution.Ambiguous, r.resolve(cues.first().english, 1, 1, "s", trustedOrder = 70))
        assertEquals(ReadyResolution.Ambiguous, r.resolve("Look behinb the other door", 1, 1, "s"))
    }
}
