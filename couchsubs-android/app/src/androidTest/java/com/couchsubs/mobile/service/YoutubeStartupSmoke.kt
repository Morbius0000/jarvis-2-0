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
import com.couchsubs.mobile.R
import com.couchsubs.mobile.Services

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
        var restoreSettings: (() -> Unit)? = null
        val outcome = runCatching {
            check(Build.VERSION.SDK_INT == 34)
            val activity = startActivitySync(
                Intent(targetContext, YoutubeStartupProbeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ) as YoutubeStartupProbeActivity
            screen = activity
            val settings = Services.settings
            val dubbing = settings.dubbingEnabled
            val language = settings.sourceLanguage
            restoreSettings = {
                settings.dubbingEnabled = dubbing
                settings.sourceLanguage = language
            }
            settings.dubbingEnabled = false
            settings.sourceLanguage = "en"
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
            pauseAndSeek(activity)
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
        screen?.let { activity -> runCatching {
            runOnMainSync {
                TranslationService.stop(activity)
                TranslationService.appReturned()
                activity.finish()
            }
        } }
        restoreSettings?.invoke()
        val message = outcome.fold(
            { "PASS: Android 14 consent denial, foreground capture, ImageReader frames, pause, visual seeks, rotation, stop and fresh consent" },
            { "FAIL: ${it.javaClass.simpleName}: ${it.message}" },
        )
        finish(if (outcome.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
            Bundle().apply { putString("stream", "\n$message\n") })
    }

    private fun pauseAndSeek(activity: YoutubeStartupProbeActivity) {
        // The probe stays visible as the shared test player. Exercise the real pixel-to-OCR path.
        runOnMainSync { TranslationService.appLeft() }
        // Read capture counters directly. The status summary can be delayed by optional model setup.
        fun progress() = checkNotNull(TranslationService.youtubeCaptureProgress())
        await("real OCR without notification access", 30_000) { progress().ocrReads >= 2 }
        val original = progress().epoch
        runOnMainSync { TranslationService.pauseYoutube(true) }
        await("capture reports manual pause") {
            val status = LiveState.status.value
            status.youtubePaused && status.phase == targetContext.getString(R.string.youtube_player_paused)
        }
        check(progress().epoch > original)
        SystemClock.sleep(1100)
        val pausedReads = progress().submitted
        val pausedFrames = activity.capturedFrames()
        runOnMainSync { activity.showPlayerText("Pause") }
        await("frames still arrive while dubbing is paused") { activity.capturedFrames() > pausedFrames }
        SystemClock.sleep(1100)
        check(progress().submitted == pausedReads) { "OCR was submitted during the manual pause" }

        runOnMainSync {
            activity.showPlayerText("We are ready to go.")
            TranslationService.pauseYoutube(false)
        }
        await("OCR resumes after manual pause") {
            !LiveState.status.value.youtubePaused && progress().submitted > pausedReads
        }
        for ((control, dialogue) in listOf("Seek forward" to "Look across the river.",
            "Seek backward" to "The boat is ready.")) {
            val before = progress().epoch
            runOnMainSync { activity.showPlayerText(control) }
            await("visible $control interruption", 25_000) { progress().epoch > before }
            val interrupted = progress().epoch
            SystemClock.sleep(600)
            check(progress().epoch == interrupted) { "Repeated player controls flushed the same seek again" }
            val reads = progress().ocrReads
            runOnMainSync { activity.showPlayerText(dialogue) }
            await("OCR resumes after visual seek") { progress().ocrReads >= reads + 2 }
            // The production gate waits for a stable frame after the controls disappear.
            SystemClock.sleep(600)
        }
        runOnMainSync { TranslationService.appReturned() }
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
        val progress = TranslationService.youtubeCaptureProgress()
        error("Timed out waiting for $label. Phase=${LiveState.status.value.phase}, " +
            "frames=${TranslationService.youtubeCapturedFrames()}, counters=$progress")
    }
}
