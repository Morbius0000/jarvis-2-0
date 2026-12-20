// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.service

import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import com.couchsubs.mobile.ui.CouchSubsTheme
import com.couchsubs.mobile.ui.RegionPreview
import com.couchsubs.mobile.core.CropRegion

/** Debug-only screen for verifying genuine platform consent and the production capture service. */
class YoutubeStartupProbeActivity : ComponentActivity() {
    private lateinit var testPlayer: View
    private var playerText = "The boat is ready."
    @Volatile var result = "waiting"
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        testPlayer = object : View(this) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textAlign = Paint.Align.CENTER
                color = Color.WHITE
            }

            override fun onDraw(canvas: Canvas) {
                canvas.drawColor(Color.rgb(32, 32, 32))
                // Simulate an updating player surface above the production OCR crop.
                val x = (width * ((SystemClock.uptimeMillis() % 1800L) / 1800f))
                canvas.drawRect(x, height * .25f, x + width * .16f, height * .32f, paint)
                paint.textSize = minOf(width * .076f, height * .11f)
                canvas.drawText(playerText, width * .5f, height * .78f, paint)
                postInvalidateDelayed(95L)
            }
        }
        setContentView(testPlayer)
    }

    @Volatile var focused = false
        private set

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        focused = hasFocus
    }

    var mirrorEditorVisibility = false

    override fun onStart() {
        super.onStart()
        if (mirrorEditorVisibility) TranslationService.appReturned()
    }

    override fun onStop() {
        super.onStop()
        if (mirrorEditorVisibility) TranslationService.appLeft()
    }

    @Volatile var editedCrop = CropRegion()
        private set

    fun showRegionEditor(): View = ComposeView(this).apply {
        setContent {
            CouchSubsTheme(forceDark = true) {
                var region by remember { mutableStateOf(CropRegion()) }
                Box(Modifier.width(140.dp)) {
                    RegionPreview(region, matchFrameAspect = true, youtubePreview = true) {
                        region = it
                        editedCrop = it
                    }
                }
            }
        }
        setContentView(this, android.view.ViewGroup.LayoutParams(
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    fun showPlayerText(text: String) {
        playerText = text
        testPlayer.invalidate()
    }

    fun capturedFrames(): Long = TranslationService.youtubeCapturedFrames()

    fun requestProjection() {
        check(Build.VERSION.SDK_INT >= 34)
        result = "waiting"
        val manager = getSystemService(MediaProjectionManager::class.java)
        val consent = manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        startActivityForResult(consent, 13)
    }

    @Volatile var chosenZip: android.net.Uri? = null
        private set

    fun chooseZip() {
        chosenZip = null
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/zip"
            putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI,
                android.net.Uri.parse("content://com.android.providers.downloads.documents/root/downloads"))
        }, 14)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 14) {
            if (resultCode == RESULT_OK) chosenZip = data?.data
            return
        }
        if (requestCode != 13) return
        if (resultCode != RESULT_OK || data == null) {
            result = "denied"
        } else {
            result = runCatching {
                if (TranslationService.startYoutube(this, data, CropRegion(top = .57, bottom = .93, left = .03, right = .97)))
                    "requested" else "rejected"
            }.getOrElse { "failed:${it.javaClass.simpleName}" }
        }
    }
}
