// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class LiveSpeechPipelineTest {
    private class Replay : AutoCloseable {
        private val executor = Executors.newSingleThreadExecutor()
        var now = 100L
        val spoken = mutableListOf<SpokenLine>()
        val shown = mutableListOf<ShownPair>()
        val translated = mutableListOf<String>()
        var dropped = 0
        val pipeline = SubtitlePipeline(
            TextTranslator { source -> translated.add(source); "Türkçe ${translated.size}." },
            object : SubtitleSender {
                override fun sendSubtitle(text: String, durationMs: Int, box: TextBox?, replaces: Boolean) {}
                override fun clear() {}
            },
            { now },
            executor,
        ).apply {
            liveSpeechEnabled = { true }
            onDubbingTranslationDrop = { dropped += it }
            onLiveSpeech = { lines, _ -> spoken.addAll(lines) }
            onPairShown = { shown.add(it) }
        }

        fun blockWorker(): CountDownLatch {
            val release = CountDownLatch(1)
            executor.execute { check(release.await(5, TimeUnit.SECONDS)) }
            return release
        }

        fun frame(text: String, settle: Boolean = true) {
            pipeline.process(Reading.fromText(text), CropRegion().box, capturedAt = now)
            if (settle) flush()
            now += 150L
        }

        fun flush() {
            executor.submit {}.get(5, TimeUnit.SECONDS)
        }

        override fun close() {
            executor.shutdownNow()
        }
    }

    @Test fun twelveFastNativeLinesKeepTheirSpeakerAndOrder() {
        Replay().use { r ->
            r.pipeline.nativeTurkish = { true }
            val texts = listOf("Kapıyı tut.", "Tekneye koş!", "Erzak lazım.", "Çatılara dikkat.",
                "Gölgede kal.", "Yan kapıyı kullan.", "Bizi takip eden yok.", "Yükseğe çık.",
                "Işığı söndür.", "Köprüyü geç.", "Silahı bırak.", "Yola devam et.")
            texts.forEachIndexed { i, line ->
                r.frame("${if (i % 2 == 0) "ARTHUR" else "JOHN"}: $line")
            }
            assertEquals(texts, r.spoken.map { it.turkish })
            assertEquals(texts.indices.map { if (it % 2 == 0) "ARTHUR" else "JOHN" }, r.spoken.map { it.speaker })
        }
    }

    @Test fun packedLineAndInterjectionPreserveOlderTranslationsAndSpeechOrder() {
        Replay().use { r ->
            r.pipeline.packLookup = { if (it == "Everything is ready.") PackMatch("Her şey hazır.") else null }
            val release = r.blockWorker()
            for (line in listOf("Hold the gate.", "Run to the boat!", "We need supplies.", "Hey!", "Everything is ready.")) {
                r.frame(line, settle = false)
            }
            release.countDown()
            r.flush()
            assertEquals(listOf("Hold the gate.", "Run to the boat!", "We need supplies."), r.translated)
            assertEquals(listOf("Türkçe 1.", "Türkçe 2.", "Türkçe 3.", "Her şey hazır."), r.spoken.map { it.turkish })
            assertEquals(listOf("Hey!", "Her şey hazır."), r.shown.map { it.translation })
            assertEquals(0, r.dropped)
        }
    }

    @Test fun packedAudioCanPreloadWhileEightLiveLinesRetainTheirOrder() {
        Replay().use { r ->
            val lines = listOf("Hold the gate.", "Run to the boat!", "We need supplies.",
                "Watch the rooftops.", "Stay in the shadows.", "Take the side entrance.",
                "Nobody is following us.", "Get to higher ground.")
            val prepared = mutableListOf<SpokenLine>()
            r.pipeline.packLookup = { if (it == "Everything is ready.") PackMatch("Her şey hazır.") else null }
            r.pipeline.onPrepareSpeech = { prepared.addAll(it) }
            val release = r.blockWorker()
            (lines + "Everything is ready.").forEach { r.frame(it, settle = false) }
            assertEquals(listOf("Her şey hazır."), prepared.map { it.turkish })
            assertTrue(r.spoken.isEmpty())
            release.countDown()
            r.flush()
            assertEquals(lines, r.translated)
            assertEquals((1..8).map { "Türkçe $it." } + "Her şey hazır.", r.spoken.map { it.turkish })
            assertEquals(0, r.dropped)
        }
    }

    @Test fun lateSpeakerUpdatesDisplayWithoutRepeatingSpeech() {
        Replay().use { r ->
            r.frame("We need to go now.")
            r.frame("JASON: We need to go now.")
            r.frame("JASON: We need to go now.")
            assertEquals(1, r.translated.size)
            assertEquals(1, r.spoken.size)
            assertEquals(2, r.shown.size)
            assertTrue(r.shown.last().displayOnly)
        }
    }

    @Test fun sameSentenceAfterARealGapCanPlayAgain() {
        Replay().use { r ->
            r.pipeline.nativeTurkish = { true }
            repeat(30) { r.frame("Gitmemiz gerek.") }
            assertEquals(1, r.spoken.size)
            repeat(20) { r.frame("") }
            r.frame("Gitmemiz gerek.")
            assertEquals(2, r.spoken.size)
        }
    }

    @Test fun liveSpeechKeepsNamedCharactersWithHiddenDisplayNames() {
        Replay().use { r ->
            r.pipeline.showSpeakerNames = { false }
            val source = "ARTHUR: Hold the gate.\nJOHN: Run to the boat!"
            r.frame(source)
            assertEquals(listOf("Hold the gate.", "Run to the boat!"), r.translated)
            assertEquals(listOf("ARTHUR", "JOHN"), r.spoken.map { it.speaker })
            assertEquals(listOf("Türkçe 1.", "Türkçe 2."), r.spoken.map { it.turkish })
            assertTrue(r.shown.single().translation.contains("Türkçe 2."))
            assertFalse(r.shown.single().translation.contains("JOHN"))
        }
    }

    @Test fun queuedLinesThatExpireAreNotTranslatedOrOfferedToVoice() {
        Replay().use { r ->
            val release = r.blockWorker()
            r.frame("Hold the gate.", settle = false)
            r.frame("Run to the boat!", settle = false)
            r.now += LiveDubbingPolicy.MAX_UNSUBMITTED_AGE_MS
            release.countDown()
            r.flush()
            assertTrue(r.translated.isEmpty())
            assertTrue(r.spoken.isEmpty())
            assertEquals(2, r.dropped)
        }
    }

    @Test fun deadlineAfterQuoteDoesNotReserveOrSynthesize() {
        val folder = java.nio.file.Files.createTempDirectory("jarvis-deadline").toFile()
        try {
            var pending = false
            var submitted = 0
            var valid = true
            val provider = object : ProfessionalVoiceProvider {
                override fun quote(request: VoiceRequest): VoiceQuote {
                    valid = false
                    return VoiceQuote(1, 100)
                }
                override fun synthesize(request: VoiceRequest): ByteArray {
                    submitted++
                    return ByteArray(320)
                }
            }
            val service = ProfessionalVoice(VoiceArchive(folder), provider, { pending }, { pending = it; true })
            assertTrue(service.enable(100))
            assertNull(service.audio(VoiceRequest("Bekle!", "voice", "model"), maySubmit = { valid }))
            assertEquals(0, submitted)
            assertFalse(pending)
            assertFalse(service.state().uncertain)
        } finally {
            folder.deleteRecursively()
        }
    }
}
