// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.couchsubs.mobile.R
import com.couchsubs.mobile.Services
import com.couchsubs.mobile.core.CropRegion
import com.couchsubs.mobile.core.YoutubeVideoLink
import com.couchsubs.mobile.remoteplay.YoutubePlaybackAccess
import com.couchsubs.mobile.remoteplay.YoutubeStartupLog
import com.couchsubs.mobile.service.LiveStatus
import com.couchsubs.mobile.service.TranslationService

@Composable
internal fun YoutubeScreen(status: LiveStatus, onBack: () -> Unit, onVoiceSettings: () -> Unit) {
    val context = LocalContext.current
    var url by rememberSaveable { mutableStateOf("") }
    var player by rememberSaveable { mutableStateOf("com.google.android.youtube") }
    var cropValues by rememberSaveable { mutableStateOf(doubleArrayOf(.62, .97, .14, .86)) }
    val crop = CropRegion(cropValues[0], cropValues[1], cropValues[2], cropValues[3])
    val canonical = YoutubeVideoLink.canonical(url)
    var error by rememberSaveable { mutableStateOf<Int?>(null) }
    var consentPending by rememberSaveable { mutableStateOf(false) }
    var playerPending by rememberSaveable { mutableStateOf(false) }
    var access by rememberSaveable { mutableStateOf(YoutubePlaybackAccess.granted(context)) }
    val active = status.running && status.youtube
    val busy = status.running && !status.youtube

    fun launchVideo(): Boolean {
        val link = canonical ?: return false
        return runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)).setPackage(player))
        }.onFailure {
            YoutubeStartupLog.record(context, YoutubeStartupLog.Stage.PLAYER_LAUNCH, it)
            error = R.string.youtube_player_unavailable
        }.isSuccess
    }

    val projection = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        consentPending = false
        val data = result.data
        if (result.resultCode != Activity.RESULT_OK || data == null) {
            YoutubeStartupLog.record(context, YoutubeStartupLog.Stage.CONSENT_DENIED)
            error = R.string.youtube_permission_cancelled
        } else {
            YoutubeStartupLog.record(context, YoutubeStartupLog.Stage.CONSENT_GRANTED)
            val started = runCatching { TranslationService.startYoutube(context, data, player, crop) }
                .onFailure { YoutubeStartupLog.record(context, YoutubeStartupLog.Stage.START_SERVICE, it) }
            if (started.getOrNull() == true) playerPending = true
            else error = if (started.isFailure) R.string.youtube_projection_failed else R.string.youtube_busy
        }
    }
    LaunchedEffect(status.youtubeCaptureStarted, status.error, playerPending) {
        if (!playerPending) return@LaunchedEffect
        if (status.youtubeCaptureStarted) {
            playerPending = false
            // The system picker can bring the selected app to the foreground itself.
            val host = context.findActivity() as? LifecycleOwner
            if (host?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true && !launchVideo())
                TranslationService.stop(context)
        } else if (!status.running && status.error != null) playerPending = false
    }
    val exportStartup = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) runCatching {
            checkNotNull(context.contentResolver.openOutputStream(uri)).bufferedWriter().use {
                it.write(YoutubeStartupLog.read(context))
            }
        }.onFailure { error = R.string.youtube_log_export_failed }
    }
    val accessSettings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        access = YoutubePlaybackAccess.granted(context)
    }
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(status.running) { access = YoutubePlaybackAccess.granted(context) }

    ScreenScaffold(top = { TopBar(stringResource(R.string.youtube_title), onBack = onBack) }) {
        Heading(stringResource(R.string.youtube_title), stringResource(R.string.youtube_instructions))
        if (Build.VERSION.SDK_INT < 34) {
            Text(stringResource(R.string.youtube_android_required))
            return@ScreenScaffold
        }
        if (busy) {
            Text(stringResource(R.string.youtube_busy))
            return@ScreenScaffold
        }
        error?.let { Text(stringResource(it)) }
        status.error?.let { Text(it) }
        SecondaryButton(stringResource(R.string.youtube_export_startup), Modifier.fillMaxWidth()) {
            exportStartup.launch("jarvis-youtube-startup.txt")
        }
        if (!active) {
            OutlinedTextField(value = url, onValueChange = { url = it; error = null }, singleLine = true,
                label = { Text(stringResource(R.string.youtube_link)) }, modifier = Modifier.fillMaxWidth())
            Row {
                if (player == "com.google.android.youtube")
                    PrimaryButton("YouTube", Modifier.weight(1f)) {}
                else SecondaryButton("YouTube", Modifier.weight(1f)) { player = "com.google.android.youtube" }
                if (player == "com.android.chrome")
                    PrimaryButton("Chrome", Modifier.weight(1f)) {}
                else SecondaryButton("Chrome", Modifier.weight(1f)) { player = "com.android.chrome" }
            }
            SecondaryButton(stringResource(R.string.youtube_open_video), Modifier.fillMaxWidth(), enabled = canonical != null) { launchVideo() }
            if (!access) {
                Text(stringResource(R.string.youtube_playback_access_body))
                SecondaryButton(stringResource(R.string.youtube_playback_access), Modifier.fillMaxWidth()) {
                    accessSettings.launch(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                }
            }
            if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                SecondaryButton(stringResource(R.string.youtube_notification), Modifier.fillMaxWidth()) {
                    notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
            val professional = Services.settings.dubbingEnabled && Services.settings.professionalDubbing
            if (!professional) {
                Text(stringResource(R.string.youtube_voice_setup))
                SecondaryButton(stringResource(R.string.settings), Modifier.fillMaxWidth(), onClick = onVoiceSettings)
            }
            PrimaryButton(stringResource(R.string.youtube_start), Modifier.fillMaxWidth(), enabled = canonical != null && !consentPending && !playerPending) {
                error = null
                consentPending = true
                YoutubeStartupLog.record(context, YoutubeStartupLog.Stage.CONSENT_PROMPT, reset = true)
                runCatching {
                    val manager = context.getSystemService(MediaProjectionManager::class.java)
                    projection.launch(manager.createScreenCaptureIntent())
                }.onFailure {
                    consentPending = false
                    YoutubeStartupLog.record(context, YoutubeStartupLog.Stage.CONSENT_PROMPT, it)
                    error = R.string.youtube_projection_failed
                }
            }
        } else {
            Text(if (status.youtubePaused) stringResource(R.string.youtube_paused) else status.phase)
            status.youtubeCaptureIssue?.takeUnless { it == status.phase && !status.youtubePaused }?.let { Text(it) }
            Text(stringResource(R.string.youtube_frame_counts, status.framesReceived, status.youtubeOcrSubmitted, status.youtubeOcrRead))
            Text(stringResource(R.string.youtube_crop))
            RegionPreview(crop) { value ->
                cropValues = doubleArrayOf(value.top, value.bottom, value.left, value.right)
                TranslationService.youtubeRegion(value)
            }
            if (status.youtubePaused) {
                PrimaryButton(stringResource(R.string.youtube_resume), Modifier.fillMaxWidth()) {
                    TranslationService.pauseYoutube(false)
                    context.findActivity()?.moveTaskToBack(true)
                }
            } else {
                PrimaryButton(stringResource(R.string.youtube_back_to_player), Modifier.fillMaxWidth()) {
                    context.findActivity()?.moveTaskToBack(true)
                }
                SecondaryButton(stringResource(R.string.youtube_pause), Modifier.fillMaxWidth()) { TranslationService.pauseYoutube(true) }
            }
            SecondaryButton(stringResource(R.string.stop), Modifier.fillMaxWidth()) { TranslationService.stop(context) }
        }
    }
}
