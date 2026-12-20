// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.delay
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.couchsubs.mobile.R
import com.couchsubs.mobile.Services
import com.couchsubs.mobile.core.CropRegion
import com.couchsubs.mobile.core.YoutubeVideoLink
import com.couchsubs.mobile.service.LiveStatus
import com.couchsubs.mobile.service.TranslationService

internal fun youtubePlayerIntent(link: String, player: String): Intent =
    Intent(Intent.ACTION_VIEW, Uri.parse(link)).setPackage(player).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

@Composable
internal fun YoutubeScreen(status: LiveStatus, onBack: () -> Unit, onVoiceSettings: () -> Unit) {
    val context = LocalContext.current
    var url by rememberSaveable { mutableStateOf("") }
    var player by rememberSaveable { mutableStateOf("com.google.android.youtube") }
    var cropValues by rememberSaveable { mutableStateOf(doubleArrayOf(.62, .97, .14, .86)) }
    val crop = CropRegion(cropValues[0], cropValues[1], cropValues[2], cropValues[3])
    val canonical = YoutubeVideoLink.canonical(url)
    var error by rememberSaveable { mutableStateOf<Int?>(null) }
    var starting by rememberSaveable { mutableStateOf(false) }
    val active = status.running && status.youtube
    val ready = active && status.youtubeProjectionReady
    LaunchedEffect(starting, ready, status.error) {
        if (ready && error == R.string.youtube_start_timeout) error = null
        if (!starting) return@LaunchedEffect
        if (ready || status.error != null) starting = false
        else {
            delay(15_000)
            starting = false
            error = R.string.youtube_start_timeout
        }
    }
    val busy = status.running && !status.youtube

    fun launchVideo(): Boolean {
        val link = canonical ?: return false
        return runCatching {
            context.startActivity(youtubePlayerIntent(link, player))
        }.isSuccess.also { if (!it) error = R.string.youtube_player_unavailable }
    }

    val projection = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        if (result.resultCode != Activity.RESULT_OK || data == null) {
            error = R.string.youtube_permission_cancelled
        } else {
            // Keep JARVIS foreground until the service has created its VirtualDisplay.
            // Opening a third-party player is a separate user action and cannot tear down capture.
            runCatching { TranslationService.startYoutube(context, data, crop) }.fold(
                onSuccess = { started ->
                    starting = started
                    if (!started) error = R.string.youtube_busy
                },
                onFailure = { cause ->
                    android.util.Log.e("YoutubeScreen", "Capture service start failed", cause)
                    error = R.string.youtube_projection_failed
                }
            )
        }
    }
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}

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
        Text(stringResource(R.string.youtube_crop))
        RegionPreview(crop, matchFrameAspect = true) { value ->
            cropValues = doubleArrayOf(value.top, value.bottom, value.left, value.right)
            if (active) TranslationService.youtubeRegion(value)
        }
        if (starting || (active && !ready)) Text(stringResource(R.string.youtube_starting))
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
            SecondaryButton(stringResource(R.string.youtube_open_video), Modifier.fillMaxWidth(), enabled = canonical != null && !starting) { launchVideo() }
            if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                SecondaryButton(stringResource(R.string.youtube_notification), Modifier.fillMaxWidth()) {
                    notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
            val professional = Services.settings.dubbingEnabled && Services.settings.professionalDubbing
            if (!professional && Services.readyPacks.state.value.selection.id == null) {
                Text(stringResource(R.string.youtube_voice_setup))
                SecondaryButton(stringResource(R.string.settings), Modifier.fillMaxWidth(), onClick = onVoiceSettings)
            }
            PrimaryButton(stringResource(R.string.youtube_start), Modifier.fillMaxWidth(), enabled = canonical != null && !starting) {
                error = null
                val manager = context.getSystemService(MediaProjectionManager::class.java)
                projection.launch(manager.createScreenCaptureIntent())
            }
        } else {
            Text(if (status.youtubePaused) stringResource(R.string.youtube_paused) else status.phase)
            status.youtubeCaptureIssue?.takeUnless { it == status.phase && !status.youtubePaused }?.let { Text(it) }
            Text(stringResource(R.string.youtube_frame_counts, status.framesReceived, status.youtubeOcrSubmitted, status.youtubeOcrRead))
            PrimaryButton(stringResource(R.string.youtube_open_video), Modifier.fillMaxWidth(), enabled = ready && canonical != null) { launchVideo() }
            if (status.youtubePaused) {
                PrimaryButton(stringResource(R.string.youtube_resume), Modifier.fillMaxWidth(), enabled = ready) {
                    TranslationService.pauseYoutube(false)
                    context.findActivity()?.moveTaskToBack(true)
                }
            } else {
                SecondaryButton(stringResource(R.string.youtube_back_to_player), Modifier.fillMaxWidth(), enabled = ready) {
                    context.findActivity()?.moveTaskToBack(true)
                }
                SecondaryButton(stringResource(R.string.youtube_pause), Modifier.fillMaxWidth()) { TranslationService.pauseYoutube(true) }
            }
            SecondaryButton(stringResource(R.string.stop), Modifier.fillMaxWidth()) { TranslationService.stop(context) }
        }
    }
}
