// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.service

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo

/** A real Android 14 system consent dialog, foreground service, virtual display and ImageReader. */
class YoutubeStartupSmoke : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        var screen: YoutubeStartupProbeActivity? = null
        val outcome = runCatching {
            check(Build.VERSION.SDK_INT == 34)
            val activity = startActivitySync(
                Intent(targetContext, YoutubeStartupProbeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ) as YoutubeStartupProbeActivity
            screen = activity
            runOnMainSync { activity.requestProjection() }
            clickConsent(accept = false)
            await("consent denial delivered") { activity.result == "denied" }
            check(!LiveState.status.value.running)

            requestAndShare(activity)
            val before = activity.capturedFrames()
            runOnMainSync { activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            await("landscape configuration") {
                activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            }
            await("frames after rotation") { activity.capturedFrames() > before }

            runOnMainSync { TranslationService.stop(activity) }
            await("service stopped") { !LiveState.status.value.running }
            requestAndShare(activity) // A new consent after shutdown must create a fresh capture.
            runOnMainSync { TranslationService.stop(activity) }
            await("second service stopped") { !LiveState.status.value.running }
        }
        screen?.let { activity -> runCatching { runOnMainSync { activity.finish() } } }
        val message = outcome.fold(
            { "PASS: Android 14 consent denial, foreground capture, ImageReader frames, rotation, stop and fresh consent" },
            { "FAIL: ${it.javaClass.simpleName}: ${it.message}" },
        )
        finish(if (outcome.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
            Bundle().apply { putString("stream", "\n$message\n") })
    }

    private fun requestAndShare(activity: YoutubeStartupProbeActivity) {
        runOnMainSync { activity.requestProjection() }
        clickConsent(accept = true)
        await("consent accepted by service (${activity.result})") { activity.result == "requested" }
        await("active foreground screen capture with ImageReader frames", 45_000) {
            val status = LiveState.status.value
            // The optional translation model can fail to download and leave a notice from the
            // previous session. Use the current service and its own ImageReader as the test oracle.
            status.running && status.youtube && activity.capturedFrames() > 0
        }
    }

    private fun clickConsent(accept: Boolean) {
        val labels = if (accept) setOf("Start now", "Start sharing", "Allow") else setOf("Cancel", "Don't allow")
        val button = if (accept) "android:id/button1" else "android:id/button2"
        await("system screen capture consent button ${labels.first()}") {
            val root = uiAutomation.rootInActiveWindow ?: return@await false
            if (root.packageName?.toString() !in setOf("com.android.systemui", "com.google.android.permissioncontroller",
                    "com.android.permissioncontroller")) return@await false
            fun visit(node: AccessibilityNodeInfo): Boolean {
                if ((node.viewIdResourceName == button || node.text?.toString() in labels) &&
                    node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                return (0 until node.childCount).any { i -> node.getChild(i)?.let(::visit) == true }
            }
            visit(root)
        }
    }

    private fun await(label: String, timeoutMs: Long = 15_000L, ready: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < until) {
            if (ready()) return
            SystemClock.sleep(100)
        }
        error("Timed out waiting for $label")
    }
}
