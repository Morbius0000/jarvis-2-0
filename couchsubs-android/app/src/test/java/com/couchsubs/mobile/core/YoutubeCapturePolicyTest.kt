// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class YoutubeCapturePolicyTest {
    private val area = CropRegion().box
    private fun caption(text: String) = Reading(text.lines().mapIndexed { index, row ->
        TextLine(row, TextBox(0.14, .44 + index * .16, .86, .58 + index * .16), confidence = .99f)
    })

    @Test fun playerControlsUseUnicodeWordBoundaries() {
        val gate = YoutubeSubtitleGate()
        assertTrue(gate.isPlayerChrome(caption("Skip ad!")))
        assertTrue(gate.isPlayerChrome(caption("AYARLAR:")))
        assertFalse(gate.isPlayerChrome(caption("Ayarlarımız doğru.")))
        assertFalse(gate.isPlayerChrome(caption("Settings2 is our test name.")))
    }

    @Test fun acceptsRealVideoUrlsAndRejectsRedirectsOrOtherHosts() {
        val canonical = "https://www.youtube.com/watch?v=AbCdef01_xY"
        for (input in listOf(canonical, "https://youtu.be/AbCdef01_xY?si=test", " https://youtube.com/shorts/AbCdef01_xY ")) {
            assertEquals(canonical, YoutubeVideoLink.canonical(input))
        }
        for (input in listOf("http://youtube.com/watch?v=AbCdef01_xY", "https://youtube.com.evil.test/watch?v=AbCdef01_xY",
            "https://evil.test@youtube.com/watch?v=AbCdef01_xY", "https://youtube.com/redirect?q=AbCdef01_xY",
            "https://youtu.be/AbCdef01_xY/more", "https://youtube.com/watch", "file:///tmp/video")) {
            assertNull(input, YoutubeVideoLink.canonical(input))
        }
    }

    @Test fun stopsForPauseAndForwardOrBackwardPositionDiscontinuity() {
        val gate = YoutubePlaybackGate()
        fun playback(position: Long, at: Long, playing: Boolean = true, video: String = "video") =
            YoutubePlaybackGate.Playback(video, position, at, 1f, playing)
        assertFalse(gate.update(playback(10_000, 0), 0).deliver)
        assertTrue(gate.update(playback(10_650, 650), 650).deliver)
        assertEquals(YoutubePlaybackGate.Decision(false, true), gate.update(playback(10_650, 700, false), 700))
        assertFalse(gate.update(playback(10_650, 900), 900).deliver)
        assertTrue(gate.update(playback(11_300, 1550), 1550).deliver)
        assertEquals(YoutubePlaybackGate.Decision(false, true), gate.update(playback(25_000, 1700), 1700))
        assertTrue(gate.update(playback(25_600, 2300), 2300).deliver)
        assertEquals(YoutubePlaybackGate.Decision(false, true), gate.update(playback(4_000, 2450), 2450))
        assertTrue(gate.update(playback(4_600, 3050), 3050).deliver)
        assertEquals(YoutubePlaybackGate.Decision(true, false), gate.update(null, 3200))
        // The projection callback owns revocation. Reset before any subsequent sharing session.
        gate.reset()
        assertEquals(YoutubePlaybackGate.Decision(false, false), gate.update(null, 3300))
        assertTrue(gate.update(null, 3900).deliver)
    }

    @Test fun missingSessionAndLivePlaybackWithoutPositionBothReachCapture() {
        val withoutSession = YoutubePlaybackGate()
        assertFalse(withoutSession.update(null, 0).deliver)
        assertTrue(withoutSession.update(null, 550).deliver)

        val live = YoutubePlaybackGate()
        fun state(time: Long, playing: Boolean) = YoutubePlaybackGate.Playback("live", -1, time, 1f, playing)
        assertFalse(live.update(state(0, true), 0).deliver)
        assertTrue(live.update(state(550, true), 550).deliver)
        assertEquals(YoutubePlaybackGate.Decision(false, true), live.update(state(700, false), 700))
        assertFalse(live.update(null, 1300).deliver)
        live.reset() // Returning from JARVIS releases the visibility hold.
        assertFalse(live.update(null, 1400).deliver)
        assertTrue(live.update(state(1950, true), 1950).deliver)
    }

    @Test fun paddedRgbaRowsAndRotationSurviveConversionBeforeOcr() {
        for ((width, height) in listOf(32 to 24, 24 to 32)) {
            val rowStride = width * 4 + 16
            val rgba = java.nio.ByteBuffer.allocate(rowStride * height + 8)
            rgba.position(8)
            for (y in 0 until height) for (x in 0 until width) {
                val at = 8 + y * rowStride + x * 4
                val gray = (x + y * 2).toByte()
                rgba.put(at, gray)
                rgba.put(at + 1, gray)
                rgba.put(at + 2, gray)
                rgba.put(at + 3, -1)
            }
            val y = ByteArray(width * height)
            assertTrue(YoutubeLuma.copy(rgba, width, height, rowStride, 4, y))
            assertEquals(8, rgba.position())
            assertEquals((width - 1 + (height - 1) * 2).toByte(), y.last())
            val roi = ByteArray(8 * 8)
            assertTrue(YoutubeLuma.copy(rgba, 8, 8, rowStride, 4, roi, left = 6, top = 10))
            val expected = ByteArray(roi.size) { i -> y[(10 + i / 8) * width + 6 + i % 8] }
            assertArrayEquals(expected, roi)
            assertFalse(YoutubeLuma.copy(rgba, 8, 8, rowStride, 4, roi, left = width + 4))
            val signature = SubtitleFrameIdentity.of(y, width, height)
            assertNotNull(signature)
            rgba.limit(rgba.limit() - 32)
            assertFalse(YoutubeLuma.copy(rgba, width, height, rowStride, 4, y))
        }
    }

    @Test fun captureFallbackFeedsEnglishAndTurkishToTheSameSpeechPipeline() {
        for (native in listOf(false, true)) {
            val playback = YoutubePlaybackGate()
            val subtitles = YoutubeSubtitleGate()
            val executor = Executors.newSingleThreadExecutor()
            var calls = 0
            val spoken = mutableListOf<SpokenLine>()
            val pipeline = SubtitlePipeline(TextTranslator { source ->
                assertEquals("We need to go now.", source)
                calls++
                "Gitmemiz gerek."
            }, object : SubtitleSender {
                override fun sendSubtitle(text: String, durationMs: Int, box: TextBox?, replaces: Boolean) {}
                override fun clear() {}
            }, executor = executor).apply {
                nativeTurkish = { native }
                liveSpeechEnabled = { true }
                onLiveSpeech = { lines, _ -> spoken.addAll(lines) }
            }
            try {
                val source = if (native) "Gitmemiz gerek." else "We need to go now."
                val rgba = java.nio.ByteBuffer.allocate(64 * 32 * 4)
                val y = ByteArray(64 * 32)
                assertTrue(YoutubeLuma.copy(rgba, 64, 32, 64 * 4, 4, y))
                for (now in 0L..900L step 150) {
                    val state = if (native) YoutubePlaybackGate.Playback("live", -1, now, 1f, true) else null
                    if (playback.update(state, now).deliver) {
                        // Supply deterministic OCR output after the capture and conversion boundary.
                        pipeline.process(subtitles.filter(caption(source), area), area)
                    }
                    executor.submit {}.get(5, TimeUnit.SECONDS)
                }
                assertEquals(if (native) 0 else 1, calls)
                assertEquals(listOf("Gitmemiz gerek."), spoken.map { it.turkish })
            } finally {
                executor.shutdownNow()
            }
        }
    }

    @Test fun ignoresStaleUnchangedPlaybackAnchorsAndWaitsForNewPlayerIdentity() {
        val gate = YoutubePlaybackGate()
        val playback = YoutubePlaybackGate.Playback("first", 1000, 40, 1f, true)
        gate.update(playback, 40)
        assertTrue(gate.update(playback, 1000).deliver)
        assertFalse(gate.update(playback, 1100).flush)
        assertEquals(YoutubePlaybackGate.Decision(false, true), gate.update(playback.copy(identity = "new"), 1300))
    }

    @Test fun rejectsVisiblePlayerControlsAndVideoTitleBeforeSubtitleAdmission() {
        val gate = YoutubeSubtitleGate()
        for (text in listOf("Skip ad", "Reklamı atla", "Sponsored", "01:25 / 05:31", "Oynatma hızı", "Kalite")) {
            assertTrue(text, gate.isPlayerChrome(caption(text)))
        }
        assertTrue(gate.isPlayerChrome(caption("My travel video"), "My travel video"))
        assertFalse(gate.isPlayerChrome(caption("We need to go."), "My travel video"))
        assertTrue(gate.filter(Reading(listOf(TextLine("Corner label", TextBox(.0, .45, .09, .65)))), area).lines.isEmpty())
    }

    @Test fun sameCaptionStaysDeduplicatedAcrossPauseAndNewDialoguePasses() {
        val gate = YoutubeSubtitleGate()
        val same = caption("We need to go now.")
        assertFalse(gate.filter(same, area).text.isEmpty())
        gate.interrupt()
        repeat(60) { assertTrue(gate.filter(same, area).lines.isEmpty()) }
        val next = caption("ARTHUR: Hold the gate.\nJOHN: Run to the boat!")
        assertEquals(listOf("ARTHUR", "JOHN"), SpokenLine.nativeTurkish(gate.filter(next, area).text).map { it.speaker })
        assertEquals(same.text, gate.filter(same, area).text)
    }

    @Test fun alternateSourceUsesTheSameRapidBufferAndThermalCadenceAtBothResolutions() {
        for ((w, h) in listOf(1920 to 1080, 1280 to 720)) {
            assertEquals(w to h, YoutubeCaptureSize.fit(w, h))
            val width = ((area.right - area.left) * w).toInt() and -2
            val height = ((area.bottom - area.top) * h).toInt() and -2
            assertTrue(width * height < SubtitleFrameIdentity.MAX_PIXELS)
            val buffer = RapidFrameBuffer<String> { a, b -> a == b }
            buffer.offer(w, 100) { "Bekle!" }
            buffer.offer(w, 150) { "Koş!" }
            assertEquals("Bekle!", buffer.take(w, 220).sample?.value)
            assertEquals("Koş!", buffer.take(w, 230).sample?.value)
            buffer.offer(w, 250) { "Eski kare" }
            assertNull(buffer.take(h, 260).sample)
        }
        assertEquals(1080 to 1920, YoutubeCaptureSize.fit(1440, 2560))
        assertEquals(0L, ReadPace.waitMs(150, 0, thermal = 0, live = true))
        assertEquals(350L, ReadPace.waitMs(150, 0, thermal = 2, live = true))
        assertEquals(850L, ReadPace.waitMs(150, 0, thermal = 3, live = true))
    }

    @Test fun thirtySecondCaptionAndBriefPauseOfferOnlyOneUtterance() {
        val executor = Executors.newSingleThreadExecutor()
        val gate = YoutubeSubtitleGate()
        var clock = 100L
        val spoken = mutableListOf<SpokenLine>()
        val pipeline = SubtitlePipeline(TextTranslator { error("Native captions bypass translation") },
            object : SubtitleSender {
                override fun sendSubtitle(text: String, durationMs: Int, box: TextBox?, replaces: Boolean) {}
                override fun clear() {}
            }, { clock }, executor).apply {
            nativeTurkish = { true }
            liveSpeechEnabled = { true }
            onLiveSpeech = { lines, _ -> spoken.addAll(lines) }
        }
        try {
            val line = caption("Gitmemiz gerek.")
            repeat(200) {
                pipeline.process(gate.filter(line, area), area)
                executor.submit {}.get(5, TimeUnit.SECONDS)
                clock += 150
            }
            assertEquals(listOf("Gitmemiz gerek."), spoken.map { it.turkish })
            gate.interrupt()
            pipeline.reset()
            pipeline.process(gate.filter(line, area), area)
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(1, spoken.size)
            pipeline.process(gate.filter(caption("Beni takip et."), area), area)
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(listOf("Gitmemiz gerek.", "Beni takip et."), spoken.map { it.turkish })
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun resetInvalidatesQueuedSpeechBeforeSwitchingSource() {
        val executor = Executors.newSingleThreadExecutor()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val spoken = mutableListOf<SpokenLine>()
        val pipeline = SubtitlePipeline(TextTranslator {
            started.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            "Bu eski replik."
        }, object : SubtitleSender {
            override fun sendSubtitle(text: String, durationMs: Int, box: TextBox?, replaces: Boolean) {}
            override fun clear() {}
        }, executor = executor).apply {
            liveSpeechEnabled = { true }
            onLiveSpeech = { lines, _ -> spoken.addAll(lines) }
        }
        try {
            pipeline.process(Reading.fromText("We need to go now."), area)
            assertTrue(started.await(5, TimeUnit.SECONDS))
            pipeline.process(Reading.fromText("Run to the boat!"), area)
            pipeline.reset()
            release.countDown()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertTrue(spoken.isEmpty())
            pipeline.nativeTurkish = { true }
            pipeline.process(Reading.fromText("Köprüye koşun!"), area)
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(listOf("Köprüye koşun!"), spoken.map { it.turkish })
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun cachedVoiceRequestUsesSameArchiveKeyAndDoesNotSpendAfterReplay() {
        val folder = java.nio.file.Files.createTempDirectory("youtube-archive").toFile()
        try {
            var pending = false
            var submissions = 0
            val voice = ProfessionalVoice(VoiceArchive(folder), object : ProfessionalVoiceProvider {
                override fun quote(request: VoiceRequest) = VoiceQuote(1, 100)
                override fun synthesize(request: VoiceRequest): ByteArray = ByteArray(320).also { submissions++ }
            }, { pending }, { pending = it; true })
            val request = VoiceRequest("Bekle!", "saved-voice", "saved-model")
            assertTrue(voice.enable(1))
            val first = voice.audio(request)
            assertNotNull(first)
            assertArrayEquals(first, voice.audio(request))
            assertEquals(1, submissions)
            assertFalse(pending)
        } finally {
            folder.deleteRecursively()
        }
    }
}
