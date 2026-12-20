// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.service

import android.app.Activity
import android.app.Instrumentation
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo

/** A real Android 14 system consent dialog, foreground service, virtual display and ImageReader. */
class YoutubeStartupSmoke : Instrumentation() {
    private var scenario: String? = null

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        scenario = arguments?.getString("scenario")
        start()
    }

    override fun onStart() {
        when (scenario) {
            "ready-dubbing" -> return ReadyDubbingAndroidSmoke(this).run()
            "ready-reopen" -> return ReadyDubbingAndroidSmoke(this).reopen()
        }
        var screen: YoutubeStartupProbeActivity? = null
        val outcome = runCatching {
            check(Build.VERSION.SDK_INT == 34)
            val activity = startActivitySync(
                Intent(targetContext, YoutubeStartupProbeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ) as YoutubeStartupProbeActivity
            screen = activity
            val automation = uiAutomation
            automation.serviceInfo = automation.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
            }
            await("test screen focused before denial") { activity.focused }
            runOnMainSync { activity.requestProjection() }
            clickConsent(accept = false, attempt = "denial")
            await("consent denial delivered") { activity.result == "denied" }
            check(!LiveState.status.value.running)

            requestAndShare(activity, "first approval")
            val before = activity.capturedFrames()
            runOnMainSync { activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            await("landscape configuration") {
                activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            }
            await("frames after rotation") { activity.capturedFrames() > before }

            runOnMainSync { TranslationService.stop(activity) }
            await("service stopped") { !LiveState.status.value.running }
            runOnMainSync { activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
            await("portrait before restart") {
                activity.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
            }
            requestAndShare(activity, "approval after stop")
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

    private fun requestAndShare(activity: YoutubeStartupProbeActivity, attempt: String) {
        await("test screen focused before $attempt") { activity.focused }
        runOnMainSync { activity.requestProjection() }
        clickConsent(accept = true, attempt = attempt)
        await("consent accepted by service for $attempt") { activity.result == "requested" }
        await("active foreground screen capture with ImageReader frames for $attempt", 45_000) {
            val status = LiveState.status.value
            // The optional translation model can fail to download and leave a notice from the
            // previous session. Use the current service and its own ImageReader as the test oracle.
            status.running && status.youtube && activity.capturedFrames() > 0
        }
    }

    private fun clickConsent(accept: Boolean, attempt: String) {
        val labels = if (accept) setOf("Start now", "Start sharing", "Allow") else setOf("Cancel", "Don't allow")
        val button = if (accept) "android:id/button1" else "android:id/button2"
        val consentPackages = setOf("com.android.systemui", "com.google.android.permissioncontroller",
            "com.android.permissioncontroller")
        val visible = linkedSetOf<String>()
        try {
            await("system screen capture consent button for $attempt", 30_000) {
                val roots = listOfNotNull(uiAutomation.rootInActiveWindow) + uiAutomation.windows.mapNotNull { it.root }
                fun visit(node: AccessibilityNodeInfo): Boolean {
                    val text = node.text?.toString()
                    if (node.isClickable) {
                        if (visible.size < 12) visible.add("${node.viewIdResourceName.orEmpty()} ${text.orEmpty()}")
                        if ((node.viewIdResourceName == button || text in labels) &&
                            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                    }
                    return (0 until node.childCount).any { index -> node.getChild(index)?.let(::visit) == true }
                }
                roots.any { root -> root.packageName?.toString() in consentPackages && visit(root) }
            }
        } catch (failure: IllegalStateException) {
            error("${failure.message}. Visible system controls: ${visible.joinToString().ifEmpty { "(none)" }}")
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
