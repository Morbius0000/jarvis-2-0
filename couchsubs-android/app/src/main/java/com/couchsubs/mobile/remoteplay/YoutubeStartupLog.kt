// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.remoteplay

import android.content.Context
import android.util.AtomicFile
import com.couchsubs.mobile.BuildConfig
import java.io.File

/** Private, bounded capture trace. Export is explicit and includes only stage and code locations. */
internal object YoutubeStartupLog {
    enum class Stage {
        CONSENT_PROMPT, CONSENT_DENIED, CONSENT_GRANTED, START_SERVICE, FOREGROUND,
        PIPELINE_SETUP, PROJECTION, DISPLAY, DISPLAY_READY, FIRST_IMAGE, RESIZE,
        VISIBILITY, PLAYBACK, IMAGE, DELIVERY, PLAYER_LAUNCH, REVOKED, CLEANUP,
    }

    private const val FILE_NAME = "jarvis-youtube-startup.txt"
    private const val MAX_LINES = 40

    @Synchronized fun record(context: Context, stage: Stage, error: Throwable? = null, reset: Boolean = false) {
        runCatching {
            val file = AtomicFile(File(context.filesDir, FILE_NAME))
            val previous = if (reset) emptyList() else read(context).lineSequence().drop(1).filter { it.isNotEmpty() }.toList()
            val entry = buildList {
                add(if (error == null) stage.name else "${stage.name} FAILED ${error.javaClass.name}")
                // Exception messages, causes, intents, device identifiers and thread names can contain user data.
                error?.stackTrace?.take(6)?.forEach { frame ->
                    add("  ${frame.className}.${frame.methodName}:${frame.lineNumber}")
                }
            }
            val stream = file.startWrite()
            try {
                val lines = (previous + entry).takeLast(MAX_LINES)
                val text = "JARVIS ${BuildConfig.VERSION_NAME} · Android API ${android.os.Build.VERSION.SDK_INT}\n" +
                    lines.joinToString("\n", postfix = "\n")
                stream.write(text.toByteArray(Charsets.UTF_8))
                file.finishWrite(stream)
            } catch (error: Exception) {
                file.failWrite(stream)
                throw error
            }
        }
    }

    @Synchronized fun read(context: Context): String = runCatching {
        AtomicFile(File(context.filesDir, FILE_NAME)).openRead().bufferedReader().useLines { lines ->
            lines.take(MAX_LINES + 1).joinToString("\n", postfix = "\n")
        }
    }.getOrDefault("")
}
