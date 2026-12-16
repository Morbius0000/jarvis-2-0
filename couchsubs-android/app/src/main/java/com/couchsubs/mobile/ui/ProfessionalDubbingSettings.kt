// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.couchsubs.mobile.Services
import com.couchsubs.mobile.service.ElevenLabsVoice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale

private val profiles = listOf("Serkan Demirci", "Nergis", "Melis Akcan", "Deniz", "Kutay Altan", "Yakup Yesil", "Marcus", "Lisa", "James")

@Composable
internal fun ProfessionalDubbingSettings() {
    val settings = Services.settings
    val dubber = Services.dubber
    val scope = rememberCoroutineScope()
    val resolver = LocalContext.current.contentResolver
    var state by remember { mutableStateOf(dubber.professional.state()) }
    var secret by remember { mutableStateOf("") }
    var stored by remember { mutableStateOf(!settings.secrets.get("elevenlabs").isNullOrEmpty()) }
    var model by remember { mutableStateOf(settings.professionalModel) }
    var profile by remember { mutableStateOf(0) }
    var voiceId by remember(profile) { mutableStateOf(JSONObject(settings.professionalProfiles).optString(profiles[profile])) }
    var speaker by remember { mutableStateOf("") }
    var credits by remember { mutableStateOf("200") }
    var status by remember { mutableStateOf("") }
    fun stop() {
        dubber.professional.stop()
        dubber.stop()
        state = dubber.professional.state()
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) scope.launch {
            status = withContext(Dispatchers.IO) {
                runCatching { checkNotNull(resolver.openOutputStream(uri)).use(dubber.voiceArchive::exportTo) }
                    .fold({ "Ses arşivi dışa aktarıldı." }, { "Ses arşivi dışa aktarılamadı." })
            }
        }
    }
    val import = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            status = withContext(Dispatchers.IO) {
                runCatching { checkNotNull(resolver.openInputStream(uri)).use(dubber.voiceArchive::importFrom) }
                    .fold({ "$it geçerli kayıt işlendi." }, { "Arşiv okunamadı veya geçersiz kayıt içeriyor." })
            }
        }
    }
    LaunchedEffect(dubber) {
        while (true) {
            state = dubber.professional.state()
            delay(500)
        }
    }
    var professional by remember { mutableStateOf(settings.professionalDubbing) }
    SwitchRow("ElevenLabs", "Oturum açılana kadar yalnızca mevcut ses arşivi kullanılır.", professional) {
        stop()
        settings.professionalDubbing = it
        professional = it
    }
    if (!professional) return

    Field(secret, { secret = it }, "ElevenLabs API anahtarı", secret = true)
    SecondaryButton(if (stored) "Anahtarı değiştir" else "Anahtarı kaydet", enabled = secret.isNotBlank()) {
        stop()
        val newKey = secret.trim()
        scope.launch {
            stored = withContext(Dispatchers.IO) { runCatching {
                    settings.secrets.put("elevenlabs", newKey)
                    settings.secrets.get("elevenlabs") == newKey
                }.getOrDefault(false) }
            if (stored) secret = ""
            status = if (stored) "Anahtar cihazda saklandı." else "Anahtar saklanamadı."
        }
    }
    if (stored) GhostButton("Anahtarı kaldır") {
        stop()
        settings.secrets.put("elevenlabs", null)
        stored = false
    }
    TileLabel("ElevenLabs modeli")
    Segmented(listOf("v4 Turbo", "v4"), ElevenLabsVoice.models.indexOf(model).coerceAtLeast(0)) {
        stop()
        model = ElevenLabsVoice.models[it]
        settings.professionalModel = model
    }
    VoiceProfilePicker(profiles[profile]) { profile = it }
    Field(voiceId, { voiceId = it }, "Voice ID")
    SecondaryButton("Ses kimliğini kaydet", enabled = ElevenLabsVoice.voiceId.matches(voiceId.trim())) {
        stop()
        settings.professionalProfiles = JSONObject(settings.professionalProfiles).put(profiles[profile], voiceId.trim()).toString()
    }
    Field(speaker, { speaker = it }, "Karakter adı (varsayılan ses için boş bırak)")
    SecondaryButton("Seçili sesi ata") {
        stop()
        settings.professionalAssignments = JSONObject(settings.professionalAssignments)
            .put(speaker.trim().lowercase(Locale.ROOT), profiles[profile]).toString()
        status = if (speaker.isBlank()) "Varsayılan ses kaydedildi." else "Karakter sesi kaydedildi."
    }
    Field(credits, { credits = it.filter(Char::isDigit).take(6) }, "Oturum kredi üst sınırı")
    SecondaryButton("Ücretli seslendirmeyi başlat", enabled = stored && settings.dubbingEnabled && !state.enabled && !state.uncertain &&
        (credits.toIntOrNull() ?: 0) in 1..100_000) {
        if (!dubber.professional.enable(credits.toIntOrNull() ?: 0)) status = "Oturum başlatılamadı."
        state = dubber.professional.state()
    }
    GhostButton("Ücretli seslendirmeyi durdur") { stop() }
    Text("Ayrılan tahmini kredi ${state.reserved} · Kalan ${state.remaining}")
    if (state.uncertain) Text("Belirsiz sağlayıcı isteği var. Yeni ücretli istekler durduruldu.")
    GhostButton("WAV arşivini dışa aktar") { export.launch("jarvis-wav.zip") }
    GhostButton("WAV arşivini içe aktar") { import.launch(arrayOf("application/zip", "application/octet-stream")) }
    if (status.isNotEmpty()) Text(status)
}

@Composable
private fun VoiceProfilePicker(label: String, selected: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    androidx.compose.foundation.layout.Box {
        RowItem("Ses profili", label, onClick = { open = true })
        androidx.compose.material3.DropdownMenu(open, { open = false }) {
            profiles.forEachIndexed { index, name ->
                androidx.compose.material3.DropdownMenuItem(text = { Text(name) }, onClick = {
                    open = false
                    selected(index)
                })
            }
        }
    }
}
