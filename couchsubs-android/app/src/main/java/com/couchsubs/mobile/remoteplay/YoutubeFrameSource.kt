// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.remoteplay

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.WindowManager
import com.couchsubs.mobile.core.YoutubeCaptureSize
import com.couchsubs.mobile.core.YoutubeLuma
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal class YoutubeFrameSource(
    private val context: Context,
    private val resultCode: Int,
    private val consent: Intent,
    private val onFrame: (VideoFrame) -> Unit,
    private val onPreview: (VideoFrame) -> Unit,
    private val onInterrupted: () -> Unit,
    private val onStatus: (Status) -> Unit,
    private val onGeometry: (Int, Int) -> Unit = { _, _ -> },
    private val onProjectionReady: () -> Unit = {},
    private val onEnded: (Failure) -> Unit,
    private val sampleInterval: () -> Long,
) : FrameSource {
    enum class Status(val admitsOcr: Boolean = false) {
        WAITING, NO_IMAGES, INVALID_IMAGE, HIDDEN, JARVIS_VISIBLE, PAUSED,
        READING(true), BLACK_IMAGE(true),
    }
    enum class Failure { REVOKED, PROJECTION, DISPLAY, RESIZE, DELIVERY }

    private val thread = HandlerThread("JARVIS screen capture").apply { start() }
    private val handler = Handler(thread.looper)
    private val closed = AtomicBoolean()
    private val count = AtomicLong()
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
    @Volatile private var userPaused = false
    @Volatile private var jarvisVisible = true
    override val framesReceived: Long get() = count.get()

    private val callback = object : MediaProjection.Callback() {
        override fun onStop() = endFromSystem(Failure.REVOKED)
        override fun onCapturedContentResize(width: Int, height: Int) {
            if (closed.get() || width <= 0 || height <= 0) return
            val (w, h) = YoutubeCaptureSize.fit(width, height)
            if (reader?.let { it.width == w && it.height == h } == true) return
            onInterrupted()
            runCatching { resize(w, h) }.onFailure { fail(Failure.RESIZE, it) }
        }

        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            visible = isVisible
            if (!isVisible) onInterrupted()
            else visibleSince = SystemClock.elapsedRealtime()
            reportCapture()
        }
    }

    // Report capture stalls even if Android delivers no new images.
    private val captureMonitor = object : Runnable {
        override fun run() {
            if (closed.get()) return
            reportCapture()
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
                onGeometry(w, h)
                onProjectionReady()
                handler.post(captureMonitor)
            }.onFailure { fail(failure, it) }
        }
    }

    fun setPaused(paused: Boolean) {
        userPaused = paused
        handler.post {
            if (closed.get()) return@post
            if (!paused) visibleSince = SystemClock.elapsedRealtime()
            reportCapture()
        }
    }

    fun setJarvisVisible(isVisible: Boolean) {
        jarvisVisible = isVisible
        handler.post {
            if (closed.get()) return@post
            if (isVisible) onInterrupted()
            else visibleSince = SystemClock.elapsedRealtime()
            reportCapture()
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
            onGeometry(w, h)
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

    private fun reportCapture(now: Long = SystemClock.elapsedRealtime()) {
        if (display == null) return
        report(when {
            userPaused -> Status.PAUSED
            jarvisVisible -> Status.JARVIS_VISIBLE
            !visible -> Status.HIDDEN
            invalidImage -> Status.INVALID_IMAGE
            now - maxOf(visibleSince, lastImage) >= IMAGE_TIMEOUT_MS -> Status.NO_IMAGES
            lastImage == 0L -> Status.WAITING
            darkSince?.let { now - it >= 2000 } == true -> Status.BLACK_IMAGE
            else -> Status.READING
        })
    }

    private fun onImage(source: ImageReader) {
        if (closed.get() || source !== reader) return
        val captureStart = System.nanoTime()
        val image = try {
            source.acquireLatestImage()
        } catch (error: RuntimeException) {
            invalidImage = true
            reportCapture()
            return
        } ?: return
        val observed = com.couchsubs.mobile.core.monotonicClock()
        val acquisitionNanos = System.nanoTime() - captureStart
        image.use {
            count.incrementAndGet()
            val now = SystemClock.elapsedRealtime()
            lastImage = now
            if (!visible || jarvisVisible) return
            val interval = sampleInterval()
            val sample = !userPaused && now - visibleSince >= SETTLE_MS && now - lastSample >= interval
            val preview = now - lastPreview >= maxOf(250L, interval)
            if (!sample && !preview) return

            val frame = luminance(it, preview, observed, acquisitionNanos)
            if (frame == null) {
                invalidImage = true
                reportCapture()
                return
            }
            invalidImage = false
            try {
                if (preview && !jarvisVisible && !closed.get()) {
                    lastPreview = now
                    val luma = frame.buffer.array()
                    val black = luma.indices.step(maxOf(1, luma.size / 256)).all { (luma[it].toInt() and 255) <= 3 }
                    darkSince = if (black) darkSince ?: now else null
                    if (!black) onPreview(frame)
                }
                reportCapture(now)
                if (sample && !userPaused && !jarvisVisible && !closed.get()) {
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
        const val SETTLE_MS = 550L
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
