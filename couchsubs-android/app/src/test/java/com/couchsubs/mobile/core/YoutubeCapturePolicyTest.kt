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

    @Test fun visualSeekControlsFlushOnceAndWaitForAStableReturn() {
        val gate = YoutubeSubtitleGate()
        val line = caption("We need to go now.")
        val admitted = YoutubeSubtitleGate.PlayerFrame.CAPTIONS
        val interrupted = YoutubeSubtitleGate.PlayerFrame.INTERRUPT
        val held = YoutubeSubtitleGate.PlayerFrame.HOLD
        assertEquals(admitted, gate.playerFrame(line, 0))
        assertEquals(line.text, gate.filter(line, area).text)

        assertEquals(interrupted, gate.playerFrame(caption("01:20 / 05:00"), 250))
        gate.interrupt()
        assertEquals(held, gate.playerFrame(caption("+10 seconds"), 400))
        assertEquals(held, gate.playerFrame(line, 550))
        assertEquals(held, gate.playerFrame(caption("01:30 / 05:00"), 700))
        assertEquals(held, gate.playerFrame(line, 800))
        assertEquals(admitted, gate.playerFrame(line, 1150))
        assertEquals("", gate.filter(line, area).text)
        val next = caption("The boat is ready.")
        assertEquals(next.text, gate.filter(next, area).text)

        assertEquals(interrupted, gate.playerFrame(caption("00:15 / 05:00"), 1400))
        gate.interrupt()
        assertEquals(held, gate.playerFrame(caption("−10 saniye"), 1450))
        assertEquals(held, gate.playerFrame(line, 1600))
        assertEquals(admitted, gate.playerFrame(line, 1950))
        assertEquals(line.text, gate.filter(line, area).text)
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

    @Test fun projectionOcrFeedsEnglishAndTurkishToTheSameSpeechPipeline() {
        for (native in listOf(false, true)) {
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
                    val reading = caption(source)
                    if (subtitles.playerFrame(reading, now) == YoutubeSubtitleGate.PlayerFrame.CAPTIONS)
                        pipeline.process(subtitles.filter(reading, area), area)
                    executor.submit {}.get(5, TimeUnit.SECONDS)
                }
                assertEquals(if (native) 0 else 1, calls)
                assertEquals(listOf("Gitmemiz gerek."), spoken.map { it.turkish })
            } finally {
                executor.shutdownNow()
            }
        }
    }

    @Test fun rejectsVisiblePlayerControlsButKeepsDialogueWithATime() {
        val gate = YoutubeSubtitleGate()
        for (text in listOf("Skip ad", "Reklamı atla", "Sponsored", "01:25 / 05:31", "Oynatma hızı",
                "Kalite", "Duraklat", "Seek backward")) {
            assertTrue(text, gate.isPlayerChrome(caption(text)))
        }
        assertFalse(gate.isPlayerChrome(caption("We need to go at 09:30.")))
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
