// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.service

import android.content.Context
import android.net.Uri
import com.couchsubs.mobile.core.ReadyDubbingPack
import com.couchsubs.mobile.core.ReadyCueIndex
import com.couchsubs.mobile.core.SQLiteReadyCueIndex
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** App-private installs and selection. Call disk operations on an I/O worker. */
internal class ReadyPackStore(context: Context) {
    private val resolver = context.contentResolver
    private val staging = context.cacheDir
    private val root = File(context.noBackupFilesDir, "ready-dubbing")
    private val preferences = context.getSharedPreferences("ready-dubbing", Context.MODE_PRIVATE)

    data class Selection(val id: String?, val hybrid: Boolean = false, val pack: ReadyDubbingPack? = null,
                         val invalid: Boolean = false, val index: ReadyCueIndex? = null,
                         val members: List<String> = listOfNotNull(id))
    data class State(val selection: Selection, val installed: Map<String, String>)

    private fun savedSelection(): Selection {
        val activeId = preferences.getString("active", null)
        val encoded = preferences.getString("active-group", null)
        val members = if (encoded == null) listOfNotNull(activeId) else runCatching {
            val json = JSONArray(encoded)
            require(json.length() in 2..ReadyDubbingPack.MAX_GROUP_PACKS)
            (0 until json.length()).map(json::getString).also { require(it.distinct().size == it.size) }
        }.getOrElse { return Selection("invalid-ready-group", invalid = true, members = emptyList()) }
        return Selection(activeId ?: members.firstOrNull(), preferences.getBoolean("hybrid", false), members = members)
    }
    private val catalog = runCatching {
        val json = JSONObject(preferences.getString("catalog", "{}") ?: "{}")
        json.keys().asSequence().associateWith(json::getString)
    }.getOrDefault(emptyMap())
    private val status = MutableStateFlow(State(savedSelection(), catalog))
    val state = status.asStateFlow()

    @Synchronized fun restore() {
        val current = status.value
        val ids = current.selection.members
        if (ids.isEmpty()) return
        if (current.selection.pack != null || current.selection.invalid) return
        val loaded = runCatching { require(ids.all { it in current.installed }); load(ids, current.selection.hybrid) }.getOrNull()
        status.value = current.copy(selection = loaded ?: current.selection.copy(invalid = true))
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

    fun select(id: String?) = selectGroup(listOfNotNull(id))

    @Synchronized fun selectGroup(ids: List<String>) {
        val current = status.value
        require(ids.size <= ReadyDubbingPack.MAX_GROUP_PACKS && ids.distinct().size == ids.size &&
            ids.all { it in current.installed })
        val members = ids.sorted()
        if (members == current.selection.members && current.selection.pack != null) return
        val next = if (members.isEmpty()) Selection(null) else load(members, false)
        // Single selections remain readable by older versions; older builds never guess a group.
        val edit = preferences.edit().putString("active", members.singleOrNull()).putBoolean("hybrid", false)
        if (members.size > 1) edit.putString("active-group", JSONArray(members).toString()) else edit.remove("active-group")
        if (!edit.commit()) {
            next.index?.close()
            error("Hazır paket seçimi kaydedilemedi.")
        }
        status.value = current.copy(selection = next)
        current.selection.index?.close()
    }

    private fun load(ids: List<String>, hybrid: Boolean): Selection {
        val pack = ReadyDubbingPack.openGroup(root, ids)
        return Selection(pack.id, hybrid, pack, index = SQLiteReadyCueIndex.create(pack.cues), members = ids)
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
            status.value = current.copy(selection = current.selection.copy(pack = null, invalid = true, index = null))
            current.selection.index?.close()
        }
    }
}
