// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.couchsubs.mobile.R
import com.couchsubs.mobile.Services
import com.couchsubs.mobile.core.VoiceRequest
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
    var stats by remember { mutableStateOf(dubber.liveStats.snapshot()) }
    var depth by remember { mutableStateOf(dubber.liveQueueDepth()) }
    var transport by remember { mutableStateOf(dubber.professionalTransportStatus()) }
    var secret by remember { mutableStateOf("") }
    var stored by remember { mutableStateOf(!settings.secrets.get("elevenlabs").isNullOrEmpty()) }
    var model by remember { mutableStateOf(settings.professionalModel) }
    var profile by remember { mutableStateOf(0) }
    var voiceId by remember(profile) { mutableStateOf(JSONObject(settings.professionalProfiles).optString(profiles[profile])) }
    var speaker by remember { mutableStateOf("") }
    var credits by remember { mutableStateOf(settings.professionalSessionLimit.toString()) }
    var status by remember { mutableStateOf("") }
    var testing by remember { mutableStateOf(false) }
    var confirmPreview by remember { mutableStateOf<Pair<VoiceRequest, Int>?>(null) }
    var confirmRecovery by remember { mutableStateOf<VoiceRequest?>(null) }
    var readyWarmAudio by remember { mutableStateOf(settings.experimentalReadyWarmAudio) }
    SwitchRow("Hazır WAV: sıcak ses çıkışı (deneysel)",
        "Telefon hoparlöründe ses çıkışını kısa süre yeniden kullanır. Hazır WAV ve ses kalitesi ayarları değişmez.",
        readyWarmAudio) {
        readyWarmAudio = it
        settings.experimentalReadyWarmAudio = it
    }
    var readPrompts by remember { mutableStateOf(settings.nativePromptDubbing) }
    if (settings.nativeTurkishDubbing) {
        SwitchRow("Kısa oyun komutlarını seslendir", "Türkçe okuma alanındaki kısa komutları düğme simgesi olmadan oku. Yeni sesler kredi kullanabilir.", readPrompts) {
            settings.nativePromptDubbing = it
            readPrompts = it
        }
    }
    var extraOcr by remember { mutableStateOf(settings.extraDubbingOcrVerification) }
    SwitchRow("Ek OCR doğrulaması (deneysel)", "Kapalı: CouchSubs okuma akışı. Açık: Türkçe kaynakta düşük güvenli metni tekrar doğrular; kısa replikler kaçabilir.", extraOcr) {
        settings.extraDubbingOcrVerification = it
        extraOcr = it
    }
    val example = "Merhaba. Bu, JARVIS Türkçe ses denemesidir."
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
            stats = dubber.liveStats.snapshot()
            depth = dubber.liveQueueDepth()
            transport = dubber.professionalTransportStatus()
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

    var rapidCapture by remember { mutableStateOf(settings.rapidDialogueCapture) }
    SwitchRow("Kısa replik tamponu (deneysel)", "OCR meşgulken seçili alanın kısa süreli karelerini saklar; güvenilir kısa diyalogları erken kabul eder. Isı koruması ve GTA 6 özel ekran akışı korunur.", rapidCapture) {
        settings.rapidDialogueCapture = it
        rapidCapture = it
    }
    var smartOcr by remember { mutableStateOf(settings.smartSubtitleOcr) }
    SwitchRow("Hızlı replik önceliği (deneysel)", "Bir parlaklık pikseli bile değişirse gerçek OCR yapılır. Kısa veya belirsiz replikler yeniden kullanılmaz. Hızlı okuma açıksa normal ısıda 150 ms hedeflenir; ısı koruması sürer.", smartOcr) {
        settings.smartSubtitleOcr = it
        smartOcr = it
    }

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
    var multiContext by remember { mutableStateOf(settings.experimentalMultiContext) }
    if (model == "eleven_v4_turbo") {
        SwitchRow("Kalıcı ElevenLabs bağlantısı (deneysel)", "Yeni replikler aynı bağlantıda ayrı bağlamlar kullanır. Gerçek hesap uyumu henüz doğrulanmadı; sorun olursa kapatın.", multiContext) {
            stop()
            settings.experimentalMultiContext = it
            multiContext = it
        }
    }
    Text("Canlı oturumda hesap kredisi kısa bir pencereyle takip edilir. Oturum sınırı, özel tarife ve belirsiz harcama koruması değişmez.")
    var speed by remember { mutableStateOf(settings.professionalPlaybackPercent) }
    val speeds = (100..150 step 5).toList()
    var ceiling by remember { mutableStateOf(settings.professionalAdaptiveCeilingPercent) }
    var adaptive by remember { mutableStateOf(settings.adaptiveDubbingSpeed) }
    fun speedLabel(value: Int) = "${value / 100}.${(value % 100).toString().padStart(2, '0')}x"
    TileLabel("Telefon taban hızı ${speedLabel(speed)}")
    for (group in speeds.chunked(4)) {
        Segmented(group.map(::speedLabel), group.indexOf(speed)) {
            speed = group[it]
            settings.professionalPlaybackPercent = speed
        }
    }
    SwitchRow("Akıllı konuşma hızı", "Repliklerin geliş aralığına ve bekleyen ses süresine göre hızı ayarlar.", adaptive) {
        settings.adaptiveDubbingSpeed = it
        adaptive = it
    }
    if (adaptive) {
        TileLabel("Akıllı hız üst sınırı ${speedLabel(ceiling)}")
        for (group in speeds.chunked(4)) {
            Segmented(group.map(::speedLabel), group.indexOf(ceiling)) {
                ceiling = group[it]
                settings.professionalAdaptiveCeilingPercent = ceiling
            }
        }
        Text("Akıllı modun taban hızı ${speedLabel(minOf(speed, ceiling))}.")
    }
    Text("Hız ayarı telefon ses çıkışında uygulanır. TV 1.00x hızda oynatır.")
    VoiceProfilePicker(profiles[profile]) { profile = it }
    Field(voiceId, { voiceId = it }, "Voice ID")
    SecondaryButton("Ses kimliğini kaydet", enabled = ElevenLabsVoice.voiceId.matches(voiceId.trim())) {
        stop()
        settings.professionalProfiles = JSONObject(settings.professionalProfiles).put(profiles[profile], voiceId.trim()).toString()
        val assignments = JSONObject(settings.professionalAssignments)
        if (assignments.optString("").isBlank()) {
            settings.professionalAssignments = assignments.put("", profiles[profile]).toString()
            status = "Voice ID, varsayılan ses olarak kaydedildi."
        } else {
            status = "Voice ID kaydedildi."
        }
    }
    Field(speaker, { speaker = it }, "Karakter adı (varsayılan ses için boş bırak)")
    SecondaryButton("Seçili sesi ata") {
        stop()
        settings.professionalAssignments = JSONObject(settings.professionalAssignments)
            .put(speaker.trim().lowercase(Locale.ROOT), profiles[profile]).toString()
        status = if (speaker.isBlank()) "Varsayılan ses kaydedildi." else "Karakter sesi kaydedildi."
    }
    Field(credits, {
        if (!state.enabled) {
            credits = it.filter(Char::isDigit).take(6)
            credits.toIntOrNull()?.takeIf { value -> value in 1..100_000 }?.let { value -> settings.professionalSessionLimit = value }
        }
    }, "Yeni oturum kredi üst sınırı")
    SecondaryButton("Ücretli seslendirmeyi başlat", enabled = stored && settings.dubbingEnabled && !state.enabled && !state.uncertain &&
        (credits.toIntOrNull() ?: 0) in 1..100_000) {
        if (!dubber.professional.enable(credits.toIntOrNull() ?: 0)) status = "Oturum başlatılamadı."
        state = dubber.professional.state()
    }
    val sample = voiceId.trim().takeIf(ElevenLabsVoice.voiceId::matches)?.let { VoiceRequest(example, it, model) }
    SecondaryButton("Bağlantıyı sına (ücretsiz)", enabled = stored && !testing) {
        val selected = voiceId.trim().takeIf { it.isNotEmpty() }?.let { VoiceRequest(example, it, model) }
        testing = true
        scope.launch {
            try {
                status = withContext(Dispatchers.IO) { dubber.checkProfessionalConnection(selected) }
            } finally {
                testing = false
            }
        }
    }
    val previewLimit = credits.toIntOrNull() ?: 0
    SecondaryButton("Telefonda tek replik dene", enabled = stored && !testing && !state.enabled &&
        !state.uncertain && sample != null && previewLimit in 1..100_000) {
        sample?.let { confirmPreview = it to previewLimit }
    }
    confirmPreview?.let { (request, limit) ->
        AlertDialog(
            onDismissRequest = { confirmPreview = null },
            title = { Text("Ücretli ses denemesini onayla") },
            text = { Text("Telefonda şu Türkçe replik çalınır: “${request.text}” Arşivde bulunamazsa en fazla $limit krediye izin verilir.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmPreview = null
                    testing = true
                    scope.launch {
                        try {
                            val queued = withContext(Dispatchers.IO) { dubber.previewProfessional(request, limit) }
                            status = if (queued) "Deneme sesi telefon oynatma kuyruğunda." else "Deneme sesi hazırlanamadı."
                            state = dubber.professional.state()
                        } finally {
                            testing = false
                        }
                    }
                }) { Text("Onayla ve dene") }
            },
            dismissButton = { TextButton(onClick = { confirmPreview = null }) { Text("Vazgeç") } },
        )
    }
    GhostButton("Ücretli seslendirmeyi durdur") { stop() }
    if (state.enabled) {
        Text("Ücretli oturum açık · Sınır ${state.limit} · Ayrılan ${state.reserved} · Kalan ${state.remaining}")
    } else {
        Text("Ücretli oturum kapalı · Yeni sınır ${credits.toIntOrNull() ?: 0}")
        if (state.limit > 0) Text("Önceki oturum/deneme: ayrılan ${state.reserved} · kalan ${state.remaining}")
    }
    if (state.uncertain) {
        Text("Belirsiz sağlayıcı isteği var. Yeni ücretli istekler durduruldu.")
        SecondaryButton("Hesabı doğrula ve kilidi kaldır", enabled = stored && !testing && sample != null) {
            confirmRecovery = sample
        }
    }
    confirmRecovery?.let { request ->
        AlertDialog(
            onDismissRequest = { confirmRecovery = null },
            title = { Text("Kredi güvenlik kilidini kaldır") },
            text = { Text("ElevenLabs hesap ve API anahtarı kullanımını kontrol ettiysen ve önceki isteğin ücretlendirilmiş olabileceğini kabul ediyorsan devam et. Yalnız ücretsiz hesap/model/ses denetimi yapılır. Önceki ücret iade edilmez, ses isteği otomatik tekrarlanmaz ve ücretli oturum kendiliğinden açılmaz.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmRecovery = null
                    testing = true
                    scope.launch {
                        try {
                            val recovered = withContext(Dispatchers.IO) { dubber.recoverProfessional(request) }
                            status = if (recovered) "Kilit kaldırıldı. İstersen yeni kredi sınırlı oturum başlat." else "Kilit kaldırılamadı. Hesabı ve Voice ID'yi kontrol et."
                            state = dubber.professional.state()
                        } finally { testing = false }
                    }
                }) { Text("Kontrol ettim, kilidi kaldır") }
            },
            dismissButton = { TextButton(onClick = { confirmRecovery = null }) { Text("Vazgeç") } },
        )
    }
    val capture by com.couchsubs.mobile.service.LiveState.status.collectAsState()
    if (capture.youtube) {
        Text(stringResource(R.string.youtube_frame_counts, capture.framesReceived, capture.youtubeOcrSubmitted, capture.youtubeOcrRead))
        capture.youtubeCaptureIssue?.let { Text(it) }
    }
    TileLabel("Canlı dublaj tanılama (uygulama açılışından beri)")
    Text(transport)
    Text("Kare tamponu: kaydedilen ${stats.bufferedFrames} · tampondan alınan ${stats.recoveredFrames} · süre/kapasite nedeniyle çıkarılan ${stats.droppedFrames}")
    Text("Bekleyen ses (tahmini/ölçülen): ${dubber.pendingSpeechMs() / 1000.0} sn")
    Text("Çeviri kuyruğundan çıkarılan: ${stats.translationDropped}")
    Text("Hızlı replik OCR: gerçek okuma ${stats.smartFresh} · birebir kare yeniden kullanımı ${stats.smartReused}")
    Text("Yazılı OCR kareleri: ${stats.frames} · Altyazı kayıtları: ${stats.pairs} · HUD filtreleri: ${stats.hud}")
    Text("Ses istekleri: ${stats.offered} · Kuyruğa alınan: ${stats.queued} · Hazırlanan: ${stats.prepared} · Oynatılan: ${stats.played}")
    Text("Bekleyen hazırlık: ${depth.first} · Bekleyen oynatma: ${depth.second}")
    Text("Atlanan/iptal: ${stats.skipped} · Aşama hataları: ${stats.failed}")
    if (stats.lastIssue.isNotBlank()) Text("Son sorun: ${stats.lastIssue}")
    Text("Kare sayısı replik sayısı değildir. Oynatma ve hazırlama hataları aynı replikte görülebilir. TV için oynatma, gönderim anlamındadır.")
    GhostButton("WAV arşivini dışa aktar") { export.launch("jarvis-wav.zip") }
    GhostButton("WAV arşivini içe aktar") { import.launch(arrayOf("application/zip", "application/octet-stream")) }
    state.issue?.let { Text(it) }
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
