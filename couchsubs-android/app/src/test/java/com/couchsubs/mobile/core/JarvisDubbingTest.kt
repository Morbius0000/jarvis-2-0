// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class JarvisDubbingTest {
    @get:Rule val folders = TemporaryFolder()

    @Test fun finishedVoicePlaysEvenIfArchiveCannotPersistAndRestartBlocksRepeat() {
        val unavailableArchive = VoiceArchive(folders.newFile())
        var pending = false
        var paid = 0
        val provider = object : ProfessionalVoiceProvider {
            override fun quote(request: VoiceRequest) = VoiceQuote(1, 100)
            override fun synthesize(request: VoiceRequest): ByteArray {
                paid++
                return ByteArray(320)
            }
        }
        val finalized = mutableSetOf<VoiceRequest>()
        fun voice() = ProfessionalVoice(unavailableArchive, provider, { pending }, { pending = it; true },
            wasFinalizedWithoutArchive = { it in finalized },
            rememberFinalizedWithoutArchive = { finalized.add(it) })
        val request = VoiceRequest("Ses tamamlandı.", "voice", "model")
        val first = voice()
        assertTrue(first.enable(10))
        assertArrayEquals(VoiceArchive.fromPcm(ByteArray(320)), first.audio(request))
        assertNull(unavailableArchive.read(request))
        assertTrue(first.state().issue.orEmpty().contains("arşiv"))
        assertFalse(pending)
        val restarted = voice()
        assertTrue(restarted.enable(10))
        assertNull(restarted.audio(request))
        assertEquals(1, paid)
    }

    @Test fun nativeTurkishBypassesTranslationAndPackAndPreservesTheSpeaker() {
        assertEquals(
            listOf(SpokenLine("Aloy: Dur!", "Dur!", "Aloy")),
            subtitle("Aloy: Dur!", native = true).lines,
        )
        assertEquals(0, subtitle("Dur!", native = true).translated)
        assertEquals(0, subtitle("Dur!", native = true).packed)
    }

    @Test fun englishUsesSelectedEngineUnlessGamePackMatches() {
        val remote = subtitle("We should leave now.", native = false)
        assertEquals(1, remote.translated)
        assertEquals("Gitmemiz gerek.", remote.lines.single().turkish)
        val packed = subtitle("We should leave now.", native = false, hasPack = true)
        assertEquals(0, packed.translated)
        assertEquals("Artık gitmeliyiz.", packed.lines.single().turkish)
    }

    @Test fun liveOptInAndCreditLimitApplyBeforePostAndArchiveSurvivesRestart() {
        val folder = folders.newFolder()
        val archive = VoiceArchive(folder)
        val provider = Fake()
        var pending = false
        fun newService() = ProfessionalVoice(VoiceArchive(folder), provider, { pending }, { pending = it; true })
        val remote = newService()
        val request = VoiceRequest("Dur!", "first-voice", "example-model")
        assertNull(remote.audio(request))
        assertEquals(0, provider.quotes)
        assertTrue(remote.enable(3))
        assertNull(remote.audio(request))
        assertEquals(0, provider.posts)
        remote.stop()
        assertTrue(remote.enable(4))
        val wav = checkNotNull(remote.audio(request))
        assertEquals(10, VoiceArchive.durationMs(wav))
        assertEquals(0, remote.state().remaining)
        assertArrayEquals(wav, remote.audio(request))
        assertArrayEquals(wav, newService().audio(request))
        assertNull(remote.audio(request.copy(voiceId = "second-voice")))
        assertEquals(1, provider.posts)
        assertFalse(archive.save(request.copy(text = "bozuk"), wav.dropLast(1).toByteArray()))
        val zip = ByteArrayOutputStream().also(archive::exportTo)
        val imported = VoiceArchive(folders.newFolder())
        assertEquals(1, imported.importFrom(ByteArrayInputStream(zip.toByteArray())))
        assertArrayEquals(wav, imported.read(request))
    }

    @Test fun simultaneousRepeatProducesOnlyOnePaidRequest() {
        val archive = VoiceArchive(folders.newFolder())
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        var pending = false
        var posts = 0
        val provider = object : ProfessionalVoiceProvider {
            override fun quote(request: VoiceRequest) = VoiceQuote(1, 100)
            override fun synthesize(request: VoiceRequest): ByteArray {
                posts++
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                return ByteArray(320)
            }
        }
        val remote = ProfessionalVoice(archive, provider, { pending }, { pending = it; true })
        val request = VoiceRequest("Dur!", "example-voice", "example-model")
        val executor = Executors.newSingleThreadExecutor()
        try {
            assertTrue(remote.enable(10))
            val first = executor.submit<ByteArray?> { remote.audio(request) }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertNull(remote.audio(request))
            release.countDown()
            assertNotNull(first.get(5, TimeUnit.SECONDS))
            assertNotNull(remote.audio(request))
            assertEquals(1, posts)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun failureLeavesDurableReservationAndPreventsRetries() {
        val archive = VoiceArchive(folders.newFolder())
        val provider = Fake().apply { fails = true }
        var pending = false
        fun service() = ProfessionalVoice(archive, provider, { pending }, { pending = it; true })
        val remote = service()
        val request = VoiceRequest("Git!", "example-voice", "example-model")
        assertTrue(remote.enable(50))
        assertNull(remote.audio(request))
        assertTrue(remote.state().uncertain)
        assertFalse(service().enable(50))
        assertNull(remote.audio(request))
        assertEquals(1, provider.posts)
    }

    @Test fun recoveryRequiresVerifiedReviewAndDoesNotRestartOrSpend() {
        var pending = true
        val provider = Fake()
        val service = ProfessionalVoice(VoiceArchive(folders.newFolder()), provider, { pending }, { pending = it; true })
        assertFalse(service.enable(100))
        assertFalse(service.recoverAfterReview { throw VoiceFailure("quota check failed") })
        assertTrue(service.state().uncertain)
        assertTrue(service.recoverAfterReview { })
        assertFalse(service.state().uncertain)
        assertFalse(service.state().enabled)
        assertEquals(0, provider.quotes)
        assertEquals(0, provider.posts)
        assertTrue(service.enable(100))
    }

    @Test fun recoveryDoesNotClearMarkerWhenPersistenceFails() {
        val service = ProfessionalVoice(VoiceArchive(folders.newFolder()), Fake(), { true }, { false })
        assertFalse(service.recoverAfterReview { })
        assertTrue(service.state().uncertain)
        assertFalse(service.enable(100))
    }

    @Test fun nativeTurkishSeparatesTwoSpeakersAndKeepsWordsUnchanged() {
        val lines = SpokenLine.nativeTurkish("Aloy: Dur!\nErend: Neden?")
        assertEquals(listOf("Aloy", "Erend"), lines.map { it.speaker })
        assertEquals(listOf("Dur!", "Neden?"), lines.map { it.turkish })
    }

    @Test fun selectedVoiceIdsMatchKnownAndUnknownCharacters() {
        val profiles = """{"first":"chosen-id","default":"default-id"}"""
        val assignments = """{"aloy":"first","":"default"}"""
        val line = SpokenLine("Aloy: Dur!", "Dur!", "Aloy")
        assertEquals("chosen-id", ProfessionalVoiceProfiles.request(line, "model", profiles, assignments)?.voiceId)
        assertEquals("default-id", ProfessionalVoiceProfiles.request(line.copy(speaker = "Erend"), "model", profiles, assignments)?.voiceId)
    }

    @Test fun differentSpeakersAndModelsHaveSeparateArchiveKeys() {
        val request = VoiceRequest("Git!", "first-voice", "first-model")
        assertEquals(3, setOf(request.archiveId, request.copy(voiceId = "other-voice").archiveId,
            request.copy(modelId = "other-model").archiveId).size)
    }

    private data class Result(val translated: Int, val packed: Int, val lines: List<SpokenLine>)

    private fun subtitle(text: String, native: Boolean, hasPack: Boolean = false): Result {
        val executor = Executors.newSingleThreadExecutor()
        val sender = object : SubtitleSender {
            override fun sendSubtitle(text: String, durationMs: Int, box: TextBox?, replaces: Boolean) {}
            override fun clear() {}
        }
        val lines = mutableListOf<SpokenLine>()
        var now = 0L
        var translated = 0
        var packed = 0
        val pipeline = SubtitlePipeline({ translated++; "Gitmemiz gerek." }, sender, { now }, executor).apply {
            nativeTurkish = { native }
            publishesTurkishSource = true
            packLookup = { packed++; if (hasPack) PackMatch("Artık gitmeliyiz.") else null }
            onPairShown = {
                lines += if (it.origin == SubtitlePipeline.NATIVE_TURKISH) SpokenLine.nativeTurkish(it.source)
                    else SpokenLine.of(it.source, it.translation)
            }
        }
        repeat(3) {
            pipeline.process(Reading.fromText(text), CropRegion().box)
            now += 120
        }
        executor.shutdown()
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        return Result(translated, packed, lines)
    }

    private class Fake : ProfessionalVoiceProvider {
        var posts = 0
        var quotes = 0
        var fails = false
        override fun quote(request: VoiceRequest): VoiceQuote {
            quotes++
            return VoiceQuote(4, 100)
        }
        override fun synthesize(request: VoiceRequest): ByteArray {
            posts++
            check(!fails)
            return ByteArray(320) { 1 }
        }
    }
}
