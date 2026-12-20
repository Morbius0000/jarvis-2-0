// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.service

import android.content.Context
import android.net.Uri
import com.couchsubs.mobile.core.ReadyDubbingPack
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File

/** App-private installs and selection. Call disk operations on an I/O worker. */
internal class ReadyPackStore(context: Context) {
    private val resolver = context.contentResolver
    private val staging = context.cacheDir
    private val root = File(context.noBackupFilesDir, "ready-dubbing")
    private val preferences = context.getSharedPreferences("ready-dubbing", Context.MODE_PRIVATE)

    data class Selection(val id: String?, val hybrid: Boolean = false, val pack: ReadyDubbingPack? = null,
                         val invalid: Boolean = false)
    data class State(val selection: Selection, val installed: Map<String, String>)

    private val activeId = preferences.getString("active", null)
    private val catalog = runCatching {
        val json = JSONObject(preferences.getString("catalog", "{}") ?: "{}")
        json.keys().asSequence().associateWith(json::getString)
    }.getOrDefault(emptyMap())
    private val status = MutableStateFlow(State(Selection(activeId, preferences.getBoolean("hybrid", false)), catalog))
    val state = status.asStateFlow()

    @Synchronized fun restore() {
        val current = status.value
        val id = current.selection.id ?: return
        if (current.selection.pack != null || current.selection.invalid) return
        val pack = runCatching { ReadyDubbingPack.openInstalled(root, id) }.getOrNull()
        status.value = current.copy(selection = current.selection.copy(pack = pack, invalid = pack == null))
    }

    @Synchronized fun import(uri: Uri) {
        val zip = File.createTempFile("ready-dubbing-", ".zip", staging)
        try {
            val input = requireNotNull(resolver.openInputStream(uri))
            input.use { stream ->
                zip.outputStream().buffered().use { output ->
                    val buffer = ByteArray(32 * 1024)
                    var total = 0L
                    while (true) {
                        val count = stream.read(buffer)
                        if (count < 0) break
                        total += count
                        require(total <= 128L * 1024 * 1024) { "ZIP size limit" }
                        output.write(buffer, 0, count)
                    }
                }
            }
            val pack = ReadyDubbingPack.install(zip, root)
            val current = status.value
            val installed = current.installed + (pack.id to pack.title)
            check(preferences.edit().putString("catalog", JSONObject(installed).toString()).commit())
            status.value = current.copy(installed = installed)
        } finally {
            zip.delete()
        }
    }

    @Synchronized fun select(id: String?) {
        val current = status.value
        if (id == current.selection.id && current.selection.pack != null) return
        require(id == null || id in current.installed)
        val pack = id?.let { ReadyDubbingPack.openInstalled(root, it) }
        check(preferences.edit().putString("active", id).putBoolean("hybrid", false).commit())
        status.value = current.copy(selection = Selection(id, pack = pack))
    }

    @Synchronized fun setHybrid(enabled: Boolean) {
        val current = status.value
        check(current.selection.pack != null)
        check(preferences.edit().putBoolean("hybrid", enabled).commit())
        status.value = current.copy(selection = current.selection.copy(hybrid = enabled))
    }

    @Synchronized fun mediaFailed(pack: ReadyDubbingPack) {
        val current = status.value
        if (current.selection.pack === pack) {
            status.value = current.copy(selection = current.selection.copy(pack = null, invalid = true))
        }
    }
}
