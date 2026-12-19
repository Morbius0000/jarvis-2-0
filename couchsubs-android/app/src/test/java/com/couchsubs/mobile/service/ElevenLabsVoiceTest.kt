// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.service

import com.couchsubs.mobile.core.ProfessionalVoice
import com.couchsubs.mobile.core.VoiceArchive
import com.couchsubs.mobile.core.VoiceFailure
import com.couchsubs.mobile.core.VoiceRequest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ElevenLabsVoiceTest {
    @get:Rule val directory = TemporaryFolder()
    private val request = VoiceRequest("Yola çıkalım.", "fixture_voice_id", "eleven_v4_turbo")
    private val pcm = ByteArray(320) { (it % 31).toByte() }

    @Test fun websocketSendsOneDialogueAndArchivesOnlyTheFinalPcm() {
        MockWebServer().use { server ->
            metadata(server)
            val submissions = AtomicInteger()
            server.enqueue(socket(submissions) { ws ->
                ws.send(JSONObject().put("audio", base64(pcm.copyOfRange(0, 101))).toString())
                ws.send("""{"is_final_audio_for_turn":true}""")
                ws.send(JSONObject().put("audio", base64(pcm.copyOfRange(101, pcm.size))).toString())
                ws.send("""{"is_final":true}""")
                ws.close(1000, null)
            })
            val session = session(server)
            assertTrue(session.enable(100))
            val wav = session.audio(request)
            assertArrayEquals(VoiceArchive.fromPcm(pcm), wav)
            assertArrayEquals(wav, session.audio(request))
            assertEquals(1, submissions.get())
            assertEquals(4, server.requestCount)
            repeat(3) { server.takeRequest(1, TimeUnit.SECONDS) }
            val upgrade = checkNotNull(server.takeRequest(1, TimeUnit.SECONDS))
            assertEquals("/v1/text-to-dialogue/stream-input?model_id=eleven_v4_turbo&output_format=pcm_16000", upgrade.path)
            assertEquals("test-key", upgrade.getHeader("xi-api-key"))
            assertFalse(session.state().uncertain)
        }
    }

    @Test fun liveChunksReachPlaybackBeforeFinalAndArchiveRemainsAtomic() {
        MockWebServer().use { server ->
            metadata(server)
            val submissions = AtomicInteger()
            val firstChunk = CountDownLatch(1)
            val receivedBeforeFinal = AtomicBoolean(false)
            val emptyBeforeFinal = AtomicBoolean(false)
            server.enqueue(socket(submissions) { ws ->
                ws.send(JSONObject().put("audio", base64(pcm.copyOfRange(0, 101))).toString())
                receivedBeforeFinal.set(firstChunk.await(5, TimeUnit.SECONDS))
                ws.send(JSONObject().put("audio", base64(pcm.copyOfRange(101, pcm.size))).put("is_final", true).toString())
                ws.close(1000, null)
            })
            val archive = VoiceArchive(directory.newFolder())
            var pending = false
            val session = ProfessionalVoice(archive, provider(server), { pending }, { pending = it; true })
            val chunks = ByteArrayOutputStream()
            assertTrue(session.enable(100))
            val wav = session.streamAudio(request, onPcm = {
                chunks.write(it)
                if (firstChunk.count > 0) {
                    emptyBeforeFinal.set(archive.read(request) == null)
                    firstChunk.countDown()
                }
            })
            assertTrue(receivedBeforeFinal.get())
            assertTrue(emptyBeforeFinal.get())
            assertArrayEquals(pcm, chunks.toByteArray())
            assertArrayEquals(VoiceArchive.fromPcm(pcm), wav)
            assertArrayEquals(wav, archive.read(request))
            session.stop()
            var cachedChunks = 0
            assertArrayEquals(wav, session.streamAudio(request, { cachedChunks++ }))
            assertEquals(0, cachedChunks)
            assertEquals(1, submissions.get())
            assertEquals(4, server.requestCount)
            assertFalse(session.state().uncertain)
        }
    }

    @Test fun disconnectAfterTextLeavesReservationAndNeverResends() {
        MockWebServer().use { server ->
            metadata(server)
            val submissions = AtomicInteger()
            server.enqueue(socket(submissions) { ws ->
                ws.send(JSONObject().put("audio", base64(pcm)).toString())
                ws.send("""{"is_final_audio_for_turn":true}""")
                ws.close(1000, null)
            })
            val session = session(server)
            assertTrue(session.enable(100))
            val chunks = ByteArrayOutputStream()
            assertNull(session.streamAudio(request, { chunks.write(it) }))
            assertArrayEquals(pcm, chunks.toByteArray())
            assertTrue(session.state().uncertain)
            assertTrue(session.state().issue.orEmpty().contains("tamamlanmadan"))
            assertNull(session.audio(request))
            assertEquals(1, submissions.get())
            assertEquals(4, server.requestCount)
        }
    }

    @Test fun handshakeDenialReturnsUnusedReservationAndShowsHttpReason() {
        MockWebServer().use { server ->
            metadata(server)
            server.enqueue(MockResponse().setResponseCode(403))
            val session = session(server)
            assertTrue(session.enable(100))
            assertNull(session.audio(request))
            assertFalse(session.state().uncertain)
            assertEquals(100, session.state().remaining)
            assertTrue(session.state().issue.orEmpty().contains("HTTP 403"))
            assertEquals(4, server.requestCount)
        }
    }

    @Test fun connectionCheckMakesOnlyGetsAndWarmQuoteRefreshesOnlyBalance() {
        MockWebServer().use { server ->
            metadata(server)
            server.enqueue(account())
            val provider = provider(server)
            assertTrue(provider.checkConnection(request).contains("doğrulandı"))
            assertTrue(provider.quote(request).credits > 0)
            val paths = List(4) {
                val received = checkNotNull(server.takeRequest(1, TimeUnit.SECONDS))
                assertEquals("GET", received.method)
                assertNull(received.getHeader("Upgrade"))
                received.path
            }
            assertEquals(listOf("/v1/user", "/v1/models", "/v1/voices/fixture_voice_id", "/v1/user"), paths)
        }
    }

    @Test fun standardRateFilterAcceptsSharedVoiceWithoutOptionalFiatRate() {
        MockWebServer().use { server ->
            server.enqueue(account())
            server.enqueue(model())
            server.enqueue(MockResponse().setBody("""{"voice_id":"fixture_voice_id","category":"professional","sharing":{"rate":0.05}}"""))
            server.enqueue(MockResponse().setBody("""{"voices":[{"voice_id":"fixture_voice_id"}],"has_more":false}"""))
            assertTrue(provider(server).checkConnection(request).contains("Standart tarife"))
            repeat(3) { server.takeRequest(1, TimeUnit.SECONDS) }
            val query = checkNotNull(server.takeRequest(1, TimeUnit.SECONDS))
            assertEquals("GET", query.method)
            assertEquals("fixture_voice_id", query.requestUrl?.queryParameter("voice_ids"))
            assertEquals("false", query.requestUrl?.queryParameter("include_custom_rates"))
        }
    }

    @Test fun customRateCannotBeMistakenForStandardOrSubmitAudio() {
        MockWebServer().use { server ->
            server.enqueue(account())
            server.enqueue(model())
            server.enqueue(MockResponse().setBody("""{"voice_id":"fixture_voice_id","category":"professional","sharing":{"rate":0.1}}"""))
            server.enqueue(MockResponse().setBody("""{"voices":[{"voice_id":"other_voice"}]}"""))
            server.enqueue(MockResponse().setBody("""{"voices":[{"voice_id":"fixture_voice_id"}]}"""))
            val session = session(server)
            assertTrue(session.enable(100))
            assertNull(session.audio(request))
            assertTrue(session.state().issue.orEmpty().contains("özel tarifeli"))
            assertEquals(0, session.state().reserved)
            assertFalse(session.state().uncertain)
            assertEquals(5, server.requestCount)
        }
    }

    @Test fun voiceHttp400UsesSafeStatusNotRawMessage() {
        MockWebServer().use { server ->
            server.enqueue(account())
            server.enqueue(model())
            server.enqueue(MockResponse().setResponseCode(400).setBody("""{"detail":{"status":"voice_not_found","message":"secret fixture"}}"""))
            val error = assertThrows(VoiceFailure::class.java) { provider(server).checkConnection(request) }
            assertTrue(error.userMessage.contains("My Voices"))
            assertTrue(error.userMessage.contains("HTTP 400"))
            assertFalse(error.userMessage.contains("secret"))
        }
    }

    @Test fun metadataErrorsIdentifyStageAndNeverUpgrade() {
        MockWebServer().use { server ->
            server.enqueue(account())
            server.enqueue(model())
            server.enqueue(MockResponse().setResponseCode(404))
            val error = assertThrows(VoiceFailure::class.java) { provider(server).checkConnection(request) }
            assertTrue(error.userMessage.contains("Voice ID"))
            assertTrue(error.userMessage.contains("HTTP 404"))
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun malformedAndPartialFramesAndProviderErrorsAreRejected() {
        val dialogue = DialogueFrames()
        assertNull(dialogue.receive("""{"audio":"AQ=="}"""))
        assertNull(dialogue.receive("""{"is_final_audio_for_turn":true}"""))
        assertThrows(VoiceFailure::class.java) { dialogue.receive("""{"is_final":true}""") }
        assertThrows(VoiceFailure::class.java) { DialogueFrames().receive("""{"audio":"##"}""") }
        val failure = assertThrows(VoiceFailure::class.java) {
            DialogueFrames().receive("""{"error":"quota_exceeded","code":4403,"message":"do not show fixture secret"}""")
        }
        assertTrue(failure.userMessage.contains("kredi"))
        assertFalse(failure.userMessage.contains("secret"))
    }

    @Test fun previewDoesNotEnableLiveAndRefusesInsufficientCredit() {
        MockWebServer().use { server ->
            metadata(server)
            server.enqueue(account())
            val submissions = AtomicInteger()
            server.enqueue(socket(submissions) { ws ->
                ws.send(JSONObject().put("audio", base64(pcm)).put("is_final", true).toString())
                ws.close(1000, null)
            })
            val session = session(server)
            assertNull(session.preview(request, 1) { true })
            assertEquals(3, server.requestCount)
            assertNotNull(session.preview(request, 100) { true })
            assertFalse(session.state().enabled)
            assertNull(session.audio(request.copy(text = "Başka bir replik.")))
            assertEquals(1, submissions.get())
            assertEquals(5, server.requestCount)
        }
    }

    @Test fun liveCreditWindowAvoidsSecondAccountGetAndKeepsArchive() {
        MockWebServer().use { server ->
            metadata(server)
            val submissions = AtomicInteger()
            server.enqueue(socket(submissions) { ws ->
                ws.send(JSONObject().put("audio", base64(pcm)).put("is_final", true).toString())
                ws.close(1000, null)
            })
            val second = request.copy(text = "İkinci replik.")
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(ws: WebSocket, text: String) {
                    val json = JSONObject(text)
                    if (json.has("inputs")) {
                        assertEquals(second.text, json.getJSONArray("inputs").getJSONObject(0).getString("text"))
                        submissions.incrementAndGet()
                    }
                    if (json.optBoolean("close_socket")) {
                        ws.send(JSONObject().put("audio", base64(pcm)).put("is_final", true).toString())
                        ws.close(1000, null)
                    }
                }
                override fun onClosing(ws: WebSocket, code: Int, reason: String) { ws.close(1000, null) }
            }))
            val session = session(server)
            assertTrue(session.enable(100))
            assertNotNull(session.audio(request))
            assertNotNull(session.audio(second))
            assertNotNull(session.audio(second))
            assertEquals(2, submissions.get())
            assertEquals(5, server.requestCount)
        }
    }

    @Test fun multiContextReusesOneSocketAndSeparatesFinalPcm() {
        MockWebServer().use { server ->
            metadata(server)
            val first = ByteArray(320) { 1 }
            val second = ByteArray(320) { 2 }
            val contexts = mutableSetOf<String>()
            val submissions = AtomicInteger()
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(ws: WebSocket, text: String) {
                    val json = JSONObject(text)
                    val id = json.getString("context_id")
                    if (json.has("voices")) assertTrue(contexts.add(id))
                    if (json.has("inputs")) submissions.incrementAndGet()
                    if (json.optBoolean("close_context")) {
                        assertTrue(contexts.contains(id))
                        val bytes = if (submissions.get() == 1) first else second
                        ws.send(JSONObject().put("context_id", id).put("audio", base64(bytes)).toString())
                        ws.send(JSONObject().put("context_id", id).put("is_final_audio_for_turn", true).toString())
                        ws.send(JSONObject().put("context_id", id).put("is_final", true).toString())
                    }
                }
                override fun onClosing(ws: WebSocket, code: Int, reason: String) { ws.close(1000, null) }
            }))
            val provider = ElevenLabsVoice({ "test-key" }, server.url("/").toString().trimEnd('/'), useMultiContext = { true })
            var pending = false
            val session = ProfessionalVoice(VoiceArchive(directory.newFolder()), provider, { pending }, { pending = it; true })
            assertTrue(session.enable(100))
            assertArrayEquals(VoiceArchive.fromPcm(first), session.audio(request))
            val next = request.copy(text = "İkinci replik.")
            assertArrayEquals(VoiceArchive.fromPcm(second), session.audio(next))
            assertArrayEquals(VoiceArchive.fromPcm(first), session.audio(request))
            assertEquals(2, submissions.get())
            assertEquals(4, server.requestCount)
            assertFalse(session.state().uncertain)
            session.stop()
        }
    }

    @Test fun warmSocketCanUpgradeBeforeAnyTextOrCreditReservation() {
        MockWebServer().use { server ->
            server.enqueue(account())
            val opened = CountDownLatch(1)
            val closed = CountDownLatch(1)
            val frames = AtomicInteger()
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(ws: WebSocket, text: String) {
                    frames.incrementAndGet()
                }

                override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                    ws.close(code, null)
                    closed.countDown()
                }
            }))
            val provider = ElevenLabsVoice({ "test-key" }, server.url("/").toString().trimEnd('/'),
                useMultiContext = { true }, warmModel = { request.modelId },
                transportMetric = { name, _ -> if (name == "WebSocket kalıcı açılış") opened.countDown() })
            val writes = AtomicInteger()
            val session = ProfessionalVoice(VoiceArchive(directory.newFolder()), provider, { false },
                {
                    writes.incrementAndGet()
                    true
                })
            assertTrue(session.enable(100))
            assertEquals("/v1/user", server.takeRequest(3, TimeUnit.SECONDS)?.path)
            assertTrue(server.takeRequest(3, TimeUnit.SECONDS)?.path.orEmpty().contains("/multi-stream-input?"))
            assertTrue(opened.await(3, TimeUnit.SECONDS))
            session.stop()
            assertTrue(closed.await(3, TimeUnit.SECONDS))
            assertEquals(0, frames.get())
            assertEquals(0, writes.get())
        }
    }

    @Test fun multiContextWrongIdNeverArchivesOrResends() {
        MockWebServer().use { server ->
            metadata(server)
            val submissions = AtomicInteger()
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(ws: WebSocket, text: String) {
                    val json = JSONObject(text)
                    if (json.has("inputs")) submissions.incrementAndGet()
                    if (json.optBoolean("close_context")) {
                        ws.send(JSONObject().put("context_id", "wrong").put("audio", base64(pcm)).put("is_final", true).toString())
                    }
                }
            }))
            val provider = ElevenLabsVoice({ "test-key" }, server.url("/").toString().trimEnd('/'), useMultiContext = { true })
            val archive = VoiceArchive(directory.newFolder())
            var pending = false
            val session = ProfessionalVoice(archive, provider, { pending }, { pending = it; true })
            assertTrue(session.enable(100))
            assertNull(session.audio(request))
            assertNull(archive.read(request))
            assertTrue(session.state().uncertain)
            assertNull(session.audio(request))
            assertEquals(1, submissions.get())
            assertEquals(4, server.requestCount)
        }
    }

    @Test fun preTextMultiHandshakeFailureFallsBackOnceWithoutSecondReservation() {
        MockWebServer().use { server ->
            metadata(server)
            server.enqueue(MockResponse().setResponseCode(503))
            val submissions = AtomicInteger()
            server.enqueue(socket(submissions) { ws ->
                ws.send(JSONObject().put("audio", base64(pcm)).put("is_final", true).toString())
                ws.close(1000, null)
            })
            val provider = ElevenLabsVoice({ "test-key" }, server.url("/").toString().trimEnd('/'), useMultiContext = { true })
            var pending = false
            val session = ProfessionalVoice(VoiceArchive(directory.newFolder()), provider, { pending }, { pending = it; true })
            assertTrue(session.enable(100))
            assertArrayEquals(VoiceArchive.fromPcm(pcm), session.audio(request))
            assertEquals(1, submissions.get())
            assertEquals(request.text.toByteArray(Charsets.UTF_8).size, session.state().reserved)
            assertFalse(session.state().uncertain)
            assertEquals(5, server.requestCount)
        }
    }

    @Test fun persistentHandshakeDenialDoesNotFallBackToStandard() {
        MockWebServer().use { server ->
            metadata(server)
            server.enqueue(MockResponse().setResponseCode(403))
            val provider = ElevenLabsVoice({ "test-key" }, server.url("/").toString().trimEnd('/'),
                useMultiContext = { true })
            var pending = false
            val voice = ProfessionalVoice(VoiceArchive(directory.newFolder()), provider, { pending }, { pending = it; true })
            assertTrue(voice.enable(100))
            assertNull(voice.audio(request))
            assertEquals(4, server.requestCount)
            assertEquals(0, voice.state().reserved)
            assertFalse(pending)
        }
    }

    @Test fun providerQuotaIdentifierAndJsonCodeAreSeparateFromSocketClose() {
        val error = assertThrows(VoiceFailure::class.java) {
            DialogueFrames().receive("""{"error":"quota_exceeded","code":1008,"message":"private payload"}""")
        }
        assertEquals("quota_exceeded", error.providerId)
        assertEquals(1008, error.jsonCode)
        assertNull(error.closeCode)
        assertFalse(error.userMessage.contains("private payload"))
    }

    private fun session(server: MockWebServer): ProfessionalVoice {
        var pending = false
        return ProfessionalVoice(
            VoiceArchive(directory.newFolder()), provider(server), { pending }, { pending = it; true },
        )
    }

    private fun provider(server: MockWebServer) = ElevenLabsVoice({ "test-key" }, server.url("/").toString().trimEnd('/'))

    private fun metadata(server: MockWebServer) {
        server.enqueue(account())
        server.enqueue(model())
        server.enqueue(MockResponse().setBody("""{"voice_id":"fixture_voice_id","category":"premade"}"""))
    }

    private fun account() = MockResponse().setBody(
        """{"subscription":{"status":"active","max_credit_limit_extension":0,"character_limit":1000,"character_count":10}}""",
    )

    private fun model() = MockResponse().setBody(
        """[{"model_id":"eleven_v4_turbo","can_do_text_to_speech":true,"languages":[{"language_id":"tr"}],"model_rates":{"character_cost_multiplier":1},"maximum_text_length_per_request":2000}]""",
    )

    private fun base64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)

    private fun socket(submissions: AtomicInteger, respond: (WebSocket) -> Unit) =
        MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            private var step = 0
            override fun onOpen(webSocket: WebSocket, response: Response) {}
            override fun onMessage(webSocket: WebSocket, text: String) {
                val json = JSONObject(text)
                when (++step) {
                    1 -> assertEquals(request.voiceId, json.getJSONArray("voices").getString(0))
                    2 -> {
                        val line = json.getJSONArray("inputs").getJSONObject(0)
                        assertEquals(request.voiceId, line.getString("voice_id"))
                        assertEquals(request.text, line.getString("text"))
                        submissions.incrementAndGet()
                    }
                    3 -> {
                        assertTrue(json.getBoolean("close_socket"))
                        respond(webSocket)
                    }
                    else -> throw AssertionError("Unexpected WebSocket message")
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }
        })
}
