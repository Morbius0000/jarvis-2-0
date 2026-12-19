// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.remoteplay

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.view.WindowManager
import com.couchsubs.mobile.core.YoutubeCaptureSize
import com.couchsubs.mobile.core.YoutubePlaybackGate
import com.couchsubs.mobile.core.YoutubeLuma
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Used only to authorize reads of the selected player's public MediaSession. No notifications are read or stored. */
class YoutubePlaybackAccess : NotificationListenerService() {
    companion object {
        fun granted(context: Context): Boolean =
            android.os.Build.VERSION.SDK_INT >= 34 && context.getSystemService(NotificationManager::class.java)
                .isNotificationListenerAccessGranted(ComponentName(context, YoutubePlaybackAccess::class.java))
    }
}

internal class YoutubeFrameSource(
    private val context: Context,
    private val resultCode: Int,
    private val consent: Intent,
    private val playerPackage: String,
    private val onFrame: (VideoFrame) -> Unit,
    private val onPreview: (VideoFrame) -> Unit,
    private val onInterrupted: () -> Unit,
    private val onStatus: (Status) -> Unit,
    private val onTitle: (String?) -> Unit,
    private val onEnded: (Failure) -> Unit,
    private val sampleInterval: () -> Long,
) : FrameSource {
    enum class Status(val admitsOcr: Boolean = false) {
        WAITING, NO_IMAGES, INVALID_IMAGE, HIDDEN, JARVIS_VISIBLE, PAUSED,
        READING(true), READING_WITHOUT_PLAYBACK(true), BLACK_IMAGE(true),
    }
    enum class Failure { REVOKED, PROJECTION, DISPLAY, RESIZE, DELIVERY }

    private val thread = HandlerThread("JARVIS screen capture").apply { start() }
    private val handler = Handler(thread.looper)
    private val closed = AtomicBoolean()
    private val count = AtomicLong()
    private val playback = YoutubePlaybackGate()
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var gray: ByteBuffer? = null
    private var visible = true
    private var lastSample = 0L
    private var lastPreview = 0L
    private var lastImage = 0L
    private var visibleSince = 0L
    private var invalidImage = false
    private var darkSince: Long? = null
    private var status: Status? = null
    private var playbackKnown = false
    private var lastPlaybackPoll = -250L
    private var deliver = false
    @Volatile private var userPaused = false
    @Volatile private var jarvisVisible = true
    override val framesReceived: Long get() = count.get()

    private val callback = object : MediaProjection.Callback() {
        override fun onStop() = endFromSystem(Failure.REVOKED)
        override fun onCapturedContentResize(width: Int, height: Int) {
            if (closed.get() || width <= 0 || height <= 0) return
            val (w, h) = YoutubeCaptureSize.fit(width, height)
            if (reader?.let { it.width == w && it.height == h } == true) return
            interrupt()
            runCatching { resize(w, h) }.onFailure { fail(Failure.RESIZE, it) }
        }

        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            visible = isVisible
            if (!isVisible) interrupt()
            else visibleSince = SystemClock.elapsedRealtime()
            pollPlayback(force = true)
        }
    }

    // Check even when no new image is delivered (paused streaming, app switch, or display off).
    private val playbackMonitor = object : Runnable {
        override fun run() {
            if (closed.get()) return
            pollPlayback()
            handler.postDelayed(this, 250)
        }
    }

    override fun start() {
        handler.post {
            if (closed.get()) return@post
            if (Build.VERSION.SDK_INT < 34) {
                endFromSystem(Failure.PROJECTION)
                return@post
            }
            var failure = Failure.PROJECTION
            runCatching {
                val media = context.getSystemService(MediaProjectionManager::class.java)
                    .getMediaProjection(resultCode, consent) ?: error("MediaProjection consent unavailable")
                projection = media
                media.registerCallback(callback, handler)
                failure = Failure.DISPLAY
                val bounds = context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
                val (w, h) = YoutubeCaptureSize.fit(bounds.width(), bounds.height())
                val source = imageReader(w, h).also { reader = it }
                display = media.createVirtualDisplay("JARVIS YouTube", w, h, density(),
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, source.surface, null, handler)
                    ?: error("Virtual display unavailable")
                visibleSince = SystemClock.elapsedRealtime()
                handler.post(playbackMonitor)
            }.onFailure { fail(failure, it) }
        }
    }

    fun setPaused(paused: Boolean) {
        userPaused = paused
        handler.post { if (!closed.get()) pollPlayback(force = true) }
    }

    fun setJarvisVisible(isVisible: Boolean) {
        jarvisVisible = isVisible
        handler.post {
            if (closed.get()) return@post
            if (!isVisible) visibleSince = SystemClock.elapsedRealtime()
            pollPlayback(force = true)
        }
    }

    private fun density() = context.resources.displayMetrics.densityDpi

    private fun imageReader(w: Int, h: Int) =
        ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2).apply {
            setOnImageAvailableListener(::onImage, handler)
        }

    private fun resize(w: Int, h: Int) {
        val active = display ?: return
        val next = imageReader(w, h)
        val old = reader
        try {
            active.surface = null
            active.resize(w, h, density())
            active.surface = next.surface
            reader = next
            gray = null
            invalidImage = false
            darkSince = null
            lastImage = 0
            visibleSince = SystemClock.elapsedRealtime()
        } catch (error: RuntimeException) {
            next.close()
            throw error
        }
        old?.close()
    }

    private fun report(next: Status) {
        if (status == next) return
        status = next
        android.util.Log.i(TAG, "Capture status: $next, acquired=$framesReceived")
        onStatus(next)
    }

    private fun pollPlayback(force: Boolean = false) {
        if (display == null) return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastPlaybackPoll < 250L) return
        lastPlaybackPoll = now
        if (!visible || jarvisVisible || userPaused) {
            if (deliver) interrupt()
            else playback.reset()
            report(when {
                userPaused -> Status.PAUSED
                jarvisVisible -> Status.JARVIS_VISIBLE
                else -> Status.HIDDEN
            })
            return
        }
        val state = runCatching {
            val sessions = context.getSystemService(MediaSessionManager::class.java)
                .getActiveSessions(ComponentName(context, YoutubePlaybackAccess::class.java))
            val player = sessions.singleOrNull { it.packageName == playerPackage } ?: return@runCatching null
            val state = player.playbackState ?: return@runCatching null
            val metadata = player.metadata
            val title = metadata?.description?.title?.toString()
            onTitle(title)
            val mediaId = metadata?.description?.mediaId ?: title
            val advert = metadata?.getLong("android.media.metadata.ADVERTISEMENT") == 1L
            if (!advert && state.state == PlaybackState.STATE_NONE) return@runCatching null
            YoutubePlaybackGate.Playback(player.sessionToken to mediaId, state.position,
                state.lastPositionUpdateTime, state.playbackSpeed,
                !advert && state.state == PlaybackState.STATE_PLAYING)
        }.getOrNull()
        playbackKnown = state != null
        val next = playback.update(state, now)
        if (next.flush) onInterrupted()
        deliver = next.deliver
        report(when {
            invalidImage -> Status.INVALID_IMAGE
            (deliver || lastImage == 0L) && now - maxOf(visibleSince, lastImage) >= IMAGE_TIMEOUT_MS -> Status.NO_IMAGES
            lastImage == 0L -> Status.WAITING
            !deliver -> Status.PAUSED
            darkSince?.let { now - it >= 2000 } == true -> Status.BLACK_IMAGE
            playbackKnown -> Status.READING
            else -> Status.READING_WITHOUT_PLAYBACK
        })
    }

    private fun interrupt() {
        deliver = false
        playback.reset()
        onInterrupted()
    }

    private fun onImage(source: ImageReader) {
        if (closed.get() || source !== reader) return
        val captureStart = System.nanoTime()
        val image = try {
            source.acquireLatestImage()
        } catch (error: RuntimeException) {
            invalidImage = true
            pollPlayback(force = true)
            return
        } ?: return
        val observed = com.couchsubs.mobile.core.monotonicClock()
        val acquisitionNanos = System.nanoTime() - captureStart
        image.use {
            count.incrementAndGet()
            val now = SystemClock.elapsedRealtime()
            lastImage = now
            if (!visible || jarvisVisible) return
            pollPlayback()
            val interval = sampleInterval()
            val sample = deliver && !userPaused && now - lastSample >= interval
            val preview = now - lastPreview >= maxOf(250L, interval)
            if (!sample && !preview) return

            val frame = luminance(it, preview, observed, acquisitionNanos)
            if (frame == null) {
                invalidImage = true
                pollPlayback(force = true)
                return
            }
            if (invalidImage) {
                invalidImage = false
                pollPlayback(force = true)
            }
            try {
                if (preview && !jarvisVisible && !closed.get()) {
                    lastPreview = now
                    val luma = frame.buffer.array()
                    val black = luma.indices.step(maxOf(1, luma.size / 256)).all { (luma[it].toInt() and 255) <= 3 }
                    darkSince = if (black) darkSince ?: now else null
                    onPreview(frame)
                }
                if (sample && deliver && !userPaused && !jarvisVisible && !closed.get()) {
                    lastSample = now
                    onFrame(frame)
                }
            } catch (error: RuntimeException) {
                fail(Failure.DELIVERY, error)
            }
        }
    }

    private val emptyLuma = ByteBuffer.allocate(0)

    private fun luminance(image: Image, full: Boolean, observed: Long, acquisitionNanos: Long): VideoFrame? {
        val conversionStarted = System.nanoTime()
        val plane = image.planes.firstOrNull() ?: return null
        val w = image.width
        val h = image.height
        if (!full) {
            return VideoFrame(emptyLuma, w, h, w, source = "YouTube", observedAt = observed,
                captureNanos = acquisitionNanos + System.nanoTime() - conversionStarted,
                copyLumaRegion = { left, top, width, height, output ->
                    YoutubeLuma.copy(plane.buffer, width, height, plane.rowStride, plane.pixelStride, output, left, top)
                })
        }
        val buffer = gray?.takeIf { it.capacity() == w * h } ?: ByteBuffer.allocate(w * h).also { gray = it }
        if (!YoutubeLuma.copy(plane.buffer, w, h, plane.rowStride, plane.pixelStride, buffer.array())) return null
        return VideoFrame(buffer, w, h, w, source = "YouTube", observedAt = observed,
            captureNanos = acquisitionNanos + System.nanoTime() - conversionStarted)
    }

    private fun fail(stage: Failure, error: Throwable) {
        android.util.Log.w(TAG, "Capture failed at $stage (${error.javaClass.simpleName})")
        endFromSystem(stage)
    }

    private fun endFromSystem(stage: Failure) {
        if (!closed.compareAndSet(false, true)) return
        release()
        onEnded(stage)
    }

    private companion object {
        const val TAG = "YoutubeFrameSource"
        const val IMAGE_TIMEOUT_MS = 6000L
    }

    override fun dispose() {
        if (closed.compareAndSet(false, true)) handler.post { release() }
    }

    private fun release() {
        handler.removeCallbacksAndMessages(null)
        runCatching { display?.release() }
        display = null
        runCatching { reader?.close() }
        reader = null
        projection?.let {
            runCatching { it.unregisterCallback(callback) }
            runCatching { it.stop() }
        }
        projection = null
        gray = null
        thread.quitSafely()
    }
}
