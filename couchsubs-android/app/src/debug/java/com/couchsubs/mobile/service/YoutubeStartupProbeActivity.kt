// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.service

import android.app.Activity
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import com.couchsubs.mobile.core.CropRegion

/** Debug-only screen for verifying genuine platform consent and the production capture service. */
class YoutubeStartupProbeActivity : Activity() {
    private lateinit var caption: TextView
    @Volatile var result = "waiting"
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        caption = TextView(this).apply {
            text = "The boat is ready."
            textSize = 24f
            setTextColor(Color.WHITE)
        }
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            // MediaProjection may stop delivering duplicates of a static screen. Keep a
            // tiny part of the test player moving outside the subtitle crop.
            addView(object : View(context) {
                private var bright = false
                override fun onDraw(canvas: Canvas) {
                    canvas.drawColor(if (bright) Color.WHITE else Color.BLACK)
                    bright = !bright
                    postInvalidateDelayed(90)
                }
            }, FrameLayout.LayoutParams(12, 12, Gravity.TOP or Gravity.START))
            addView(caption, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ).apply { bottomMargin = (64 * resources.displayMetrics.density).toInt() })
        })
    }

    @Volatile var focused = false
        private set

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        focused = hasFocus
    }

    fun showPlayerText(text: String) { caption.text = text }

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
                if (TranslationService.startYoutube(this, data, CropRegion()))
                    "requested" else "rejected"
            }.getOrElse { "failed:${it.javaClass.simpleName}" }
        }
    }
}
