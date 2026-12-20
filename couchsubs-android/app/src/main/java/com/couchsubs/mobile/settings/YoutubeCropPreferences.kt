// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.settings

import android.content.Context

internal class YoutubeCropPreferences(context: Context) {
    private val preferences = context.getSharedPreferences("youtube_crop_profiles", Context.MODE_PRIVATE)

    fun read(portrait: Boolean): DoubleArray {
        val values = preferences.getString(key(portrait), null)?.split(',')
        if (values?.size == 4) {
            val bounds = values.mapNotNull(String::toDoubleOrNull)
            if (bounds.size == 4 && bounds.all { it in 0.0..1.0 } &&
                bounds[0] < bounds[1] && bounds[2] < bounds[3]) return bounds.toDoubleArray()
        }
        return doubleArrayOf(.62, .97, .14, .86)
    }

    fun save(portrait: Boolean, bounds: DoubleArray) {
        preferences.edit().putString(key(portrait), bounds.joinToString(",")).apply()
    }

    private fun key(portrait: Boolean) = if (portrait) "portrait" else "landscape"
}
