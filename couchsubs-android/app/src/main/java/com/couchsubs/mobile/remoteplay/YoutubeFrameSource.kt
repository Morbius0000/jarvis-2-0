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
    private val onReady: (Boolean) -> Unit,
    private val onTitle: (String?) -> Unit,
    private val onEnded: () -> Unit,
    private val sampleInterval: () -> Long,
) : FrameSource {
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
    private var lastPlaybackPoll = -250L
    private var deliver = false
    @Volatile private var userPaused = false
    override val framesReceived: Long get() = count.get()

    private val callback = object : MediaProjection.Callback() {
        override fun onStop() = endFromSystem()
        override fun onCapturedContentResize(width: Int, height: Int) {
            if (closed.get() || width <= 0 || height <= 0) return
            val (w, h) = YoutubeCaptureSize.fit(width, height)
            if (reader?.let { it.width == w && it.height == h } == true) return
            interrupt()
            runCatching { resize(w, h) }.onFailure { endFromSystem() }
        }

        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            visible = isVisible
            if (!isVisible) interrupt()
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
                endFromSystem()
                return@post
            }
            runCatching {
                val media = context.getSystemService(MediaProjectionManager::class.java)
                    .getMediaProjection(resultCode, consent) ?: error("MediaProjection consent unavailable")
                projection = media
                media.registerCallback(callback, handler)
                val bounds = context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
                val (w, h) = YoutubeCaptureSize.fit(bounds.width(), bounds.height())
                val source = imageReader(w, h).also { reader = it }
                display = media.createVirtualDisplay("JARVIS YouTube", w, h, density(),
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, source.surface, null, handler)
                    ?: error("Virtual display unavailable")
                handler.post(playbackMonitor)
            }.onFailure { endFromSystem() }
        }
    }

    fun setPaused(paused: Boolean) {
        userPaused = paused
        handler.post { if (!closed.get()) pollPlayback(force = true) }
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
        } catch (error: RuntimeException) {
            next.close()
            throw error
        }
        old?.close()
    }

    private fun pollPlayback(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastPlaybackPoll < 250L) return
        lastPlaybackPoll = now
        val state = if (!visible || userPaused) null else runCatching {
            val sessions = context.getSystemService(MediaSessionManager::class.java)
                .getActiveSessions(ComponentName(context, YoutubePlaybackAccess::class.java))
            val player = sessions.singleOrNull { it.packageName == playerPackage } ?: return@runCatching null
            val state = player.playbackState ?: return@runCatching null
            val metadata = player.metadata
            if (metadata?.getLong("android.media.metadata.ADVERTISEMENT") == 1L) return@runCatching null
            val title = metadata?.description?.title?.toString()
            onTitle(title)
            val mediaId = metadata?.description?.mediaId ?: title
            YoutubePlaybackGate.Playback(player.sessionToken to mediaId, state.position,
                state.lastPositionUpdateTime, state.playbackSpeed, state.state == PlaybackState.STATE_PLAYING)
        }.getOrNull()
        val next = playback.update(state, now)
        if (next.flush) onInterrupted()
        if (deliver != next.deliver) {
            deliver = next.deliver
            onReady(deliver)
        }
    }

    private fun interrupt() {
        val old = deliver
        deliver = false
        playback.update(null, SystemClock.elapsedRealtime())
        onInterrupted()
        if (old) onReady(false)
    }

    private fun onImage(source: ImageReader) {
        if (closed.get() || source !== reader) return
        val image = runCatching { source.acquireLatestImage() }.getOrNull() ?: return
        image.use {
            if (!visible) return
            val now = SystemClock.elapsedRealtime()
            if (now - lastSample < sampleInterval()) return
            lastSample = now
            pollPlayback()
            if (!deliver || userPaused || closed.get()) return
            val frame = luminance(it) ?: return
            count.incrementAndGet()
            try {
                onPreview(frame)
                if (deliver && !userPaused && !closed.get()) onFrame(frame)
            } catch (error: RuntimeException) {
                android.util.Log.w("YoutubeFrameSource", "Screen frame could not be delivered", error)
                if (!closed.get()) endFromSystem()
            }
        }
    }

    private fun luminance(image: Image): VideoFrame? {
        val plane = image.planes.firstOrNull() ?: return null
        val w = image.width
        val h = image.height
        val pixels = plane.buffer
        val base = pixels.position()
        if (plane.pixelStride < 4 || base + (h - 1L) * plane.rowStride + (w - 1L) * plane.pixelStride + 3 > pixels.limit()) return null
        val buffer = gray?.takeIf { it.capacity() == w * h } ?: ByteBuffer.allocate(w * h).also { gray = it }
        val y = buffer.array()
        val stride = plane.pixelStride
        // Reuse the luma backing array until both callbacks return.
        for (row in 0 until h) {
            var at = base + row * plane.rowStride
            for (column in 0 until w) {
                val r = pixels.get(at).toInt() and 255
                val g = pixels.get(at + 1).toInt() and 255
                val b = pixels.get(at + 2).toInt() and 255
                y[row * w + column] = ((77 * r + 150 * g + 29 * b) shr 8).toByte()
                at += stride
            }
        }
        return VideoFrame(buffer, w, h, w, source = "YouTube")
    }

    private fun endFromSystem() {
        if (!closed.compareAndSet(false, true)) return
        release()
        onEnded()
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
