// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.service

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.TextView
import com.couchsubs.mobile.core.CropRegion

/** Debug-only screen for verifying genuine platform consent and the production capture service. */
class YoutubeStartupProbeActivity : Activity() {
    @Volatile var result = "waiting"
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(TextView(this).apply {
            text = "JARVIS MediaProjection test"
            textSize = 24f
        })
    }

    @Volatile var focused = false
        private set

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        focused = hasFocus
    }

    fun capturedFrames(): Long = TranslationService.youtubeCapturedFrames()

    fun requestProjection() {
        check(Build.VERSION.SDK_INT >= 34)
        result = "waiting"
        val manager = getSystemService(MediaProjectionManager::class.java)
        val consent = manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        startActivityForResult(consent, 13)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 13) return
        if (resultCode != RESULT_OK || data == null) {
            result = "denied"
        } else {
            result = runCatching {
                if (TranslationService.startYoutube(this, data, "com.google.android.youtube", CropRegion()))
                    "requested" else "rejected"
            }.getOrElse { "failed:${it.javaClass.simpleName}" }
        }
    }
}
