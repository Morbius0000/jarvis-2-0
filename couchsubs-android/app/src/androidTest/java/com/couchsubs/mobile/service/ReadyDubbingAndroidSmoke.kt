// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.service

import android.app.Activity
import android.app.Instrumentation
import android.content.ContentValues
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.view.accessibility.AccessibilityNodeInfo
import com.couchsubs.mobile.Services
import com.couchsubs.mobile.core.ProfessionalVoiceProvider
import com.couchsubs.mobile.core.Reading
import com.couchsubs.mobile.core.ReadyCue
import com.couchsubs.mobile.core.ReadyDubbingResolver
import com.couchsubs.mobile.core.ReadyResolution
import com.couchsubs.mobile.core.TextLine
import com.couchsubs.mobile.core.TextBox
import com.couchsubs.mobile.core.YoutubeSubtitleGate
import com.couchsubs.mobile.core.TextTranslator
import com.couchsubs.mobile.core.VoiceQuote
import com.couchsubs.mobile.core.VoiceRequest
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject

internal class ReadyDubbingAndroidSmoke(private val instrumentation: Instrumentation) {
    private val context = instrumentation.targetContext
    private val content = context.contentResolver

    fun run() {
        val outcome = runCatching { exercise() }
        val message = outcome.fold({ "PASS: Android 14 ready dubbing SAF, offline PCM, ordering and zero paid calls" },
            { it.stackTraceToString() })
        instrumentation.finish(if (outcome.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
            Bundle().apply { putString("stream", "\n$message\n") })
    }

    fun reopen() {
        val outcome = runCatching {
            await("application startup restores selected package") {
                runCatching {
                    Services.readyPacks.state.value.selection.pack?.title == "Android 14 synthetic voices"
                }.getOrDefault(false)
            }
            val selection = Services.readyPacks.state.value.selection
            check(!selection.hybrid && !selection.invalid)
            val pack = checkNotNull(selection.pack)
            check(pack.pcm(pack.cues.first().render).isNotEmpty())
            val index = checkNotNull(selection.index)
            val first = pack.cues.first()
            check(index.exact(ReadyDubbingResolver.normalize(first.english)).any { it.id == first.id })
            check(index.exact("not present in the fixture").isEmpty())
            check(!Services.settings.experimentalReadyWarmAudio)
            verifyGroup(pack.id, ReadyDubbingResolver.normalize(first.english))
        }
        val message = outcome.fold({ "PASS: Android 14 cold start restored the selected ready dubbing pack and SQLite group" },
            { it.stackTraceToString() })
        instrumentation.finish(if (outcome.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
            Bundle().apply { putString("stream", "\n$message\n") })
    }

    private fun verifyGroup(firstId: String, sharedText: String) {
        val title = "Android 14 synthetic voices, second scene"
        val media = checkNotNull(content.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, "ready-group-${SystemClock.elapsedRealtime()}.zip")
            put(MediaStore.Downloads.MIME_TYPE, "application/zip")
        }))
        val store = Services.readyPacks
        try {
            ZipOutputStream(checkNotNull(content.openOutputStream(media))).use { writeFixture(it, title) }
            store.import(media)
            val secondId = store.state.value.installed.entries.single { it.value == title }.key
            store.setHybrid(true)
            store.selectGroup(listOf(firstId, secondId))
            val selection = store.state.value.selection
            check(!selection.hybrid && selection.members.toSet() == setOf(firstId, secondId))
            check(runCatching { store.selectGroup(listOf(firstId, firstId)) }.isFailure)
            check(store.state.value.selection === selection)
            val restored = ReadyPackStore(context).also { it.restore() }.state.value.selection
            val restoredIndex = checkNotNull(restored.index)
            restoredIndex.use {
                val matches = it.exact(sharedText)
                check(matches.size == 2 && matches.map { row -> row.scene }.distinct().size == 2)
                check(matches.all { row -> checkNotNull(restored.pack).pcm(row.render).isNotEmpty() })
                check(restored.members == selection.members && !restored.hybrid)
            }
        } finally {
            store.select(null)
            content.delete(media, null, null)
        }
    }

    private fun exercise() {
        check(Build.VERSION.SDK_INT == 34)
        val screen = instrumentation.startActivitySync(Intent(context, YoutubeStartupProbeActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as YoutubeStartupProbeActivity
        val filename = "ready-synthetic-${SystemClock.elapsedRealtime()}.zip"
        val download = checkNotNull(content.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, filename)
            put(MediaStore.Downloads.MIME_TYPE, "application/zip")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }))
        val initial = ReadyPackStore(context)
        var playback: ReadyPlayback? = null
        var completed = false
        try {
            checkNotNull(content.openOutputStream(download)).use { output ->
                ZipOutputStream(output).use { writeFixture(it) }
            }
            content.update(download, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
            instrumentation.runOnMainSync { screen.chooseZip() }
            await("document picker $filename") {
                instrumentation.uiAutomation.rootInActiveWindow?.let { choose(it, filename) } == true
            }
            await("selected SAF document URI") { screen.chosenZip != null }
            initial.import(checkNotNull(screen.chosenZip))
            check(initial.state.value.selection.id == null)
            val id = initial.state.value.installed.entries.single { it.value == "Android 14 synthetic voices" }.key
            initial.select(id)
            check(!initial.state.value.selection.hybrid)

            val bad = checkNotNull(content.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, "broken-$filename")
                put(MediaStore.Downloads.MIME_TYPE, "application/zip")
            }))
            try {
                checkNotNull(content.openOutputStream(bad)).use { it.write(byteArrayOf(1, 2, 3)) }
                check(runCatching { initial.import(bad) }.isFailure)
                check(initial.state.value.selection.id == id)
            } finally {
                content.delete(bad, null, null)
            }
            content.delete(download, null, null)
            val reopened = ReadyPackStore(context).also { it.restore() }
            val selection = reopened.state.value.selection
            val pack = checkNotNull(selection.pack)
            check(pack.id == id && !selection.hybrid)

            val providerCalls = AtomicInteger()
            val paid = object : ProfessionalVoiceProvider {
                override fun beginLiveSession() { providerCalls.incrementAndGet() }
                override fun quote(request: VoiceRequest): VoiceQuote? {
                    providerCalls.incrementAndGet()
                    return null
                }
                override fun synthesize(request: VoiceRequest): ByteArray? {
                    providerCalls.incrementAndGet()
                    return null
                }
            }
            val translationCalls = AtomicInteger()
            val order = CopyOnWriteArrayList<Int>()
            val heard = CopyOnWriteArrayList<Int>()
            val outcomes = CopyOnWriteArrayList<ReadyResolution>()
            val failures = CopyOnWriteArrayList<String>()
            val dubber = PhoneDubber(context, paid)
            val player = ReadyPlayback(reopened, { dubber }, dubber::stop,
                shown = { _, hit, _ -> order.add(hit.cue.order) },
                translated = { error("Unexpected live translation") },
                played = { heard.add(it.cue.order) }, failed = { failures.add(it) }, diagnosed = { outcomes.add(it) })
            playback = player
            player.translator = TextTranslator {
                translationCalls.incrementAndGet()
                error("Unexpected translation request")
            }
            player.refresh(selection)
            shell("svc wifi disable")
            shell("svc data disable")
            val session = player.session
            val cues = pack.cues
            val youtubeGate = YoutubeSubtitleGate()
            val crops = listOf(TextBox(.02, .20, .36, .48), TextBox(.15, .18, .83, .39))
            var capturedAt = com.couchsubs.mobile.core.monotonicClock()
            fun show(vararg rows: ReadyCue) {
                val text = rows.mapIndexed { index, cue ->
                    TextLine("${cue.character}: ${cue.english}", TextBox(.13, .21 + index * .29, .87, .43 + index * .29), confidence = .99f)
                }
                val crop = crops[(rows.first().order / 2) % crops.size]
                val accepted = youtubeGate.filter(Reading(text), crop, maxLines = 4, knownLocalCue = session::matchesYoutube)
                check(accepted.lines.size == rows.size) { "Known cues disappeared in the selected capture region" }
                capturedAt = maxOf(capturedAt, com.couchsubs.mobile.core.monotonicClock())
                session.observe(accepted, capturedAt++, fresh = true, youtube = true)
            }

            val expired = CountDownLatch(1)
            check(dubber.enqueueReady(pack.assets.getValue(cues[0].render),
                com.couchsubs.mobile.core.monotonicClock() - 5_000L, { true },
                { error("Expired ready line must not load PCM") }, { error("Expired line is not corrupt") },
                onPlayed = { error("Expired line must not play") }, onStale = { expired.countDown() }))
            check(expired.await(2, TimeUnit.SECONDS)) { "Expired ready WAV was not diagnosed" }

            val blocked = CountDownLatch(1)
            val entered = CountDownLatch(1)
            val diagnostics = com.couchsubs.mobile.core.ReadyDiagnostics
            diagnostics.reset()
            try {
                val asset = pack.assets.getValue(cues[0].render)
                fun trace() = diagnostics.audio(cues[0].id, cues[0].order, capturedAt, null)
                check(dubber.enqueueReady(asset, capturedAt, { true }, {
                    entered.countDown()
                    check(blocked.await(5, TimeUnit.SECONDS))
                    pack.pcm(cues[0].render)
                }, {}, trace = trace()))
                check(entered.await(3, TimeUnit.SECONDS))
                await("first ready cue reaches the serial worker") {
                    diagnostics.report().contains("queue_wait n=1 ")
                }
                repeat(32) {
                    check(dubber.enqueueReady(asset, capturedAt, { true }, { pack.pcm(cues[0].render) }, {},
                        trace = trace()))
                }
                show(cues[0])
                check(order.isEmpty() && translationCalls.get() == 0 && providerCalls.get() == 0)
                check(failures == listOf("queue")) { "Incorrect ready queue diagnostic $failures" }
                check(diagnostics.report().lineSequence().any { it == "pending=33" })
                dubber.stop("seek_or_player")
                val stopped = diagnostics.report().lineSequence().toSet()
                check("pending=0" in stopped && "cancelled_seek_or_player=32" in stopped &&
                    "cancelled_seek_or_player_running=1" in stopped && "failure_playback=0" in stopped)
            } finally {
                session.interrupt()
                blocked.countDown()
            }

            for (pair in cues.take(20).chunked(2)) {
                show(*pair.toTypedArray())
                show(*pair.toTypedArray())
            }
            check(order == (0..19).toList()) { "Rapid OCR order $order" }
            await("20 offline PCM lines", 20_000) { heard.size == 20 }
            check(heard == order)

            for (pair in cues.drop(20).chunked(2)) show(*pair.toTypedArray())
            check(order == (0..29).toList()) { "Collision groups changed order $order" }
            await("collision groups finish playing") { heard.size == 30 }
            session.observe(Reading(listOf(TextLine("Ada: This request is outside the fixture.", confidence = .99f))),
                capturedAt++, fresh = true, youtube = true)
            session.observe(Reading(listOf(TextLine("Ada: This request is outside the fixture.", confidence = .99f))),
                capturedAt++, fresh = true, youtube = true)
            check(translationCalls.get() == 0 && providerCalls.get() == 0)

            // Two distinct OCR views confirm the same-scene backward seek.
            val before = session.epoch
            show(cues[0])
            check(order.size == 30)
            show(cues[0])
            check(order.last() == 0 && session.epoch > before)
            await("seek PCM") { heard.size == 31 }
            session.interrupt(keepVisible = true)
            show(cues[0])
            check(order.size == 31)
            repeat(2) { session.observe(Reading.Empty, capturedAt++, fresh = true) }
            show(cues[0])
            await("reappearing PCM") { heard.size == 32 }
            session.interrupt()
            capturedAt = com.couchsubs.mobile.core.monotonicClock()
            val first = cues.first()
            val words = first.english.split(' ')
            val prefix = words.take(4).joinToString(" ")
            val suffix = words.drop(4).joinToString(" ")
            for ((index, fragment) in listOf(prefix, suffix).withIndex()) {
                val raw = Reading(listOf(TextLine(fragment, TextBox(.11, .24, .82, .46), confidence = .99f)))
                val accepted = youtubeGate.filter(raw, crops[0], knownLocalCue = session::matchesYoutube)
                check(accepted.lines.size == 1)
                session.observe(accepted, capturedAt + index * 190L, fresh = true, youtube = true)
                if (index == 0) check(order.size == 32 && heard.size == 32)
            }
            capturedAt += 200
            await("exact split cue plays local PCM") { heard.size == 33 }
            check(heard.last() == first.order && outcomes.any { it is ReadyResolution.Hit } &&
                outcomes.any { it === ReadyResolution.Miss })
            session.interrupt()
            val missing = cues[28]
            val target = File(context.noBackupFilesDir, "ready-dubbing/$id/${pack.assets.getValue(missing.render).sha}.wav")
            val wav = target.readBytes()
            check(target.delete())
            try {
                show(missing)
                await("missing WAV fails closed") { reopened.state.value.selection.invalid }
                check(ReadyPackStore(context).also { it.restore() }.state.value.selection.invalid)
                check(heard.size == 33 && providerCalls.get() == 0 && translationCalls.get() == 0)
                check(failures == listOf("queue", "media")) { "Incorrect ready media diagnostic $failures" }
            } finally {
                target.writeBytes(wav)
            }
            completed = true
        } finally {
            playback?.close()
            if (!completed) initial.select(null)
            content.delete(download, null, null)
            shell("svc wifi enable")
            shell("svc data enable")
            instrumentation.runOnMainSync { screen.finish() }
        }
    }

    private fun choose(node: AccessibilityNodeInfo, filename: String): Boolean {
        if (node.packageName?.toString()?.endsWith("documentsui") != true) return false
        if (node.text?.toString() == filename || node.contentDescription?.toString() == filename) {
            var target: AccessibilityNodeInfo? = node
            while (target != null) {
                if (target.isClickable && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                target = target.parent
            }
        }
        return (0 until node.childCount).any { node.getChild(it)?.let { child -> choose(child, filename) } == true }
    }

    private fun await(description: String, timeoutMs: Long = 12_000, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out: $description" }
            SystemClock.sleep(50)
        }
    }

    private fun shell(command: String) {
        instrumentation.uiAutomation.executeShellCommand(command).use { descriptor ->
            android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes() }
        }
    }

    private fun writeFixture(zip: ZipOutputStream, title: String = "Android 14 synthetic voices") {
        val assets = JSONObject()
        val cues = JSONArray()
        val repeats = mapOf(2 to 2, 7 to 2, 9 to 9, 14 to 9, 16 to 16, 21 to 16, 24 to 24, 29 to 24)
        for (index in 0..29) {
            val samples = 3528
            val pcm = ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".toByteArray()).putInt(36 + samples * 2).put("WAVEfmt ".toByteArray())
                .putInt(16).putShort(1).putShort(1).putInt(44100).putInt(88200)
                .putShort(2).putShort(16).put("data".toByteArray()).putInt(samples * 2)
            repeat(samples) { pcm.putShort(if ((it / (58 + index)) % 2 == 0) 4096 else -4096) }
            val bytes = pcm.array()
            val path = "playback-wav/fixture-$index.wav"
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            val wave = JSONObject().put("path", path).put("sha256", hash).put("length_bytes", bytes.size)
                .put("sample_rate_hz", 44100).put("sample_count", samples)
            val english = "The fixture subtitle number ${repeats[index] ?: index} is on screen."
            val turkish = "Deneme repliği $index."
            assets.put("wave-$index", JSONObject().put("voice_id", "local").put("spoken_turkish", turkish)
                .put("playback_wav", wave))
            cues.put(JSONObject().put("line_id", "cue-$index").put("english_original", english)
                .put("ocr_key", ReadyDubbingResolver.normalize(english)).put("turkish", turkish).put("scene", "test")
                .put("source_order", index).put("character", if (index % 2 == 0) "Ada" else "Deniz")
                .put("voice_id", "local").put("render_ref", "wave-$index").put("wav", wave)
                .put("predecessor_id", if (index == 0) JSONObject.NULL else "cue-${index - 1}")
                .put("prefetch_candidates", JSONArray((index + 1..minOf(29, index + 3)).map { "cue-$it" })))
            zip.putNextEntry(ZipEntry(path))
            zip.write(bytes)
            zip.closeEntry()
        }
        zip.putNextEntry(ZipEntry("manifest.json"))
        zip.write(JSONObject().put("schema", "jarvis.ready-dubbing.1").put("title", title)
            .put("assets", assets).put("cues", cues).toString().toByteArray())
        zip.closeEntry()
    }
}
