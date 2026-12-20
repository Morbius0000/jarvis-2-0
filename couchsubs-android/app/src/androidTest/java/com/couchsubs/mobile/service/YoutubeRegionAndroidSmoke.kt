// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.service

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.PixelCopy
import android.view.View
import com.couchsubs.mobile.core.CropRegion
import com.couchsubs.mobile.remoteplay.VideoFrame
import com.couchsubs.mobile.ui.youtubePlayerIntent
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

internal class YoutubeRegionAndroidSmoke(private val instrumentation: Instrumentation) {
    fun run() {
        var activity: YoutubeStartupProbeActivity? = null
        val outcome = runCatching {
            val probe = instrumentation.startActivitySync(Intent(instrumentation.targetContext, YoutubeStartupProbeActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as YoutubeStartupProbeActivity
            activity = probe
            lateinit var view: View
            instrumentation.runOnMainSync {
                FramePreview.clear()
                view = probe.showRegionEditor()
            }
            val beforeConsent = awaitAspect(view, 16.0 / 9)
            check(!LiveState.status.value.youtube && FramePreview.frame.value == null)
            checkYellowOutline(probe, beforeConsent, CropRegion())
            dragRegion(beforeConsent)
            await("selection drag updates normalized crop") { probe.editedCrop.top < CropRegion().top }
            val edited = probe.editedCrop
            check(edited.top in 0.0..1.0 && edited.bottom in 0.0..1.0 && edited.top < edited.bottom)
            checkYellowOutline(probe, beforeConsent, edited)
            for ((width, height) in listOf(72 to 128, 128 to 72)) {
                instrumentation.runOnMainSync {
                    FramePreview.clear()
                    FramePreview.offer(VideoFrame(ByteBuffer.allocate(width * height), width, height, width),
                        SystemClock.uptimeMillis(), retain = true)
                }
                checkYellowOutline(probe, awaitAspect(view, width.toDouble() / height), edited)
                check(probe.editedCrop == edited)
            }
            val video = "https://www.youtube.com/watch?v=AbCdef01_xY"
            for (player in listOf("com.google.android.youtube", "com.android.chrome")) {
                val intent = youtubePlayerIntent(video, player)
                check(intent.action == Intent.ACTION_VIEW && intent.dataString == video && intent.`package` == player)
                check(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
            }
        }
        activity?.let { probe ->
            instrumentation.runOnMainSync {
                FramePreview.clear()
                probe.finish()
            }
        }
        val message = outcome.fold(
            { "PASS: Android 14 yellow selection, landscape and portrait previews, and YouTube and Chrome player intents" },
            { "FAIL: ${it.stackTraceToString()}" },
        )
        instrumentation.finish(if (outcome.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
            Bundle().apply { putString("stream", "\n$message\n") })
    }

    private fun awaitAspect(view: View, expected: Double): Rect {
        var rect = Rect()
        await("preview fits frame aspect ratio $expected") {
            instrumentation.runOnMainSync {
                val origin = IntArray(2)
                view.getLocationInWindow(origin)
                rect = Rect(origin[0], origin[1], origin[0] + view.width, origin[1] + view.height)
            }
            rect.height() > 0 && abs(rect.width().toDouble() / rect.height() - expected) < .03
        }
        instrumentation.waitForIdleSync()
        return rect
    }

    private fun checkYellowOutline(activity: Activity, rect: Rect, crop: CropRegion) {
        val bitmap = Bitmap.createBitmap(rect.width(), rect.height(), Bitmap.Config.ARGB_8888)
        try {
            val done = CountDownLatch(1)
            var result = PixelCopy.ERROR_UNKNOWN
            PixelCopy.request(activity.window, rect, bitmap, {
                result = it
                done.countDown()
            }, Handler(Looper.getMainLooper()))
            check(done.await(5, TimeUnit.SECONDS) && result == PixelCopy.SUCCESS) { "Preview copy result $result" }
            val x = ((crop.left + crop.right) * .5 * bitmap.width).toInt()
            val y = (crop.top * bitmap.height).toInt()
            check((-3..3).any { offset ->
                val pixel = bitmap.getPixel(x, (y + offset).coerceIn(0, bitmap.height - 1))
                Color.red(pixel) > 145 && Color.green(pixel) > 80 && Color.blue(pixel) < 130
            }) { "Yellow selection stroke missing at the normalized crop edge" }
        } finally {
            bitmap.recycle()
        }
    }

    private fun dragRegion(rect: Rect) {
        val x = rect.centerX()
        val y = rect.top + (.78 * rect.height()).toInt()
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
            "input swipe $x $y $x ${y - rect.height() / 7} 500")).use { it.readBytes() }
    }

    private fun await(label: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 12_000
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting for $label" }
            SystemClock.sleep(100)
        }
    }
}
