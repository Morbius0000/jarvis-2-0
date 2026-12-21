// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import com.couchsubs.mobile.BuildConfig
import com.couchsubs.mobile.R
import com.couchsubs.mobile.Services
import com.couchsubs.mobile.account.Backend
import com.couchsubs.mobile.account.SessionHealth
import com.couchsubs.mobile.account.Telemetry
import com.couchsubs.mobile.core.ConnectStep
import com.couchsubs.mobile.core.ConnectingHint
import com.couchsubs.mobile.core.CropRegion
import com.couchsubs.mobile.core.PhoneChatMemory
import com.couchsubs.mobile.core.ScreenNotices
import com.couchsubs.mobile.core.ScreenPhoneFollow
import com.couchsubs.mobile.ocr.CopiedPhoneImage
import com.couchsubs.mobile.core.DemoTranslator
import com.couchsubs.mobile.core.watched
import com.couchsubs.mobile.core.GamePackLibrary
import com.couchsubs.mobile.core.GameSense
import com.couchsubs.mobile.core.LinePool
import com.couchsubs.mobile.packs.PackStore
import com.couchsubs.mobile.core.PackLookup
import com.couchsubs.mobile.core.ScreenTranslation
import com.couchsubs.mobile.core.SubtitleEvent
import com.couchsubs.mobile.core.SubtitlePairing
import com.couchsubs.mobile.core.SubtitlePipeline
import com.couchsubs.mobile.core.SubtitleServer
import com.couchsubs.mobile.core.TextTranslator
import com.couchsubs.mobile.ocr.RegionPixels
import com.couchsubs.mobile.ocr.SubtitleReader
import com.couchsubs.mobile.remoteplay.ConsoleDiscovery
import com.couchsubs.mobile.remoteplay.ConsoleFinder
import com.couchsubs.mobile.remoteplay.ConsoleKind
import com.couchsubs.mobile.remoteplay.DisconnectKind
import com.couchsubs.mobile.remoteplay.FrameSource
import com.couchsubs.mobile.remoteplay.YoutubeFrameSource
import com.couchsubs.mobile.core.YoutubeSubtitleGate
import com.couchsubs.mobile.core.Reading
import com.couchsubs.mobile.remoteplay.FrameSourceFactory
import com.couchsubs.mobile.remoteplay.RegisteredConsole
import com.couchsubs.mobile.remoteplay.FrameSources
import com.couchsubs.mobile.remoteplay.NativeBridge
import com.couchsubs.mobile.remoteplay.SampleFrameSource
import com.couchsubs.mobile.remoteplay.SessionState
import com.couchsubs.mobile.remoteplay.StreamSession
import com.couchsubs.mobile.settings.AppSettings
import com.couchsubs.mobile.settings.EngineChoice
import com.couchsubs.mobile.settings.SubtitleTarget
import com.couchsubs.mobile.translation.AiModel
import com.couchsubs.mobile.translation.AiProvider
import com.couchsubs.mobile.translation.AiTranslator
import com.couchsubs.mobile.translation.DeepLTranslator
import com.couchsubs.mobile.translation.Glossary
import com.couchsubs.mobile.translation.MlKitTranslator
import com.couchsubs.mobile.translation.ModelDownloadProblem
import com.couchsubs.mobile.translation.ModelDownloadRecovery
import com.couchsubs.mobile.translation.TranslationCache
import com.couchsubs.mobile.ui.ConsoleText
import com.couchsubs.mobile.ui.MainActivity
import com.couchsubs.mobile.xbox.XboxError
import com.couchsubs.mobile.xbox.XboxStreamSession
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Çeviri sürerken çalışan ön plan hizmeti (kalıcı bildirimle): PS5 oturumu → kare → yazı tanıma → paket/çeviri →
 * SSE sunucusu (TV) ve telefon ekranı. Ekran kapansa ya da uygulama arka plana geçse de okuma sürer.
 */
class TranslationService : Service() {
    companion object {
        private const val TAG = "CouchSubsService"
        /** PS5'e ulaşılamıyor notunun TV'de kalma süresi (Mac, iPhone, Windows ile aynı). */
        private const val UNREACHABLE_NOTE_MS = 8000
        private val WHOLE_FRAME = CropRegion(0.0, 1.0, 0.0, 1.0)
        /** Değişmeyen bölgenin son okuması kaç kare yeniden kullanılır (Mac/iPhone/Windows ReadScheduler ile aynı). */
        private const val DEFAULT_MAX_REUSE = 20
        private const val FAST_MAX_REUSE = 2
        private const val CHANNEL = "translation"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_YOUTUBE = "com.couchsubs.mobile.YOUTUBE_CAPTURE"
        private const val ACTION_YOUTUBE_PAUSE = "com.couchsubs.mobile.YOUTUBE_PAUSE"
        private const val EXTRA_CONSENT = "projectionConsent"
        private const val EXTRA_REGION = "projectionRegion"
        private const val EXTRA_PORTRAIT = "projectionPortraitRegion"

        fun startYoutube(context: Context, consent: Intent, crop: CropRegion, portrait: CropRegion = crop): Boolean {
            if (Build.VERSION.SDK_INT < 34 ||
                current?.begun == true || LiveState.status.value.running) return false
            LiveState.update { it.copy(error = null, youtubeProjectionReady = false) }
            context.startForegroundService(Intent(context, TranslationService::class.java).apply {
                action = ACTION_YOUTUBE
                putExtra(EXTRA_CONSENT, consent)
                putExtra(EXTRA_REGION, doubleArrayOf(crop.top, crop.bottom, crop.left, crop.right))
                putExtra(EXTRA_PORTRAIT, doubleArrayOf(portrait.top, portrait.bottom, portrait.left, portrait.right))
            })
            return true
        }

        fun youtubeRegion(crop: CropRegion, portrait: Boolean? = null) {
            val service = current?.takeIf { it.youtube } ?: return
            synchronized(service.youtubeDispatch) {
                service.region = service.youtubeCrops.save(crop, portrait ?: service.youtubeCrops.isPortrait)
                service.flushYoutube("geometry")
            }
        }

        fun refreshYoutubePreview() { FramePreview.youtubeReset(clear = false) }

        internal fun youtubeCapturedFrames(): Long =
            (current?.session as? YoutubeFrameSource)?.framesReceived ?: 0

        internal data class YoutubeCaptureProgress(val epoch: Int, val submitted: Long, val ocrReads: Long)

        internal fun youtubeCaptureProgress(): YoutubeCaptureProgress? = current?.takeIf { it.youtube }?.let {
            YoutubeCaptureProgress(it.youtubeEpoch, it.youtubeOcrSubmitted.get(), it.youtubeOcrRead.get())
        }

        internal fun testYoutubeControls(vararg frames: Pair<Reading, Long>): List<Boolean> {
            check(BuildConfig.DEBUG)
            val service = checkNotNull(current?.takeIf { it.youtube })
            return synchronized(service.youtubeDispatch) {
                check(!service.youtubePaused && !youtubeUiVisible)
                frames.map { (reading, capturedAt) -> service.admitsYoutubeSubtitles(reading, capturedAt) }
            }
        }

        fun pauseYoutube(paused: Boolean) {
            current?.takeIf { it.youtube }?.setYoutubePaused(paused)
        }

        private const val ACTION_STOP = "com.couchsubs.mobile.STOP"
        /** PS5'e çalışan oyunun sorulma aralığı (ortak havuz). */
        private const val GAME_PROBE_MS = 2 * 60 * 1000L
        /** TV bağlantısı koptuktan sonra en çok bu kadar "yeniden bağlanılıyor" gösterilir (Mac/iPhone/Windows ile aynı). */
        const val TV_RECONNECT_MS = 60_000L

        fun start(context: Context) {
            context.startForegroundService(Intent(context, TranslationService::class.java))
        }

        /** Sıradaki başlatma deneme modunda mı (bkz. [startDemo]); hizmet başlarken okunup sıfırlanır. */
        @Volatile private var demoRequested = false

        /**
         * Deneme modu: konsol, hesap ve TV olmadan kodda çizilmiş örnek karelerle ([SampleFrameSource]) çeviri başlar;
         * hattın geri kalanı (yazı tanıma, çeviri, telefon/TV) gerçekteki gibi çalışır (iPhone ve Mac ile aynı).
         */
        fun startDemo(context: Context) {
            demoRequested = true
            start(context)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, TranslationService::class.java).setAction(ACTION_STOP))
        }

        /**
         * "Yeniden bağlan": konsol oturumu kapatılıp yenisi açılır, çeviri sürer. Eskiden oturum yeniden denemeyi
         * bırakınca (görüntü gelmiyor, PS5'te Uzaktan Oynatma çöktü) ya da uzun süre bağlanamayınca tek çare çeviriyi ya
         * da uygulamayı kapatıp açmaktı (Mac/iPhone ile aynı).
         */
        fun reconnect() {
            val service = current ?: return
            runCatching { service.background.execute { service.reconnectSession() } }
        }

        /** Çalışan hizmet ("ekranı çevir" düğmesi buraya gelir). */
        @Volatile private var current: TranslationService? = null
        @Volatile private var youtubeUiVisible = true

        /** Uygulamanın ekranı arka plana geçti (MainActivity.onStop): arka plan süresi ısı satırına yazılır (iPhone ile aynı). */
        fun appLeft() {
            youtubeUiVisible = false
            val service = current ?: return
            (service.session as? YoutubeFrameSource)?.setJarvisVisible(false)
            if (service.backgroundSince != 0L) return
            service.backgroundSince = System.currentTimeMillis()
            // Kalıcı günlüğe (breadcrumb): arka planda kopan bağlantılar (Wi-Fi güç tasarrufu, pil kısıtı) ayırt edilsin.
            if (service.startedAt > 0 && !service.destroyed) Backend.breadcrumb("uygulama arka plana geçti; çeviri sürüyor")
        }

        /** Uygulamanın ekranı öne geldi (MainActivity.onStart): arka planda geçen süre ve şimdiki ısı günlüğe yazılır. */
        fun appReturned() {
            youtubeUiVisible = true
            FramePreview.youtubeInterrupted()
            val service = current ?: return
            (service.session as? YoutubeFrameSource)?.setJarvisVisible(true)
            if (service.backgroundSince == 0L) return
            if (service.startedAt > 0 && !service.destroyed)
                Backend.breadcrumb("uygulama öne geldi; arka planda ${(System.currentTimeMillis() - service.backgroundSince) / 1000} sn kaldı")
            service.writeThermal(force = true)
            service.backgroundSince = 0L
        }

        /**
         * "Ekranı çevir": PS5'in şu anki karesinin tamamı bir kez okunur, yazı grupları tek istekte çevrilir; sonuçlar
         * telefonda ve TV'de yazının yerinde görünür. Çeviri sürerken ya da sonuçlar ekrandayken yeniden çağrılmak onları
         * kaldırır (Mac'in ekranı çevir kısayolu ve iPhone ile aynı). Çeviri çalışmıyorsa false.
         */
        fun resolvePairing(id: String, accept: Boolean) {
            val pairing = liveServer?.pairing
            val host = pairing?.pending?.takeIf { it.id == id }?.host.orEmpty()
            val resolved = pairing?.resolve(id, accept) == true
            if (resolved && accept) adoptPairedTv(host)
            Log.i(TAG, "TV eşleştirme isteği ${if (accept) "onaylandı" else "reddedildi"}${if (resolved) "" else " (istek artık geçerli değil)"}")
            // Onaylanan istek geçersizdiyse (süresi doldu, TV yeniden denedi) bekleyen yeni istek hemen gösterilir; yeni
            // istek yoksa "süresi doldu" yazılır (iPhone ve Mac ile aynı).
            val pending = pairing?.pending
            LiveState.update { it.copy(pairing = pending, error = if (accept && !resolved && pending == null) current?.getString(R.string.tv_pair_expired) else it.error) }
            if (pairing != null) syncPairing(pairing)
        }

        @Volatile private var pairingWatch: Thread? = null

        /**
         * TV'nin kendisi başlattığı eşleşme onaylandı: TV, listeden seçilmiş gibi kaydedilir (adres, marka, ad; TV izni/jetonu
         * TV açılırken alınır; bkz. [com.couchsubs.mobile.tv.PairedTv]) ve çeviri sürüyorsa TV bekçisi bu TV için kurulur.
         * Eskiden yalnız altyazı anahtarı TV'ye gidiyordu: TV kaydı olmadığı için bekçi (otomatik açma) hiç çalışmıyor, ana
         * ekranda TV kartı çıkmıyordu (Mac, iPhone, Windows ile aynı).
         */
        private fun adoptPairedTv(host: String) {
            val settings = Services.settings
            if (!com.couchsubs.mobile.tv.PairedTv.shouldAdopt(host, settings.installedTv)) return
            Thread({
                val found = runCatching { com.couchsubs.mobile.tv.PairedTv.identify(host) }.getOrNull()
                if (found == null) { Log.i(TAG, "Eşleşen TV'nin türü anlaşılamadı ($host); TV kaydedilmedi"); return@Thread }
                if (!com.couchsubs.mobile.tv.PairedTv.shouldAdopt(host, settings.installedTv)) return@Thread
                settings.installedTv = com.couchsubs.mobile.tv.TvChoice.select(null, found)
                settings.tvName = found.name
                // "Yalnız bu telefonda" seçiliyken TV eşlenirse altyazı TV'ye gider (TV seçilince olduğu gibi).
                if (!settings.target.showsOnTv) settings.target = com.couchsubs.mobile.settings.SubtitleTarget.TV
                Log.i(TAG, "Eşleşen TV kaydedildi: ${found.brand} ${found.host}")
                current?.let { service -> service.server?.accessKey?.let { key -> service.launchTv(key) } }
            }, "CouchSubs paired TV").apply { isDaemon = true }.start()
        }

        /**
         * Arayüzdeki isteği sunucudaki bekleyen istekle eşitler. İstek geldiğinde, bir ekran öne geldiğinde ve istek
         * beklerken saniyede bir çağrılır: gösterilemeyen istek kaybolmaz, süresi dolan ya da yerini yenisi alan istek
         * ekranda kalmaz (iPhone'daki `syncTVPairing` ile aynı). Çeviri durunca sunucu eşleştirmeyi kapatır, izleme biter.
         */
        fun syncPairing(pairing: SubtitlePairing? = liveServer?.pairing) {
            val pending = pairing?.pending
            LiveState.update { if (it.pairing != pending) it.copy(pairing = pending) else it }
            if (pairing == null || pending == null) return
            synchronized(this) {
                if (pairingWatch != null) return
                pairingWatch = Thread({
                    try {
                        while (true) {
                            Thread.sleep(1000)
                            val waiting = pairing.pending
                            LiveState.update { if (it.pairing != waiting) it.copy(pairing = waiting) else it }
                            if (waiting == null) break
                        }
                    } catch (_: InterruptedException) {
                    } finally { synchronized(this) { pairingWatch = null } }
                }, "CouchSubs TV pairing").apply { isDaemon = true; start() }
            }
        }
        fun viewerAddress(): String? {
            val host = localHost() ?: return null
            return "http://$host:${current?.subtitlePort ?: 8787}/obs?k=${Services.settings.subtitleAccessKey}"
        }
        /** "Başka bir cihazda göster" adresi (QR kodu da bundan): telefonun ev ağındaki adresi ve erişim anahtarı. */
        fun secondScreenAddress(): String? {
            val host = localHost() ?: return null
            return com.couchsubs.mobile.core.SecondScreen.address(host, current?.subtitlePort ?: 8787, Services.settings.subtitleAccessKey)
        }
        private fun localHost(): String? = runCatching {
            java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())
                .filter { it.isUp && !it.isLoopback }.sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
                .flatMap { java.util.Collections.list(it.inetAddresses) }
                .firstOrNull { it is java.net.Inet4Address && com.couchsubs.mobile.core.SubtitleAccess.isLocalPeer(it) }?.hostAddress
        }.getOrNull()
        fun renewAccessKey() {
            val key = Services.settings.renewSubtitleAccessKey()
            liveServer?.rotateKey(key)
            current?.launchTv(key)
            LiveState.update { it.copy(pairing = null) }
        }
        /** Ayarlar'da "Konuşan adını renklendir" değişti: çeviri sürüyorsa sonraki satırlar hemen yeni ayarla gider. */
        fun setSpeakerColors(on: Boolean) {
            liveServer?.speakerColors = on
        }

        /** "Ekran yazılarını altyazıdan ayır" değişti: TV yeni çizimi hemen alır (style olayı). */
        fun setTextApart(on: Boolean) {
            val server = liveServer ?: return
            server.setApart = on
            server.sendStyle(Services.settings.style)
        }
        fun translateScreen(): Boolean {
            val service = current ?: return false
            service.toggleScreen()
            return true
        }

        /** Çeviri sürerken açık altyazı sunucusu ("TV'de test et" için). */
        @Volatile private var liveServer: SubtitleServer? = null

        /**
         * Deneme altyazısı (iPhone'daki "Deneme altyazısı gönder"): TV'de ya da telefon ekranında yazının nasıl
         * göründüğü. Çeviri çalışmıyorsa (TV bağlı değil) false.
         */
        fun sendTestSubtitle(text: String): Boolean {
            val server = liveServer ?: return false
            server.sendSubtitle(text, 8000)
            return true
        }

        /** Altyazı sunucusuna bağlı TV sayısı (telefonun kendi altyazı ekranı sayılmaz); çeviri çalışmıyorsa 0. */
        fun connectedTvs(): Int = liveServer?.connectedClients ?: 0

        /**
         * Çeviri dışında açılan bekleme sunucusu ("TV'yi eşle" ve deneme altyazısı; iPhone `openTVPairing` ile aynı): TV
         * uygulaması telefonu bulup eşleşebilsin diye altyazı sunucusu iki dakika açık kalır. Çeviri başlayınca kapanır
         * (aynı kapıyı oturumun sunucusu açar). Eskiden Android'de eşleşme yalnız çeviri sürerken yapılabiliyordu.
         */
        @Volatile private var standby: SubtitleServer? = null
        private val standbyTimer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { Thread(it, "CouchSubs standby").apply { isDaemon = true } }
        private var standbyClose: java.util.concurrent.ScheduledFuture<*>? = null
        /** Bekleme sunucusuna TV bağlanınca gönderilecek deneme altyazısı. */
        @Volatile private var pendingTest: String? = null
        const val STANDBY_MS = 120_000L

        /** "TV'yi eşle": çeviri sürüyorsa onun sunucusunda, değilse bekleme sunucusunda 2 dakikalık eşleşme açılır. */
        fun openPairing(context: Context): Boolean {
            liveServer?.let { live ->
                live.pairing.open()
                return true
            }
            return openStandby(context)
        }

        /** "TV'de test et" (Ayarlar › TV görüntüyü büyütüyor mu): çerçeveler TV'de bir dakika durur, örnek altyazı da gider. */
        fun zoomTest(context: Context, text: String): Boolean {
            liveServer?.let { it.sendStyle(Services.settings.style); it.sendZoomTest() }
            return testSubtitle(context, text)
        }

        /**
         * Deneme altyazısı her zaman gönderilebilir (iPhone ile aynı): çeviri sürmüyorsa bekleme sunucusu açılır, TV
         * uygulaması bağlanınca altyazı gider. Sunucu açılamazsa false.
         */
        fun testSubtitle(context: Context, text: String): Boolean {
            val server = liveServer
            if (server != null && (standby == null || server.connectedClients > 0)) {
                server.sendSubtitle(text, 8000)
                return true
            }
            pendingTest = text
            return openStandby(context)
        }

        @Synchronized private fun openStandby(context: Context): Boolean {
            standby?.let { open ->
                open.pairing.open()
                scheduleStandbyClose()
                return true
            }
            if (current != null) return false
            val settings = Services.settings
            val app = context.applicationContext
            val server = SubtitleServer(instanceId = installationId(app), key = settings.subtitleAccessKey,
                obsOverlay = runCatching { app.assets.open("obs-overlay.html").bufferedReader().use { it.readText() } }.getOrDefault(""),
                secondScreenPage = runCatching { app.assets.open("second-screen.html").bufferedReader().use { it.readText() } }.getOrDefault(""))
            server.onPairingRequest = { _ -> syncPairing(server.pairing) }
            server.sendsToTv = true
            server.onClientsChanged = { count ->
                LiveState.update { it.copy(connectedTvs = count) }
                if (count > 0) pendingTest?.let { text ->
                    pendingTest = null
                    // Bağlanan TV önce görünümü (style) alır, sonra deneme altyazısını.
                    Thread({ Thread.sleep(500); server.sendSubtitle(text, 8000) }, "CouchSubs test subtitle").apply { isDaemon = true }.start()
                }
            }
            try {
                server.start()
            } catch (error: Exception) {
                Log.w(TAG, "Bekleme sunucusu açılamadı", error)
                return false
            }
            server.sendStyle(settings.style)
            server.pairing.open()
            standby = server
            liveServer = server
            scheduleStandbyClose()
            Log.i(TAG, "Bekleme sunucusu açıldı (TV eşleşmesi / deneme altyazısı)")
            return true
        }

        private fun scheduleStandbyClose() {
            standbyClose?.cancel(false)
            standbyClose = standbyTimer.schedule({ stopStandby() }, STANDBY_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        }

        /** Bekleme sunucusunu kapatır (süre doldu ya da çeviri başlıyor). */
        @Synchronized fun stopStandby() {
            val server = standby ?: return
            standby = null
            pendingTest = null
            standbyClose?.cancel(false)
            if (liveServer === server) liveServer = null
            runCatching { server.stop() }
            LiveState.update { it.copy(connectedTvs = 0, pairing = null) }
        }

        /** Bekleme sunucusu açık mı (Ayarlar'daki "eşleşme açık" notu). */
        val standbyOpen: Boolean get() = standby != null
    }

    @Volatile private var subtitlePort = 8787
    /** Her TV açma döngüsünün kuşağı: telefonun adresi değişince eski döngü biter, yenisi yeni adresle kurulur. */
    private val tvLaunchGeneration = java.util.concurrent.atomic.AtomicInteger()
    private var addressWatcher: com.couchsubs.mobile.tv.SenderAddressWatcher? = null

    /**
     * Telefonun ev ağı adresini izler (çeviri sürerken). Adres değişince (modem yeniden başladı, başka Wi-Fi) TV açma
     * döngüsü yeni adresle yeniden kurulur: LG ve Samsung'da açma komutu, Android TV'de adres komutu yeni sunucu adresini
     * TV'ye hemen götürür (Mac, iPhone ve Windows ile aynı). Eskiden TV eski adrese bağlanmaya çalışıp ağı taramaya düşüyordu.
     */
    private fun watchSenderAddress() {
        if (addressWatcher != null) return
        addressWatcher = com.couchsubs.mobile.tv.SenderAddressWatcher { old, new ->
            val key = server?.accessKey ?: return@SenderAddressWatcher
            if (destroyed) return@SenderAddressWatcher
            val line = com.couchsubs.mobile.tv.SenderAddressWatcher.line(old, new)
            Log.i(TAG, line)
            com.couchsubs.mobile.tv.TvRelocation.log(this).write(line)
            launchTv(key)
        }.also { it.start(this) }
    }

    private fun launchTv(key: String) {
        if (!settings.target.showsOnTv) return
        val generation = tvLaunchGeneration.incrementAndGet()
        val active = { !destroyed && server?.accessKey == key && tvLaunchGeneration.get() == generation }
        // Arka plan bekçileri TV'ye bağlanamayınca TV ağda yeniden aranır, kayıt güncellenir (bkz. TvRelocation).
        val relocate = { com.couchsubs.mobile.tv.TvRelocation.relocateForKeeper(this) }
        // Eşleştirme onayı bekleyen TV de bağlı sayılır: Samsung bekçisi onu kapatıp açmasın (#1709).
        val connected = { server?.tvConnectedOrPairing ?: false }
        com.couchsubs.mobile.tv.TvOpenRetry.clear()
        // Açma denemesinin sonucu ana ekrana gider (TV uygulaması bağlı değilken nedeni söylenir).
        val report: (com.couchsubs.mobile.tv.TvOpenProblem?) -> Unit = { problem ->
            val tv = settings.installedTv
            val shown = if (tv == null || connected() || !active()) null else com.couchsubs.mobile.tv.TvOpenProblem.shown(problem, tv.brand,
                hasKey = settings.secrets.get("tv.control.${tv.brand}.${tv.host}") != null)
            val before = LiveState.status.value.tvOpenProblem
            if (before != shown) LiveState.update { it.copy(tvOpenProblem = shown, hostPcDrift = if (shown == null) null else it.hostPcDrift,
                lgDevModeExpired = shown != null && it.lgDevModeExpired) }
            // Samsung'da açma ilk kez olmayınca (ya da "Otomatik açmayı dene"den sonra) TV'deki Host PC IP'ye bakılır.
            if (before == null && shown != null && tv?.brand == com.couchsubs.mobile.tv.TvBrand.SAMSUNG) checkHostPcDrift(tv.host, active)
            // LG'de açma ilk kez olmayınca TV yanıt verdiği hâlde geliştirici modu kapalı mı (Developer Mode süresi, #1725).
            if (before == null && shown != null && tv?.brand == com.couchsubs.mobile.tv.TvBrand.LG) checkLgDevMode(tv.host, active)
        }
        // Samsung: önce geliştirici bağlantısı (sdb `was_execute`); sdb portu kapalıysa beklemeden uzaktan kumandaya geçilir.
        // "resumed" (uygulama çalışıyor ama bağlı değil) 8002'ye düşmez; bağlanmazsa sdb ile kapatılıp açılır (#1248).
        val openWithSdb: (Boolean) -> com.couchsubs.mobile.tv.samsung.SdbOpen = open@{ restart ->
            val tv = settings.installedTv
            if (tv == null || tv.brand != com.couchsubs.mobile.tv.TvBrand.SAMSUNG ||
                !com.couchsubs.mobile.tv.android.AndroidTvInstaller.isReachable(tv.host, com.couchsubs.mobile.tv.samsung.SdbConnection.PORT)) {
                return@open com.couchsubs.mobile.tv.samsung.SdbOpen.FAILED
            }
            com.couchsubs.mobile.tv.samsung.SamsungInstaller(
                    host = tv.host,
                    profilesDirectory = java.io.File(noBackupFilesDir, "samsung"),
                    adbKey = { com.couchsubs.mobile.tv.samsung.AdbKey.loadOrCreate(java.io.File(noBackupFilesDir, "sdb/adbkey")) },
                    certificates = com.couchsubs.mobile.tv.samsung.SamsungCertificates(),
                    signIn = null,
                    log = com.couchsubs.mobile.tv.samsung.InstallLog(java.io.File(filesDir, "tvinstall.log")),
                ).openApp(restart)
        }
        // Gönderilmeyen açma isteği (kurulu olduğu doğrulanmadı) tvinstall.log'a da yazılır (Windows/Mac/iPhone ile aynı).
        val tvInstallLog = com.couchsubs.mobile.tv.samsung.InstallLog(java.io.File(filesDir, "tvinstall.log"))
        Thread({ runCatching {
            com.couchsubs.mobile.tv.TvSessionLauncher.launch(settings, subtitlePort, key,
                adbKeyFile = java.io.File(noBackupFilesDir, "adb/adbkey"), connected = connected,
                log = { Log.i(TAG, it) }, onOpenResult = report, openWithSdb = openWithSdb, installLog = tvInstallLog::write,
                relocate = relocate, active = active)
            // LG: PS tuşu TV'yi PS5'in girişine geçirince uygulama geri getirilir (Windows/Mac/iPhone bekçisiyle aynı).
            // Açık ve bağlı uygulamaya açma komutu gitmez (#1055; Mac, iPhone ve Windows ile aynı).
            com.couchsubs.mobile.tv.TvSessionLauncher.keepLgOpen(settings, subtitlePort, key, consolePort = { server?.consolePort },
                log = { Log.i(TAG, it) }, onOpenResult = report, connected = connected, relocate = relocate) { active() && settings.target.showsOnTv }
            // Samsung: TV uygulaması bağlı değilken arada bir (ya da "Otomatik açmayı dene"de hemen) yeniden açılır.
            com.couchsubs.mobile.tv.TvSessionLauncher.keepSamsungOpen(settings, subtitlePort, key, connected = connected,
                log = { Log.i(TAG, it) }, onOpenResult = report, openWithSdb = openWithSdb,
                lastResult = { LiveState.status.value.tvOpenProblem }, installLog = tvInstallLog::write, relocate = relocate,
                active = { active() && settings.target.showsOnTv })
        } }, "CouchSubs TV launch").apply { isDaemon = true }.start()
    }

    /**
     * Samsung'da TV uygulaması açılmadı: TV'deki Host PC IP bu telefonun şimdiki adresi mi (bkz. SamsungHostPcDrift; Mac,
     * iPhone ve Windows ile aynı). Farklıysa ana ekran genel neden yerine iki adresi ve sabit IP önerisini gösterir.
     */
    private fun checkHostPcDrift(host: String, active: () -> Boolean) {
        Thread({
            runCatching {
                val drift = com.couchsubs.mobile.tv.SamsungHostPcDrift.detect(
                    com.couchsubs.mobile.tv.samsung.SamsungTvInfo.fetch(host), com.couchsubs.mobile.ui.phoneAddress(this))
                if (!active() || LiveState.status.value.tvOpenProblem == null) return@runCatching
                drift?.let { com.couchsubs.mobile.translation.TranslationLog.write(it.logLine) }
                LiveState.update { it.copy(hostPcDrift = drift) }
            }
        }, "CouchSubs Host PC IP").apply { isDaemon = true }.start()
    }

    /**
     * LG'de TV uygulaması açılmadı: TV yanıt verdiği hâlde geliştirici modu kapalı mı (bkz. LgDevModeExpiry; Mac, iPhone ve
     * Windows ile aynı). Öyleyse ana ekran genel neden yerine süreyi uzatıp TV uygulamasını yeniden kurmayı söyler.
     */
    private fun checkLgDevMode(host: String, active: () -> Boolean) {
        Thread({
            runCatching {
                val expired = com.couchsubs.mobile.tv.LgDevModeExpiry.check(host)
                if (!active() || LiveState.status.value.tvOpenProblem == null) return@runCatching
                if (expired) com.couchsubs.mobile.translation.TranslationLog.write(com.couchsubs.mobile.tv.LgDevModeExpiry.logLine(host))
                LiveState.update { it.copy(lgDevModeExpired = expired) }
            }
        }, "CouchSubs LG Developer Mode").apply { isDaemon = true }.start()
    }
    private lateinit var settings: AppSettings
    @Volatile private var tvReconnectTimer: java.util.concurrent.ScheduledFuture<*>? = null

    /** "Yeniden bağlanılıyor": TV bağlanınca ya da [TV_RECONNECT_MS] dolunca kalkar (sonra "TV'de açın" kartı kalır). */
    private fun markTvReconnecting() {
        if (LiveState.status.value.connectedTvs > 0) return
        LiveState.update { it.copy(tvReconnecting = true) }
        tvReconnectTimer?.cancel(false)
        tvReconnectTimer = try {
            background.schedule({ LiveState.update { it.copy(tvReconnecting = false) } }, TV_RECONNECT_MS, TimeUnit.MILLISECONDS)
        } catch (_: java.util.concurrent.RejectedExecutionException) { null }
    }
    @Volatile private var session: FrameSource? = null
    @Volatile private var youtube = false
    @Volatile private var youtubePaused = false
    private val youtubeDispatch = Any()
    @Volatile private var youtubeEpoch = 0
    private var lastYoutubeReadEpoch = -1
    private val youtubeOcrSubmitted = java.util.concurrent.atomic.AtomicLong()
    private val youtubeOcrRead = java.util.concurrent.atomic.AtomicLong()
    private var youtubeCrops = com.couchsubs.mobile.core.YoutubeCropProfiles(CropRegion())
    private val youtubeSubtitles = YoutubeSubtitleGate()

    private val readyDiagnostics get() = com.couchsubs.mobile.core.ReadyDiagnostics
    private var readySettingsJob: kotlinx.coroutines.Job? = null
    private val readyPlayback by lazy {
        ReadyPlayback(Services.readyPacks, { Services.dubber }, { Services.dubberIfCreated?.stop() },
            shown = { pack, hit, capturedAt ->
                if (youtube && !destroyed) LiveState.update { it.copy(youtubeReadyQueued = it.youtubeReadyQueued + 1) }
                showReadyCue(pack, hit, capturedAt)
            },
            translated = { line -> server?.sendSubtitle(line.turkish, SubtitlePipeline.readingTime(line.turkish)) },
            shownText = ::showReadyCue,
            stopWithReason = { reason -> Services.dubberIfCreated?.stop(reason) },
            played = { if(youtube && !destroyed) LiveState.update { it.copy(youtubeReadyPlayed = it.youtubeReadyPlayed + 1) } },
            failed = { reason -> if (!destroyed && reason in setOf("queue", "stale")) readyDiagnostics.count("failure_$reason"); if(youtube && !destroyed) LiveState.update { it.copy(youtubeReadyFailure = reason) } },
            diagnosed = { outcome ->
                if (!destroyed) when (outcome) {
                    is com.couchsubs.mobile.core.ReadyResolution.Hit -> readyDiagnostics.count("hit")
                    com.couchsubs.mobile.core.ReadyResolution.Miss -> readyDiagnostics.count("miss_unknown")
                    com.couchsubs.mobile.core.ReadyResolution.Ambiguous -> readyDiagnostics.count("ambiguous")
                    else -> Unit
                }
                if(youtube && !destroyed) LiveState.update {
                when(outcome) {
                    is com.couchsubs.mobile.core.ReadyResolution.Hit -> it.copy(youtubeReadyHits = it.youtubeReadyHits + 1)
                    com.couchsubs.mobile.core.ReadyResolution.Miss -> it.copy(youtubeReadyMisses = it.youtubeReadyMisses + 1)
                    com.couchsubs.mobile.core.ReadyResolution.Ambiguous -> it.copy(youtubeReadyAmbiguous = it.youtubeReadyAmbiguous + 1)
                    else -> it
                }
            } })
    }

    private fun showReadyCue(pack: com.couchsubs.mobile.core.ReadyDubbingPack,
                             hit: com.couchsubs.mobile.core.ReadyResolution.Hit, capturedAt: Long) {
        val cue = hit.cue
        detector.noteDialogue()
        val number = (com.couchsubs.mobile.core.monotonicClock() - capturedAt).toInt().coerceAtLeast(0)
        server?.sendSubtitle(cue.turkish, SubtitlePipeline.readingTime(cue.turkish))
        LiveState.shown(com.couchsubs.mobile.core.ShownPair(cue.english, cue.turkish, "paket", pack.id,
            totalMs = number, displayOnly = true), pack.title)
    }

    private fun readyMode() = !demo && Services.readyPacks.state.value.selection.id != null

    private fun syncReadySelection(): Boolean {
        val active = readyMode()
        val selection = if (active) Services.readyPacks.state.value.selection else ReadyPackStore.Selection(null)
        if (readyPlayback.refresh(selection)) {
            rapidFrames.clear()
            pipeline?.reset()
            regionWatcher?.reset()
            resetScreenText()
            resetGamePhone()
            server?.clear()
        }
        return active
    }

    private fun resetReadyPlayback(keepVisible: Boolean = false, reason: String = "context") = synchronized(youtubeDispatch) {
        if (readyMode()) readyPlayback.interrupt(keepVisible, reason)
    }

    private fun flushYoutube(reason: String = "seek_or_player"): Unit = synchronized(youtubeDispatch) {
        youtubeEpoch++
        youtubeSubtitles.interrupt()
        resetReadyPlayback(keepVisible = true, reason = reason)
        rapidFrames.clear()
        pipeline?.reset()
        Services.dubberIfCreated?.stop()
    }

    private fun admitsYoutubeSubtitles(reading: Reading, capturedAt: Long): Boolean =
        when (youtubeSubtitles.playerFrame(reading, capturedAt)) {
            YoutubeSubtitleGate.PlayerFrame.INTERRUPT -> {
                flushYoutube()
                false
            }
            YoutubeSubtitleGate.PlayerFrame.HOLD -> false
            YoutubeSubtitleGate.PlayerFrame.CAPTIONS -> true
        }

    private fun setYoutubePaused(paused: Boolean) {
        if (youtubePaused == paused) return
        youtubePaused = paused
        (session as? YoutubeFrameSource)?.setPaused(paused)
        if (paused) flushYoutube("pause")
        LiveState.update { it.copy(youtubePaused = paused) }
        startInForeground(update = true)
    }
    /** Konsol oturumunu yeniden kuran üretici ("Yeniden bağlan"); her yeni oturum [sourceGeneration]'ı artırır. */
    @Volatile private var sourceFactory: (() -> FrameSource)? = null
    @Volatile private var sourceGeneration = 0
    /** "Yeniden bağlan" düğmesi için bağlantının ne zamandan beri gittiği (Mac/iPhone ile aynı; bkz. [ReconnectOffer]). */
    private val reconnectOffer = com.couchsubs.mobile.remoteplay.ReconnectOffer()
    @Volatile private var server: SubtitleServer? = null
    @Volatile private var pipeline: SubtitlePipeline? = null
    @Volatile private var reader: SubtitleReader? = null
    @Volatile private var pool: LinePool? = null
    @Volatile private var freeTranslator: MlKitTranslator? = null
    @Volatile private var packs: GamePackLibrary? = null
    private val ocr = Executors.newSingleThreadExecutor { Thread(it, "CouchSubs OCR").apply { isDaemon = true } }
    private val background = Executors.newSingleThreadScheduledExecutor { Thread(it, "CouchSubs background").apply { isDaemon = true } }
    private val reading = AtomicBoolean(false)
    private val rapidFrames = com.couchsubs.mobile.core.RapidFrameBuffer<RegionPixels>(discard = { it.release() }) { a, b ->
        a.width == b.width && a.height == b.height && a.left == b.left && a.top == b.top &&
            a.nv21.contentEquals(b.nv21)
    }
    private var lastRead = 0L
    private var lastReadyReadAt: Long? = null
    @Volatile private var readyWorkerFinishedAt: Long? = null
    /** Isı basamağı (SessionHealth.thermalLevel; 0 normal … 3 kritik); okuma sıklığı buna göre ([ReadPace]). */
    @Volatile private var thermal = 0
    /** Son günlüğe yazılan ısı basamağı ([ReadPace.thermalLine]); -1 henüz yazılmadı. */
    @Volatile private var loggedThermal = -1
    /** Uygulama çeviri sürerken arka plana geçti: o an (ms); 0 önde. */
    @Volatile private var backgroundSince = 0L
    private var thermalListener: PowerManager.OnThermalStatusChangedListener? = null
    /**
     * Altyazı hattının göndericisi: ekranda menü varken satırları bekletir, menü kapanınca konuşma satırını gönderir
     * (#1240); her karede yoklanır, geçişleri günlüğe yazar (Mac/iPhone ile aynı satırlar).
     */
    @Volatile private var menuSender: com.couchsubs.mobile.core.MenuHeldSender? = null
    private val inkReuse = com.couchsubs.mobile.core.SubtitleInkReuse()
    private var lastSmartOcr = false
    private var lastSignature = 0L
    private var lastReading = com.couchsubs.mobile.core.Reading.Empty
    private val nativePrompts = com.couchsubs.mobile.core.NativePromptTracker()
    private val dubbingReadGuard = com.couchsubs.mobile.core.DubbingReadGuard()
    @Volatile private var lastOcrMs: Int? = null
    /** Süren altyazı okumasının başladığı an (hattın saatiyle); okuma yokken 0. */
    @Volatile private var readStartedAt = 0L
    private var reusedReads = 0
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLocks: List<WifiManager.WifiLock> = emptyList()
    /**
     * Oynanan oyunun hazır ek alanları ([com.couchsubs.mobile.core.GameAreaPresets]); kullanıcının kendi ek alanı yoksa
     * sürekli okunanlara eklenir. Ayarlara yazılmaz; oyun ya da ayar değişince yeniden hesaplanır.
     */
    @Volatile private var presetAreas: List<com.couchsubs.mobile.core.ExtraArea> = emptyList()
    /** Altyazı hattının altyazıdan ayırdığı görev satırının ek alanı ([com.couchsubs.mobile.core.MissionLine]); yoksa boş. */
    @Volatile private var missionAreas: List<com.couchsubs.mobile.core.ExtraArea> = emptyList()
    /** Altyazı hattının altyazıdan ayırdığı kenar bildirimlerinin ek alanları ([com.couchsubs.mobile.core.ScreenNotices]); yoksa boş. */
    @Volatile private var noticeAreas: List<com.couchsubs.mobile.core.ExtraArea> = emptyList()
    @Volatile private var playedGame: String? = null

    /**
     * "GTA 6'daki telefonu otomatik çevir": GTA 6 oynanırken oyun içi telefonun pozu izlenir; telefon açıkken ekranı
     * [regionWatcher]'da okunup "game-phone" alanı olarak gönderilir, hazır telefon mesajı alanı ve otomatik ekran yazısı
     * okunmaz (Mac ve Windows ile aynı).
     */
    private val phoneTracker = com.couchsubs.mobile.core.GamePhoneTracker().apply {
        // Telefon açıldı/kapandı, arama durumu, ilk aramada bulunamadı: kalıcı günlüğe de ([diag], #1654).
        onLog = { diag(it) }
    }

    /** Telefon ve ekran yazısı tanı satırlarının kalıcı günlüğe giden seyreltilmiş kopyası ([diag]). */
    private val diagnostics = com.couchsubs.mobile.translation.DiagnosticThrottle()

    /**
     * Telefon ve ekran yazısı tanı satırı (#1654, CS-X8XTQS): logcat'e ve seyreltilerek kalıcı ceviri.log'a
     * ([com.couchsubs.mobile.translation.DiagnosticThrottle]). Logcat'in halka tamponu yalnız "Günlüğü gönder" anını
     * kapsıyordu; Mac/iPhone ve Windows'ta bu satırlar zaten altyazi.log'a gidiyor.
     */
    private fun diag(line: String) {
        Log.i(TAG, line)
        diagnostics.accept(line, com.couchsubs.mobile.core.monotonicClock())?.let { com.couchsubs.mobile.translation.TranslationLog.write(it) }
    }
    /**
     * Altyazı hattının telefon aramasının aralık katsayısı: bellek sınırdayken ([com.couchsubs.mobile.core.MemoryGuard.phoneFactor])
     * ya da ısı yüksekken telefon ve aday yokken ([com.couchsubs.mobile.core.ReadPace.phoneSearchFactor], CS-3KAQR6) seyrek.
     * İzleyicinin near'sız aramasının ([com.couchsubs.mobile.core.GamePhoneTracker.unaided]) en çok bu aralık kadar eski
     * sonucu kullanılır.
     */
    private fun subtitlePhoneFactor(now: Long): Int = maxOf(memoryGuard.phoneFactor(now),
        com.couchsubs.mobile.core.ReadPace.phoneSearchFactor(thermal, subtitlePhone != null || subtitlePhoneCandidate != null))

    /** Altyazı okumasının gördüğü telefon (ekranındaki satırlar altyazı sayılmaz) ve en son ne zaman arandığı. */
    @Volatile private var subtitlePhone: com.couchsubs.mobile.core.ScreenPhoneCard.Handset? = null
    private var subtitlePhoneAt = Long.MIN_VALUE / 2
    /**
     * Açık telefonun art arda bulunamadığı arama sayısı: telefon [com.couchsubs.mobile.core.GamePhoneTracker.MISS_GRACE]
     * aramada bulunamazsa kalkar ([com.couchsubs.mobile.core.SubtitlePipeline.heldPhone]; Mac/iPhone ve Windows ile aynı).
     */
    private var subtitlePhoneMisses = 0
    /** Açık telefonun ekran ışığı: karanlıkta arama ıskalasa da ışığı tutan telefon bırakılmaz ([com.couchsubs.mobile.core.PhoneGlowKeeper], #1443). */
    private val subtitlePhoneGlow = com.couchsubs.mobile.core.PhoneGlowKeeper()
    /**
     * Doğrulanmamış telefon adayı ve ilk görüldüğü an: ekranındaki satırlar kısa süre altyazı sayılmaz
     * ([com.couchsubs.mobile.core.SubtitlePipeline.CANDIDATE_HOLD_MS]; #1251, Mac/iPhone ve Windows ile aynı).
     */
    private var subtitlePhoneCandidate: com.couchsubs.mobile.core.ScreenPhoneCard.Handset? = null
    private var subtitlePhoneCandidateSince = 0L
    @Volatile private var playsGta6 = false
    /** "Telefon çevirisi kapalı, açmak ister misiniz?" ipucu (oturumda bir kez; [com.couchsubs.mobile.core.GamePhoneHint]). */
    private val gamePhoneHint = com.couchsubs.mobile.core.GamePhoneHint()
    @Volatile private var phoneTracking = false
    @Volatile private var phoneOpen = false
    /**
     * Telefon ekranda görünüyor (telefon çevirisi kapalıyken de izlenir): açık telefonun ekranına otomatik ekran yazısı
     * kutusu ve kenar bildirimi çizilmez (Sinan Bey, beta.100 3420–3425). [phoneOpen] telefonun okunmasıdır (ayara bağlı).
     */
    @Volatile private var phoneSeen = false
    /** Görünen telefonun karedeki yeri ([phoneSeen] iken): ekran yazısı telefonun dışında aranır. */
    @Volatile private var phoneBounds: CropRegion? = null

    /**
     * Ekranda beliren yazı kutularını bulan ("Ekran yazılarını otomatik çevir"); bulduğu geçici alanlar ek alanlarla
     * birlikte [regionWatcher]'a verilir. Karo örneği kare iş parçacığında alınır, işlenmesi [detectorWork]'te.
     */
    private val detector = com.couchsubs.mobile.core.ScreenTextDetector().apply {
        // Harita düzeni bulundu/bitti (#1365 tanısı) ve önerilen alan sayısı; kalıcı günlüğe de ([diag]).
        onLog = { diag(it) }
    }
    @Volatile private var autoAreas: List<com.couchsubs.mobile.core.ExtraArea> = emptyList()
    @Volatile private var fullScreenArea = false
    private val detectorWork = Executors.newSingleThreadExecutor { Thread(it, "CouchSubs screen text").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    /** Altyazı bölgesi ve ek alanlar (Ayarlar › Altyazı alanı); çeviri sürerken değişirse hemen yenisi okunur. */
    @Volatile private var region = CropRegion()
    @Volatile private var extraAreas: List<com.couchsubs.mobile.core.ExtraArea> = emptyList()
    @Volatile private var areasListener: android.content.SharedPreferences.OnSharedPreferenceChangeListener? = null
    /** Ek alanları ana altyazıdan ayrı ve seyrek (saniyede bir) okuyan; kendi okuyucusu ve iş parçacığı var. */
    @Volatile private var regionWatcher: com.couchsubs.mobile.core.RegionWatcher? = null
    @Volatile private var regionReader: SubtitleReader? = null
    /** Ek alan turunun bütün kare kopyası için yeniden kullanılan arabellek (tur sürerken boştur). */
    private val screenBuffer = java.util.concurrent.atomic.AtomicReference<RegionPixels?>(null)
    private val regionWork = Executors.newSingleThreadExecutor { Thread(it, "CouchSubs extra areas").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    /** Ek alan yazısı kararlı mı diye beklenirken çevirisinin önceden istendiği iş parçacığı (turu bekletmesin). */
    private val regionPrefetch = Executors.newSingleThreadExecutor { Thread(it, "CouchSubs extra area translations").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    private val lifecycle = Any()
    @Volatile private var destroyed = false
    @Volatile private var streaming = false
    /** Bu oturum deneme modunda (örnek kareler; bkz. [startDemo]). */
    @Volatile private var demo = false
    private var begun = false
    @Volatile private var styleListener: android.content.SharedPreferences.OnSharedPreferenceChangeListener? = null
    @Volatile private var targetListener: android.content.SharedPreferences.OnSharedPreferenceChangeListener? = null
    @Volatile private var xboxAudioListener: android.content.SharedPreferences.OnSharedPreferenceChangeListener? = null

    override fun onBind(intent: Intent?): IBinder? = null

    /** Hazır alanlar: ayar açık, oyunun tabloda satırı var, kullanıcının etkin ek alanı ve etkin alan profili yok. */
    private fun refreshPresetAreas() {
        presetAreas = com.couchsubs.mobile.core.GameAreaPresets.active(
            settings.gameAreaPresets, playedGame, settings.areaPreset, settings.extraAreas, settings.activeAreaProfile != null,
            phoneOpen)
    }

    /**
     * Oyun telefonu: izleyici saniyede üç kez bakar; telefon açıkken o kare kopyalanıp telefon oturumuna verilir. Telefon
     * GTA 6'da her zaman izlenir (telefon çevirisi kapalıyken de): görünen telefonun ([phoneSeen]) ekranına otomatik ekran
     * yazısı kutusu ve kenar bildirimi çizilmez (Sinan Bey, beta.100 3420–3425). Telefonun okunması ayara bağlıdır
     * (telefonun kendi ayarı ya da otomatik ekran yazısında Telefon türü; Mac/iPhone ve Windows ile aynı).
     */
    private fun offerGamePhone(frame: com.couchsubs.mobile.remoteplay.VideoFrame) {
        val watcher = regionWatcher ?: return
        if (!playsGta6) {
            if (phoneTracking) resetGamePhone()
            return
        }
        phoneTracking = true
        val reads = settings.readsGamePhone
        var seen = false
        var seenBounds: CropRegion? = null
        val capture = try {
            val started = System.nanoTime()
            // 30 sn'de bir arama durumu satırı (telefon bulunamasa da): ıska ölçütü, parlaklık, kare biçimi (Xbox'ta libwebrtc
            // karesinin boyutu, düzlem adımları ve aralığı; #1385), ham Y aralığı ve otomatik ekran yazısının durumu.
            val sample = phoneTracker.sample(com.couchsubs.mobile.ocr.LivePhoneImage(frame), com.couchsubs.mobile.core.monotonicClock()) {
                com.couchsubs.mobile.ocr.PhoneFrames.describe(frame) + ", otomatik ekran yazısı " +
                    (if (settings.autoScreenText && !fullScreenArea)
                        "açık (${autoAreas.size} alan${if (detector.dim) ", soluk görüntü açılarak aranıyor" else ""})" else "kapalı")
            }
            if (sample.sampled) watcher.timing.add(com.couchsubs.mobile.core.RegionWatcher.STAGE_TRACK, System.nanoTime() - started)
            if (!sample.sampled) {
                // Ayar kapatıldıysa açık telefon oturumu sonraki örneği beklemeden kapanır.
                if (!reads && phoneOpen) {
                    watcher.closePhone()
                    setPhoneOpen(false)
                }
                return
            }
            seen = sample.pose != null
            seenBounds = sample.pose?.bounds
            if (reads) sample.pose?.let { com.couchsubs.mobile.ocr.PhoneFrames.copy(frame, it) } else null
        } catch (error: Exception) {
            null
        }
        if (seen != phoneSeen) {
            diag(if (seen) "telefon açık: ekran yazısı telefonun dışında aranıyor" else "telefon kapandı: ekran yazısı bütün ekranda aranıyor")
        }
        phoneSeen = seen
        phoneBounds = seenBounds
        // Telefon indirildi (yerindeki sahne değişti): TV'deki telefon kutusu beklemeden kalkar; başka kapanışta kutu kısa süre
        // tutulur, telefon aynı yerde yeniden açılınca yeniden gönderilmez ([com.couchsubs.mobile.core.PhoneRegionSession.CLOSE_HOLD_MS];
        // Mac/iPhone ve Windows aynı).
        when {
            capture != null -> watcher.observePhone(capture)
            phoneTracker.gone -> watcher.closePhone()
            else -> watcher.phoneClosed()
        }
        setPhoneOpen(capture != null)
    }

    private fun resetGamePhone() {
        phoneTracking = false
        phoneTracker.reset()
        regionWatcher?.closePhone()
        phoneSeen = false
        phoneBounds = null
        setPhoneOpen(false)
    }

    private fun setPhoneOpen(open: Boolean) {
        if (phoneOpen == open) return
        phoneOpen = open
        refreshPresetAreas()
    }

    /**
     * "Ekran yazılarını otomatik çevir": en çok 10 Hz karo örneği alınır (kare iş parçacığında yalnız 32×18×144 nokta
     * okunur), arkada işlenir. Ayar kapalıyken ya da altyazı alanı Tam ekranken bulunan alanlar bırakılır.
     */
    private fun offerScreenText(frame: com.couchsubs.mobile.remoteplay.VideoFrame) {
        if (regionWatcher == null) return
        // Oyun telefonu açıkken ekranı telefon oturumu okur; otomatik ekran yazısı aynı yazıyı ikinci kez çevirmesin. Telefon
        // çevirisi kapalıyken de görünen telefonun ekranına kutu çizilmez ([phoneSeen]): telefonun yeri dışlanır, dışındaki
        // tuş çubuğu ("SCROLL / SEND / EXIT") yine çevrilir ([com.couchsubs.mobile.core.ScreenTextDetector.outsidePhone]).
        if (fullScreenArea || !settings.autoScreenText) {
            if (autoAreas.isNotEmpty()) resetScreenText()
            return
        }
        // Çözücü kareleri reddederken bulucu seyrekleşir (#1803): örnek kare iş parçacığında alınır ve çözücüyü yavaşlatır.
        val pace = if (session?.decoderStrained == true) com.couchsubs.mobile.core.ScreenTextDetector.STRAINED_PACE else 1
        if (detector.pace != pace) {
            detector.pace = pace
            val line = com.couchsubs.mobile.core.ScreenTextDetector.paceLine(pace > 1)
            Log.i(TAG, line)
            com.couchsubs.mobile.translation.TranslationLog.write(line)
        }
        if (!detector.begin()) return
        val sample = try {
            val buffer = frame.buffer
            val stride = frame.rowStride
            detector.sample(frame.width, frame.height) { x, y -> buffer.get(y * stride + x).toInt() and 0xff }
        } catch (error: Exception) {
            detector.finished()
            return
        }
        // Altyazı alanı ve kullanıcının ek alanları zaten okunuyor: oradaki yazı ikinci kez önerilmez. Oyunun hazır alanları
        // (GTA 6 yardım/mesaj köşesi) dışlanmaz: üstlerine taşan yazı (haritanın konum kartı) tek alan olarak bulunur, hazır
        // alan o sırada okunmaz ([com.couchsubs.mobile.core.RegionWatcher.yieldingPresets], #1391).
        val phone = if (phoneSeen) phoneBounds else null
        // Kenar bildirimi ve bildirim kartı (NoticeCard, #1443) kendi alanında okunur: başlığı ikinci kez ekran yazısı olmaz
        // (Mac/iPhone ve Windows aynı).
        val excluded = extraAreas.map { it.region } + noticeAreas.map { it.region } +
            listOfNotNull(phone?.let { com.couchsubs.mobile.core.ScreenTextDetector.paddedPhone(it) })
        val subtitle = region
        try {
            detectorWork.execute {
                try {
                    autoAreas = detector.update(sample, excluded, subtitle = subtitle)
                } finally {
                    detector.finished()
                }
            }
        } catch (error: java.util.concurrent.RejectedExecutionException) {
            detector.finished()
        }
    }

    private fun resetScreenText() {
        detector.reset()
        autoAreas = emptyList()
    }

    override fun onCreate() {
        super.onCreate()
        settings = AppSettings(this)
        current = this
        // Kendi günlüğü olmayan bileşenlerin (ScreenPresence, translateAll) düşen satır notları logcat'e (Mac/iPhone
        // ve Windows'ta altyazı günlüğü); "Günlükleri paylaş" bunları da toplar.
        com.couchsubs.mobile.core.DropLog.sink = { Log.i(TAG, it) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_YOUTUBE_PAUSE) {
            if (youtube) setYoutubePaused(!youtubePaused)
            return START_NOT_STICKY
        }
        if (begun) return START_NOT_STICKY

        val replacement = if (intent?.action == ACTION_YOUTUBE) {
            if (Build.VERSION.SDK_INT < 34) {
                stopSelf()
                return START_NOT_STICKY
            }
            val consent = intent.getParcelableExtra(EXTRA_CONSENT, Intent::class.java)
            val crop = intent.getDoubleArrayExtra(EXTRA_REGION)
            if (consent == null || crop?.size != 4) {
                stopSelf()
                return START_NOT_STICKY
            }
            youtube = true
            region = CropRegion(crop[0], crop[1], crop[2], crop[3])
            youtubeCrops = com.couchsubs.mobile.core.YoutubeCropProfiles(region)
            intent.getDoubleArrayExtra(EXTRA_PORTRAIT)?.takeIf { it.size == 4 }?.let {
                youtubeCrops.save(CropRegion(it[0],it[1],it[2],it[3]), true)
            }
            FramePreview.youtubeReset(clear = true)
            FrameSourceFactory { context, frame, _ ->
                YoutubeFrameSource(context, android.app.Activity.RESULT_OK, consent,
                    onFrame = frame,
                    onPreview = { frame ->
                        if (!destroyed && !youtubeUiVisible) FramePreview.youtubeOffer(frame, android.os.SystemClock.elapsedRealtime()) { !destroyed && !youtubeUiVisible }
                    },
                    onInterrupted = { FramePreview.youtubeInterrupted(); flushYoutube() },
                    onGeometry = { width, height ->
                        synchronized(youtubeDispatch) {
                            region = youtubeCrops.geometry(width, height)
                            flushYoutube("geometry")
                        }
                    },
                    onStatus = { status ->
                        if (!destroyed) LiveState.update {
                            val phase = getString(when (status) {
                                YoutubeFrameSource.Status.WAITING -> R.string.youtube_waiting
                                YoutubeFrameSource.Status.NO_IMAGES -> R.string.youtube_no_images
                                YoutubeFrameSource.Status.INVALID_IMAGE -> R.string.youtube_invalid_image
                                YoutubeFrameSource.Status.HIDDEN -> R.string.youtube_hidden
                                YoutubeFrameSource.Status.JARVIS_VISIBLE -> R.string.youtube_return_to_player
                                YoutubeFrameSource.Status.PAUSED -> R.string.youtube_player_paused
                                YoutubeFrameSource.Status.READING -> R.string.youtube_sharing
                                YoutubeFrameSource.Status.BLACK_IMAGE -> R.string.youtube_black_image
                            })
                            it.withStreaming(status.admitsOcr).copy(phase = phase, youtubeCaptureIssue = when (status) {
                                YoutubeFrameSource.Status.NO_IMAGES, YoutubeFrameSource.Status.INVALID_IMAGE,
                                YoutubeFrameSource.Status.BLACK_IMAGE -> phase
                                YoutubeFrameSource.Status.READING -> null
                                else -> it.youtubeCaptureIssue
                            })
                        }
                    },
                    onProjectionReady = {
                        if (!destroyed) LiveState.update { it.copy(youtubeProjectionReady = true) }
                    },
                    onEnded = { failure ->
                        flushYoutube("session")
                        if (!destroyed) {
                            val message = when (failure) {
                                YoutubeFrameSource.Failure.REVOKED -> R.string.youtube_ended
                                YoutubeFrameSource.Failure.PROJECTION -> R.string.youtube_projection_failed
                                YoutubeFrameSource.Failure.DISPLAY -> R.string.youtube_display_failed
                                YoutubeFrameSource.Failure.RESIZE -> R.string.youtube_resize_failed
                                YoutubeFrameSource.Failure.DELIVERY -> R.string.youtube_delivery_failed
                            }
                            LiveState.update { it.copy(error = getString(message), youtubeProjectionReady = false) }
                            stopSelf()
                        }
                    },
                    sampleInterval = { if (thermal < 2) 50 else com.couchsubs.mobile.core.ReadPace.intervalMs(thermal) },
                ).also { it.setPaused(youtubePaused) }
            }
        } else null
        try {
            startInForeground()
        } catch (error: RuntimeException) {
            if (!youtube) throw error
            Log.e(TAG, "YouTube foreground startup failed", error)
            LiveState.update { it.copy(error = getString(R.string.youtube_projection_failed)) }
            stopSelf()
            return START_NOT_STICKY
        }
        begun = true
        begin(replacement)
        return START_NOT_STICKY
    }

    /**
     * Uygulama son kullanılanlardan kaydırılarak kapatıldı: çeviri iPhone'daki gibi durur (iOS kaydırılan uygulamayı
     * sonlandırır). Eskiden ön plan hizmeti PS5 akışı, yazı tanıma ve uyanık tutma kilidiyle süresiz sürüyordu; kullanıcı
     * "uygulamayı kapatınca bile telefon ısınıyor" dedi (X). Resim içinde resim penceresi ayrı görevdeyken başka görev
     * kaydırıldıysa ya da uygulama yalnız arka plana geçtiyse çeviri sürer ([TaskRemoval]).
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        val alive = runCatching {
            getSystemService(android.app.ActivityManager::class.java).appTasks.mapNotNull { task ->
                runCatching { task.taskInfo.baseIntent.component?.className }.getOrNull()
            }
        }.getOrDefault(emptyList())
        val removed = rootIntent?.component?.className
        if (!TaskRemoval.stops(removed, alive)) {
            Log.i(TAG, "uygulamanın bir görevi kapatıldı, başka görevi açık (Resim içinde resim); çeviri sürüyor")
            return
        }
        Log.i(TAG, "uygulama kapatıldı, çeviri durduruldu")
        Backend.breadcrumb("uygulama kapatıldı, çeviri durduruldu")
        // Bildirim hemen kalkar; akış, yazı tanıma ve kilitler onDestroy'da bırakılır.
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun startInForeground(update: Boolean = false) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.channel_translation), NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, TranslationService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(if (youtube) R.string.youtube_title else R.string.notification_title))
            .setContentText(getString(if (youtube) R.string.youtube_waiting else R.string.notification_text))
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.stop), stop).build())
            .apply {
                if (youtube) {
                    val pause = PendingIntent.getService(this@TranslationService, 2,
                        Intent(this@TranslationService, TranslationService::class.java).setAction(ACTION_YOUTUBE_PAUSE),
                        PendingIntent.FLAG_IMMUTABLE)
                    addAction(Notification.Action.Builder(null, getString(
                        if (youtubePaused) R.string.youtube_resume else R.string.youtube_pause), pause).build())
                }
            }.build()
        if (update) {
            manager.notify(NOTIFICATION_ID, notification)
            return
        }
        // Android 14+: ağdaki cihazlarla (PS5, TV) sürekli konuşan hizmet "connectedDevice" türündedir.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
            startForeground(NOTIFICATION_ID, notification, if (youtube)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        else startForeground(NOTIFICATION_ID, notification)
    }

    private fun begin(projection: FrameSourceFactory? = null) {
        // Çeviri dışında açılan bekleme sunucusu aynı kapıyı tutar; oturumun sunucusundan önce kapanır.
        stopStandby()
        demo = !youtube && demoRequested
        demoRequested = false
        val xbox = settings.xbox && !demo && !youtube
        val console = settings.console
        psKind = console?.kind ?: ConsoleKind.PS5
        val accountId = settings.accountId
        // Xbox (Beta): Microsoft girişi ve seçili Xbox yeter; PSN ve PS5 eşlemesi gerekmez.
        if (demo || youtube) {
            // No console credentials are needed for a local image source.
        } else if (xbox && (settings.xboxConsole == null || !Services.xboxAuth.signedIn)) {
            LiveState.update { it.copy(running = false, error = getString(R.string.error_xbox_not_ready)) }
            stopSelf()
            return
        }
        if (!demo && !youtube && !xbox && (console == null || accountId == null)) {
            LiveState.update { it.copy(running = false, error = getString(R.string.error_not_paired)) }
            stopSelf()
            return
        }
        // Yerine geçen kaynak yalnız debug yapısında kurulur (Play görüntüleri için kayıtlı klip); PS5 kitaplığı gerekmez.
        val replacement = projection ?: if (demo) FrameSourceFactory { _, onFrame, onState -> SampleFrameSource(onFrame, onState) }
            else FrameSources.replacement
        if (replacement == null && !xbox && !NativeBridge.available) {
            LiveState.update { it.copy(running = false, error = getString(R.string.error_native)) }
            stopSelf()
            return
        }
        acquireLocks()
        settings.lastHealth = null
        settings.translatingSince = System.currentTimeMillis()
        settings.translating = true
        Backend.breadcrumb("çeviri: başlıyor (${settings.target.name}, ${settings.engine.name}, paketler ${settings.packsEnabled})")
        // Oturum başı ayar özeti: telefon okuyucusunun açık mı kapalı mı olduğu günlükte görünsün (#1202).
        Log.i(TAG, "oturum başladı: " + com.couchsubs.mobile.settings.SessionLogSummary.of(settings)
            + ", yalnızca oyun paketi: ${if (!demo && settings.usesPackOnlySubtitles) "açık" else "kapalı"}")
        synchronized(gamePhoneHint) { gamePhoneHint.reset() }
        // Çevrimiçi motor satırı ücretsiz çeviriye bıraktığında nedeni günlüğe gider (Mac/Windows ile aynı).
        com.couchsubs.mobile.translation.SentenceTranslator.fallbackLog = Backend::breadcrumb
        // Hizmetin sınır/kota/red yanıtının özeti kalıcı ceviri.log'a da gider; logcat tamponu bunu tutmuyordu (#1461).
        com.couchsubs.mobile.translation.TranslationLog.file = File(filesDir, com.couchsubs.mobile.translation.TranslationLog.FILE_NAME)
        // Süreç ölürse sonraki açılıştaki "önceki oturum beklenmedik bitti" satırının son satırı en az bu olur.
        // Ayar ve paket özeti kalıcı günlüğe de (CS-23K2TN: oyun dili ve paketlerin durumu ceviri.log'da görünmüyordu).
        com.couchsubs.mobile.translation.TranslationLog.write("oturum başladı: " +
            com.couchsubs.mobile.settings.SessionLogSummary.of(settings))
        // breadcrumb kalıcı ceviri.log'a da yazar.
        com.couchsubs.mobile.translation.SentenceTranslator.responseLog = Backend::breadcrumb
        startedAt = System.currentTimeMillis()
        memoryGuard.reset()
        LiveState.update { LiveStatus(running = true, demo = demo, youtube = youtube, phase = getString(R.string.phase_preparing), startedAt = startedAt, engineLabel = engineLabel()) }
        TvAwayAlert.reset(this)
        Telemetry.event(Telemetry.SESSION_START, "target" to settings.target.name.lowercase(), "engine" to settings.engine.name.lowercase(),
            "packs" to settings.packsEnabled)
        // Paketlerin açılması, çeviri modeli ve sunucu kurulumu ana iş parçacığında yapılırsa zayıf telefonda
        // "CouchSubs yanıt vermiyor" uyarısı çıkar; kurulum kendi iş parçacığında yapılır.
        Thread({
            try {
                setup(console, accountId, replacement)
            } catch (error: Throwable) {
                // Exception değil Throwable: bu iş parçacığında yakalanmayan hata (ör. OutOfMemoryError) bütün uygulamayı
                // kapatır, PS5 bağlantısı da kopar. Kurulum sürerken durdurulduysa (zamanlayıcı kapanmış olur) yalnız
                // kurulanlar kapatılır.
                if (destroyed) releaseParts()
                else {
                    Log.e(TAG, "setup", error)
                    LiveState.update { it.copy(error = getString(if (youtube) R.string.youtube_projection_failed else R.string.error_native)) }
                    stopSelf()
                }
            }
        }, "CouchSubs start").start()
    }

    private fun setup(console: RegisteredConsole?, accountId: ByteArray?, replacement: FrameSourceFactory?) {
        val xboxConsole = if (settings.xbox && !demo && !youtube) settings.xboxConsole else null
        // Paketler ücretsiz: uygulamayla gelenler ve sunucudan inmiş güncel sürümler. Ayardan kapatılırsa aranmaz.
        // Önceki oturumun kitaplığı yenisi açılmadan bırakılır; ikisi birden bellekte kalırsa GTA 6 paketi açılamıyordu (#1282).
        PlayedGame.packs = null
        packs = null
        val library = Services.packLibrary(this)
        packs = library
        // Terim sözlüğü ve kalıcı önbellek (iPhone ile aynı biçim): önceki oturumlarda çevrilen cümleler hemen gelir.
        val glossary = Glossary.load(this)
        glossaryInUse = glossary
        // Oyunun dili İngilizce değilse ücretsiz çeviri o dilden çevirir; önbellek dile göre ayrıdır, terim sözlüğü yalnız İngilizcede.
        val english = settings.sourceLanguage == "en"
        val free = MlKitTranslator(if (english) cache(MlKitTranslator.ENGINE_ID)
            else TranslationCache.shared(File(filesDir, "Translations"), MlKitTranslator.ENGINE_ID, settings.sourceLanguage),
            if (english) glossary else Glossary.Empty, settings.sourceLanguage).also { freeTranslator = it }
        val translator = engineTranslator(free)
        readyPlayback.translator = translator
        readySettingsJob = Services.scope.launch {
            Services.readyPacks.state.collect {
                synchronized(youtubeDispatch) {
                    if (!destroyed) syncReadySelection()
                }
            }
        }
        val subtitleServer = SubtitleServer(instanceId = installationId(this), key = settings.subtitleAccessKey, obsOverlay = assets.open("obs-overlay.html").bufferedReader().use { it.readText() },
            secondScreenPage = assets.open("second-screen.html").bufferedReader().use { it.readText() }).also { server = it }
        subtitleServer.pairing.setSession(true)
        subtitleServer.onPairingRequest = { _ ->
            Log.i(TAG, "TV eşleştirme istedi; onay bekleniyor")
            syncPairing(subtitleServer.pairing)
        }
        subtitleServer.onLegacyClient = { LiveState.update { it.copy(legacyTv = true) }; Log.i(TAG, "TV uygulamasını güncelleyin; geçiş bağlantısı.") }
        // TV uygulaması sürümünü akışla bildirir; eskiyse ana ekran "TV uygulamasını güncelle" der (#884, #891).
        subtitleServer.onTvAppVersion = { version, host ->
            runCatching { com.couchsubs.mobile.tv.TvAppUpdate.reported(applicationContext, version, host) }
                .onFailure { Log.w(TAG, "TV uygulaması sürümü işlenemedi: ${it.message}") }
        }
        // Telefondaki TV paketinin sürümü `link` olayıyla TV'ye gider; TV daha eskiyse paneli "TV uygulaması eski" der
        // (GitHub #1199). TV seçilmemişse LG paketi (sürümler aynı). Windows, Mac ve iPhone ile aynı.
        subtitleServer.latestTvAppVersion = runCatching {
            val tvApps = com.couchsubs.mobile.tv.TvAppUpdate
            tvApps.bundledVersion(applicationContext, settings.installedTv?.brand ?: com.couchsubs.mobile.tv.TvBrand.LG)
                ?: tvApps.bundledVersion(applicationContext, com.couchsubs.mobile.tv.TvBrand.LG)
        }.getOrNull()
        subtitleServer.sendsToTv = settings.target.showsOnTv
        subtitleServer.speakerColors = settings.speakerColors
        subtitleServer.setApart = settings.setTextApart
        // Konuşan renkleri oturum boyunca sabittir; yeni oturum yeni defterle başlar.
        com.couchsubs.mobile.core.SpeakerColors.session.reset()
        // TV alındı göndermeyi bıraktı (uygulama arka planda askıda, bağlantı yarı açık): "yeniden bağlanılıyor" gösterilir ve
        // TV bekçisi beklemeden uygulamayı yeniden açar ("Otomatik açmayı dene" ile aynı yol; LG bekçisi uygulama öne gelince
        // geri çekilmeyi de bırakır, Android TV bekçisi açma sınırını sıfırlar).
        // #1055: TV'nin başka bağlantısı açıksa bekçiye dokunulmaz (sunucu da yalnız TV'den bağlantı kalmayınca çağırır).
        subtitleServer.onTvStale = stale@{
            if (subtitleServer.connectedClients > 0) return@stale
            Backend.breadcrumb("TV alındı göndermedi: bağlantı kopmuş sayıldı, yeniden bağlanılıyor")
            com.couchsubs.mobile.tv.TvOpenRetry.request()
            markTvReconnecting()
            // #1303: uygulama arka plandaysa "CouchSubs'ı açık tutun" (iPhone ile aynı).
            TvAwayAlert.lost(this, "alındı gelmedi")
        }
        subtitleServer.onClientsChanged = { count ->
            val before = LiveState.status.value.connectedTvs
            LiveState.update { it.copy(connectedTvs = count, tvOpenProblem = if (count > 0) null else it.tvOpenProblem,
                tvReconnecting = if (count > 0) false else it.tvReconnecting) }
            if (count > 0) tvReconnectTimer?.cancel(false)
            else if (before > 0 && LiveState.status.value.running && settings.target.showsOnTv) {
                markTvReconnecting()
                TvAwayAlert.lost(this, "bağlantı kapandı")
            }
            if (count == 0) com.couchsubs.mobile.tv.TvAppUpdate.disconnected()
            if (before == 0 && count > 0) Telemetry.event(Telemetry.TV_CONNECTED, "count" to count)
            // TV uygulaması bağlandı: bu Samsung TV'de kurulu olduğu artık biliniyor (liste "yok" demiş olsa da).
            if (count > 0) settings.installedTv?.takeIf { it.brand == com.couchsubs.mobile.tv.TvBrand.SAMSUNG }
                ?.let {
                    if (settings.samsungAppSeenHost != it.host) settings.samsungAppSeenHost = it.host
                    com.couchsubs.mobile.tv.TvSessionLauncher.samsungAppConnected(it.host)
                }
        }
        subtitleServer.onEvent = { event ->
            LiveState.update { it.phoneEvent(event) }
        }
        subtitleServer.onScreenGone = { screenTextLeft() }
        // Çeviri sürerken Ayarlar'da yazı boyu ya da rengi değişirse TV hemen yeni görünüme geçer (iPhone ile aynı).
        styleListener = settings.onStyleChanged { server?.sendStyle(settings.style) }
        // Çeviri sürerken hedef TV'ye (ya da telefona) çevrilirse altyazı hemen oraya gider (iPhone ile aynı).
        targetListener = settings.onTargetChanged { server?.sendsToTv = settings.target.showsOnTv }
        // Xbox sesi çeviri sürerken hemen değişir; Xbox'a yeni oturum açılmaz (#871, iPhone/Mac/Windows ile aynı).
        xboxAudioListener = settings.onXboxAudioChanged { session?.setPlayAudio(settings.xboxAudioOnDevice) }
        if (!youtube) {
            region = settings.region
            extraAreas = settings.extraAreas.watched(settings.areaPreset)
            fullScreenArea = settings.areaPreset == com.couchsubs.mobile.core.AreaPreset.FULL
            refreshPresetAreas()
            areasListener = settings.onAreasChanged {
                region = settings.region
                extraAreas = settings.extraAreas.watched(settings.areaPreset)
                fullScreenArea = settings.areaPreset == com.couchsubs.mobile.core.AreaPreset.FULL
                refreshPresetAreas()
            }
        }
        try {
            // 8787 doluysa sunucu kendisi sabit yedek portlara (8790, 8791) geçer; TV uygulaması onları da arar (#1709).
            subtitlePort = subtitleServer.start()
            val busy = subtitleServer.busyPort
            // Dinlenen port her oturumda kalıcı günlüğe; 8787 doluysa ana ekranda uyarı (Mac, iPhone ve Windows ile aynı).
            com.couchsubs.mobile.translation.TranslationLog.write(SubtitleServer.portLogLine(subtitlePort, busy))
            LiveState.update { it.copy(serverPortBusy = busy == SubtitleServer.DEFAULT_PORT) }
            subtitleServer.sendStyle(settings.style)
            liveServer = subtitleServer
            if (!youtube) {
                launchTv(subtitleServer.accessKey)
                watchSenderAddress()
            }
        } catch (error: Exception) {
            Log.e(TAG, "SSE server", error)
            LiveState.update { it.copy(error = getString(R.string.error_port)) }
        }

        // Klipten okunan satırlar ortak havuza gönderilmez (oyun yazısı değildir).
        val linePool = LinePool(File(filesDir, "line-pool.json"), "CouchSubs Android ${BuildConfig.VERSION_NAME}",
            enabled = settings.sharePool && replacement == null)
        pool = linePool
        // Paketler burada açılır (ilk altyazı beklemesin); kapalıysa hiç açılmaz. Bellek yetmezse paketsiz sürülür:
        // çeviri motoru çalışır, uygulama kapanmaz ve PS5 bağlantısı kopmaz.
        // Deneme satırları paketlerde aranmaz.
        // Paketler İngilizce→Türkçedir: oyunun dili başkaysa aranmaz (Mac/iPhone ile aynı).
        var packTitles = if (!settings.packsEnabled || demo || youtube || settings.sourceLanguage != "en") null else try {
            library.infos.associate { it.id to it.title }
        } catch (error: OutOfMemoryError) {
            Log.e(TAG, "packs", error)
            null
        }
        Backend.breadcrumb("çeviri: paketler ${packTitles?.size ?: "yok"}")
        // Paketler kapalıyken de oyun okunan satırlardan tanınır (#1443): GTA 6 telefonu oyun bilinmeden aranmaz.
        var identifyFromPacks = !demo && !youtube && settings.sourceLanguage == "en"
        // Ayarlardan paket içe aktarılınca ya da silinince bu oturumun paketleri hemen yeniden okunur.
        Services.onLocalPacksChanged = {
            try {
                library.reload()
                if (packTitles != null) packTitles = library.infos.associate { it.id to it.title }
            } catch (error: OutOfMemoryError) {
                Log.e(TAG, "packs reload", error)
            }
        }
        reader = SubtitleReader(settings.sourceLanguage)
        nativePrompts.reset()
        dubbingReadGuard.reset()
        // Ekranda menü varken altyazı bekletilir; menü kapanınca bekletilen konuşma satırı gönderilir (#1240). Ek alanlar
        // haritanın yazısını okuduysa da harita menü sayılır (RegionWatcher.mapRecentlyRead, #1735): yer adları altyazıya
        // karışmaz.
        val held = com.couchsubs.mobile.core.MenuHeldSender(
            subtitleServer, { detector.menu || regionWatcher?.mapRecentlyRead == true }, { diag(it) })
        menuSender = held
        pipeline =SubtitlePipeline(legacyTranslator(translator), held).apply {
            nativeTurkish = { settings.nativeTurkishDubbing }
            publishesTurkishSource = false
            // GTA 6'nın altyazısı beyazdır: telefon bulunamasa da sohbet balonları (açık zeminde koyu yazı) altyazı olmaz.
            lightInkGame = playsGta6
            // Paketler hiç kullanılmıyorsa nedeni kaynak özetinde bir kez (oyun dili İngilizce değil, ayar kapalı; CS-23K2TN).
            packsUnusedReason = if (demo) null else com.couchsubs.mobile.core.PackLogSummary.unusedReason(settings.sourceLanguage, settings.packsEnabled)
            // Altyazı alanında konuşan adıyla satır okundu: ekranda menü yok (#1240).
            onDialogue = { detector.noteDialogue() }
            // Altyazı alanında menünün geçmiş listesi okundu: menü sürer, listeden bekletilen satır gönderilmez.
            onList = {
                detector.noteList()
                held.forget()
            }
            echoPaused = { detector.menu }
            // Yarım ya da bozuk okuma hemen çevrilmez; aynı satırın en iyi okuması çevrilir (Windows ve iPhone ile aynı).
            holdReadings = true
            liveSpeechEnabled = {
                !readyMode() && settings.dubbingEnabled && settings.professionalDubbing && (!youtube || !youtubeUiVisible)
            }
            onLiveSpeech = speech@{ lines, capturedAt ->
                if (readyMode()) return@speech
                Services.dubber.apply {
                    liveStats.pair()
                    server = this@TranslationService.server
                }.speak(lines, settings.dubbingCast, settings.dubbingOutput, capturedAt)
            }
            dubbingLatency = { Services.dubber.latency }
            onPrepareSpeech = { lines -> if (!readyMode() && thermal < 2) Services.dubber.preload(lines) }
            onSpeechDrop = { reason, count ->
                Services.dubber.liveStats.translationDrop(count, reason)
                Log.d(TAG, "JARVIS replik çıkarıldı ($count) — $reason")
            }
            // "Yalnızca Oyun Paketi" (#1431): paketler bu oturumda açıksa ve ayar açıksa; deneme modunda kapalı (Mac ile aynı).
            packOnly = { !settings.nativeTurkishDubbing && packTitles != null && settings.usesPackOnlySubtitles }
            applyWaits(settings.misreadWaitMs, settings.partialWaitMs)
            echo = com.couchsubs.mobile.core.SubtitleEcho.shared
            packLookup = { text ->
                if (packTitles != null && settings.packsEnabled) {
                    library.setDisabled(settings.disabledPacks)
                    PackLookup.match(library, text)
                } else null
            }
            showSpeakerNames = { settings.showSpeakerNames }
            // Görev satırı altyazıya girmez; "auto-mission" ek alanı olarak kendi yerinde ve özgün stilinde gösterilir. Görev
            // satırı altyazı alanının içindedir: "Ekran yazılarını otomatik çevir" kapalıyken de çevrilir (yalnız açıkken
            // "Görev ve hedef yazısı" türüne bakılır). Kullanıcı bildirimi (X, beta.100–104): görev satırı altyazıdan ayrılıyor
            // ama ayar kapalı olduğu için hiç çevrilmiyordu (Windows ve Mac ile aynı).
            missionAreas = emptyList()
            onMissionChanged = { region ->
                missionAreas = if (region != null && settings.screenTextAllows(com.couchsubs.mobile.core.ScreenTextKind.MISSION))
                    listOf(com.couchsubs.mobile.core.ExtraArea(com.couchsubs.mobile.core.MissionLine.AREA_ID, "Mission", region, auto = true))
                else emptyList()
            }
            // "Tam ekran" alanda ekranın kenarındaki bildirim kartı (sağ altta mesaj önizlemesi, solda kayan bildirim) altyazıya
            // girmez; kendi yerinde ve özgün stilinde gösterilir, ekranın ortasına çizilmez (Windows ve Mac ile aynı).
            noticeAreas = emptyList()
            onNoticesChanged = { areas -> noticeAreas = areas }
            onPackMissed = { text -> linePool.offer(text) }
            // Telefon ayarı kapalıyken GTA 6 telefonunun listesi altyazı yolunda sahne yazısı sayılırsa oturumda bir kez ipucu.
            onSceneTextDropped = { reason ->
                if (synchronized(gamePhoneHint) { gamePhoneHint.observe(reason, settings.readsGamePhone, playedGame) }) {
                    diag("telefon çevirisi kapalı: telefon listesi altyazı sayılmadı ($reason), ipucu gösterildi")
                    LiveState.update { it.copy(gamePhoneHint = true) }
                }
            }
            // Altyazı alanında okunup sahne yazısı sayılan bloklar nedeniyle günlüğe (GitHub #822).
            onLog = { Log.i(TAG, it) }
            // Altyazının gecikme dökümü 30 sn'de bir tek satır (kare aralığı, yazı tanıma, kararlılık, bekletme, sıra, çeviri).
            onTiming = { Log.i(TAG, it) }
            // Satırların kaynağı (paket/önbellek/sözlük/motor) 30 sn'de bir kalıcı günlüğe (CS-UPX35S: ceviri.log altyazı
            // satırı yazmadığı için "paket varken çeviri bozuk" bildirimi günlükten çözülemiyordu).
            onSourceSummary = { line -> com.couchsubs.mobile.translation.TranslationLog.write(line) }
            onPairShown = { pair ->
                LiveState.shown(pair, pair.packId?.let { packTitles?.get(it) ?: it })
                // Türkçe dublaj (iPhone ve masaüstüyle aynı): yeni altyazının cümleleri telefonun Türkçe sesiyle okunur. Aslıyla
                // gösterilen ünlem ("Hey!", #1576) seslendirilmez (iPhone ve masaüstünde de konuşma gitmez).
                if (!readyMode() && settings.dubbingEnabled && !settings.professionalDubbing && (!youtube || !youtubeUiVisible) &&
                    !pair.displayOnly && pair.origin != SubtitlePipeline.ORIGINAL) {
                    val lines = if (pair.origin == SubtitlePipeline.NATIVE_TURKISH) {
                        com.couchsubs.mobile.core.SpokenLine.nativeTurkish(pair.source)
                    } else {
                        com.couchsubs.mobile.core.SpokenLine.of(pair.source, pair.translation)
                    }
                    Services.dubber.apply {
                        server = this@TranslationService.server
                        onCastChanged = { json -> settings.dubbingCast = json }
                    }.speak(lines, settings.dubbingCast, settings.dubbingOutput)
                }
                if (replacement == null) {
                    // Paketler kapalıyken satır pakette yalnız oyunu tanımak için aranır (#1443; PlayedGame.noteLine). Paketler
                    // ilk kez burada açılır; bellek yetmezse bu oturumda bir daha denenmez.
                    val packsOn = packTitles != null && settings.packsEnabled
                    val identify = if (pair.origin != "paket" && identifyFromPacks && !packsOn) pair.source else null
                    try {
                        if (identify != null) library.setDisabled(settings.disabledPacks)
                        PlayedGame.noteLine(pair.origin == "paket", library, identify)
                    } catch (error: OutOfMemoryError) {
                        identifyFromPacks = false
                        Log.e(TAG, "packs identify", error)
                    }
                }
                Services.addToHistory(pair.source, pair.translation,
                    if (pair.origin == "paket") com.couchsubs.mobile.core.SubtitleHistory.PACK else com.couchsubs.mobile.core.SubtitleHistory.ENGINE)
                // Paket başına oturumda bir kez (her satırda olay göndermeyelim); toplam sayı oturum sonunda gider.
                pair.packId?.let { id -> if (packsUsed.add(id)) Telemetry.event(Telemetry.PACK_HIT, "pack" to id) }
            }
            onTranslationResult = { error ->
                LiveState.update { it.copy(error = error?.let { getString(R.string.error_translation) }) }
            }
        }
        if (!youtube) {
            // Ek alanlar aynı paketlerle ve aynı motorla (ayrı bir örnekle; altyazının bağlamına karışmasın) çevrilir; satırları
            // ortak havuza önerilmez (arayüz yazıları havuzu kirletmesin). Mac ve iPhone ile aynı.
            val areaReader = SubtitleReader(settings.sourceLanguage).also { regionReader = it }
            // Ön okuma, bulut kotasını tüketmemeli veya paketin son eşleşmesini (oyun tanıma) değiştirmemeli.
            val areaTranslator = legacyTranslator(engineTranslator(free.separate()))
            val earlyTranslator = if (settings.engine == EngineChoice.FREE && packTitles == null) legacyTranslator(engineTranslator(free.separate())) else null
            regionWatcher = com.couchsubs.mobile.core.RegionWatcher({ crop -> (regionReader ?: areaReader).read(crop.pixels as RegionPixels) },
                areaTranslator, subtitleServer,
                prefetchWork = regionPrefetch,
                prefetchTranslator = earlyTranslator ?: areaTranslator,
                readPhone = { flat -> (regionReader ?: areaReader).read(RegionPixels(flat.nv21, flat.width, flat.height, 0L)) }).apply {
                prefetchesTranslations = earlyTranslator != null
                // Kendi ek alandaki tuş çubuğu da arayüz sözlüğünden (#1606; Mac/iPhone ve Windows gibi, hedef dil Türkçe).
                translatesUiCommands = settings.sourceLanguage == "en" && settings.targetLanguage == "tr"
                subtitleEcho = com.couchsubs.mobile.core.SubtitleEcho.shared
                // Aşama süreleri (okuma, çizim, telefon izleme, bütün kare kopyası) 30 sn'de bir (beta.103 yavaşlık bildirimi).
                onTiming = { Log.i(TAG, it) }
                // Ek alanda (telefon mesajı, görev, bildirim) okunup çevrilmeyen yazının nedeni, telefon satırları ve düzeni altyazı
                // günlüğüne; kalıcı günlüğe de seyreltilerek ([diag], #1654).
                onLog = { diag(it) }
                // Ayarlar'daki ekran yazısı türleri (telefon, görev, yardım/eylemler, menüler, diğer).
                allows = { kind -> settings.screenTextAllows(kind) }
                // "GTA 6 Telefon Mesajları: Yanda Panel / Balonların Üstünde"; panelin yazısı altyazı boyutuyla (Mac ile aynı).
                phonePanel = {
                    com.couchsubs.mobile.core.PhonePanelOptions(settings.phoneMessagesPanel,
                        com.couchsubs.mobile.core.ScreenPhoneCard.textScale(settings.style.fontSize))
                }
                // Altyazı okuması yavaşsa ya da uzun süredir bitmediyse ek alanlar seyrek okunur (Mac, iPhone ve Windows ile aynı).
                slowdown = {
                    val since = readStartedAt
                    com.couchsubs.mobile.core.ReadPressure.slowdown(lastOcrMs,
                        if (since == 0L) 0L else com.couchsubs.mobile.core.monotonicClock() - since)
                }
                // Okunup yazı bulunamayan ya da gürültü çıkan otomatik alan: bulucu o görüntüyü bir daha önermez.
                onAutoRejected = { id ->
                    detector.rejected(id)
                    autoAreas = detector.areas
                }
                // Menüde okunan tuş ipucu ya da görev/HUD yazısı menü bileşeni sayılmaz (#1240).
                onAutoHud = { id -> detector.markHud(id) }
                // Konsolun ana ekranı görülünce paketten tanınan oyun bırakılır (#1576; Windows, Mac ve iPhone aynı).
                onTextRead = { text -> if (!demo) PlayedGame.noteScreenText(text) }
                packLookup = { text ->
                    if (packTitles != null && settings.packsEnabled) {
                        library.setDisabled(settings.disabledPacks)
                        PackLookup.match(library, text)
                    } else null
                }
            }
        }
        background.scheduleWithFixedDelay({ linePool.flush() }, LinePool.FLUSH_INTERVAL_MS, LinePool.FLUSH_INTERVAL_MS, TimeUnit.MILLISECONDS)
        // Ücretsiz modelin ilk indirilmesi (yaklaşık 30 MB); oyun paketleri beklemeden çalışır.
        background.execute {
            try {
                if (!readyMode()) free.prepare()
            } catch (error: Exception) {
                Log.w(TAG, "ML Kit model", error)
                // Deneme modu model olmadan da hazır çeviriyle sürer; uyarı gösterilmez.
                if (!demo) {
                    val message = when (ModelDownloadRecovery.classify(error)) {
                        ModelDownloadProblem.NETWORK -> R.string.error_model_network
                        ModelDownloadProblem.STORAGE -> R.string.error_model_storage
                        ModelDownloadProblem.UNAVAILABLE -> R.string.error_model_unavailable
                        ModelDownloadProblem.TIMEOUT -> R.string.error_model_timeout
                        ModelDownloadProblem.UNKNOWN -> R.string.error_model
                    }
                    LiveState.update { it.copy(error = getString(message)) }
                }
            }
        }

        val onFrame: (com.couchsubs.mobile.remoteplay.VideoFrame) -> Unit = onFrame@{ frame ->
            val callbackAt = com.couchsubs.mobile.core.monotonicClock()
            val captureClock = frame.observedAt ?: callbackAt
            val now = System.currentTimeMillis()
            val captureEpoch = youtubeEpoch
            val packMode = readyMode()
            if (youtube && (youtubePaused || youtubeUiVisible)) return@onFrame
            // Bellek sınırdaysa (MemoryGuard) önbellekler boşaltılır, telefon araması ve kare işleme birkaç saniye seyrekleşir
            // (iPhone ile aynı; #1488, #1490, #1492, #1494). Çeviri kesilmez.
            val memory = memoryGuard.frame(now) { memoryNow() }
            memory.flush?.let { trimMemory(it) }
            // Bellek sınırın %80'ini geçtiyse okuma hattı yeniden kurulur, en çok 10 dk'da bir; 5 sn sonra önce/sonra
            // günlüğe (CS-ESXRNP; iPhone ile aynı).
            when (val rebuild = memoryGuard.rebuild(now) { memoryNow() }) {
                is com.couchsubs.mobile.core.MemoryGuard.Rebuild.Now -> rebuildForMemory(rebuild.beforeMb)
                is com.couchsubs.mobile.core.MemoryGuard.Rebuild.Settled -> {
                    val line = com.couchsubs.mobile.core.MemoryGuard.rebuildLine(rebuild.beforeMb, rebuild.afterMb)
                    Log.i(TAG, "sağlık: $line")
                    Backend.breadcrumb("sağlık: $line")
                    com.couchsubs.mobile.translation.TranslationLog.write(line)
                }
                null -> Unit
            }
            phoneTracker.slowdown = memoryGuard.phoneFactor(now)
            // Isı yüksekken telefon kapalıyken GTA 6 telefon araması seyrekleşir ([com.couchsubs.mobile.core.ReadPace.phoneSearchFactor],
            // CS-3KAQR6; iPhone ile aynı).
            phoneTracker.thermal = thermal
            if (!memory.takes) {
                rapidFrames.clear()
                return@onFrame
            }
            if (!youtube && !packMode) {
                if (screenRequested.compareAndSet(true, false)) startScreen(frame)
                else if (screenRefreshRequested.compareAndSet(true, false)) startScreen(frame, refresh = true)
                else followTick(frame, now)
                // Çevirisi gösterilen ekran yazıları hâlâ yerinde mi: özgün yazı kalkınca çevirisi de bu karede kalkar
                // (ScreenPresence; Mac/iPhone/Windows aynı). Parlaklık karenin Y düzleminden okunur.
                server?.let { live ->
                    val buffer = frame.buffer
                    val limit = buffer.capacity()
                    live.observe { box ->
                        com.couchsubs.mobile.core.ScreenPresence.patch(box, frame.width, frame.height) { x, y ->
                            val index = y * frame.rowStride + x
                            if (index < limit) buffer.get(index).toInt() and 0xFF else 0
                        }
                    }
                }
            }
            // Menü açıkken (tekerlek, duraklatma menüsü) altyazı okunur ama gönderilmez, bekletilir: menünün alt ortadaki
            // etiketleri altyazı olarak gösterilmesin; menü kapanınca bekletilen konuşma satırı gönderilir (MenuHeldSender,
            // #1240). Eskiden menüde altyazı hiç okunmuyordu; menü sanılan anlarda konuşma satırları kayboluyordu.
            // Menüdeki kareler sessizlik özetinde sayılır (bkz. SubtitlePipeline.skipForMenu).
            if (!packMode && menuSender?.poll() == true) pipeline?.skipForMenu()
            // Telefon izleyicisi altyazı okumasından önce bakar: telefon açık değilken onun bu aralıktaki araması altyazı
            // hattının da sonucudur, telefon kare iş parçacığında ikinci kez aranmaz ([GamePhoneTracker.unaided], CS-5KWE5M).
            if (!youtube && !packMode) offerGamePhone(frame)
            // Sampling is independent of OCR availability. The actual recognizer keeps its
            // original serial and thermal cadence. Special GTA phone/card paths still use
            // the original live frame, because their metadata is frame-specific.
            val area = region
            val recall = (packMode || settings.dubbingEnabled && settings.professionalDubbing &&
                settings.rapidDialogueCapture && !demo && !playsGta6) && !detector.menu &&
                !fullScreenArea && thermal < 2
            val readyLast = lastReadyReadAt
            if (!packMode) lastReadyReadAt = null
            val readyInterval = com.couchsubs.mobile.core.ReadPace.waitMs(0L, 0L, thermal, live = true, rapid = recall)
            val due = if (packMode) {
                readyLast == null || callbackAt - readyLast >= readyInterval
            } else com.couchsubs.mobile.core.ReadPace.waitMs(now, lastRead.takeIf { it > 0 }, thermal,
                live = settings.dubbingEnabled && settings.fastSubtitleDetection &&
                    ((settings.nativeTurkishDubbing && settings.extraDubbingOcrVerification) ||
                        (settings.professionalDubbing && (settings.smartSubtitleOcr || settings.rapidDialogueCapture) && !demo)),
                rapid = recall && settings.fastSubtitleDetection) == 0L
            val recallKey = listOf(sourceGeneration, captureEpoch, area, frame.width, frame.height, reader, settings.sourceLanguage)
            fun offerRapidFrame() {
                val offered = rapidFrames.offer(recallKey, captureClock) {
                    // Cap memory before allocation; copy only ROI (decoder reuses its buffer).
                    SubtitleReader.copyRegion(frame, area,
                        maxPixels = com.couchsubs.mobile.core.SubtitleFrameIdentity.MAX_PIXELS, lumaOnly = packMode, pooled = packMode)
                }
                if (packMode && offered.dropped > 0) readyDiagnostics.count("buffer_discarded", offered.dropped)
                Services.dubber.liveStats.bufferOffer(offered.stored, offered.dropped)
            }
            if (!recall) rapidFrames.clear()
            else if (reading.get() || !due) offerRapidFrame()
            if (!reading.get() && due) {
                // Karenin geldiği an: gecikme buradan TV'ye gidene kadar ölçülür (hattın saatiyle).
                val capturedAt = captureClock
                // Karede GTA 6 telefonu açıksa ekranındaki satırlar altyazı değildir; telefon seyrek aranır, bulunan yer
                // sonraki okumalara da geçerlidir (Mac, Windows: SubtitlePipeline.findsPhone). Yalnız GTA 6'da: başka oyunda
                // (ya da karanlık sahnede) yanlış bulunan telefon alt şeritteki altyazıyı silmesin. Telefon ayarı kapalıyken de
                // aranır (#1282; yalnız bulmak için, okunmaz, çevrilmez): telefonun mesaj listesi altyazı olarak çevrilip gidip
                // geliyordu; bulunan telefonun satırları altyazı sayılmaz, telefon art arda bulunursa oturumda bir kez ipucu.
                // Açık telefon tek ıskada bırakılmaz ve son yerinde gevşek doğrulanır (SubtitlePipeline.heldPhone).
                if (packMode || !playsGta6) {
                    subtitlePhone = null
                    subtitlePhoneMisses = 0
                    subtitlePhoneGlow.reset()
                    subtitlePhoneCandidate = null
                } else if (now - subtitlePhoneAt >= com.couchsubs.mobile.core.GamePhoneTracker.INTERVAL_MS * subtitlePhoneFactor(now) ||
                    now < subtitlePhoneAt) {
                    subtitlePhoneAt = now
                    // Doğrulanmamış adayın yerinde de gevşek doğrulama denenir (#1251).
                    val near = subtitlePhone ?: subtitlePhoneCandidate
                    // Telefon ve aday yokken izleyicinin bu aralıktaki near'sız araması kullanılır (aynı kare, aynı arama).
                    val unaided = if (near == null) phoneTracker.unaided(com.couchsubs.mobile.core.monotonicClock(),
                        com.couchsubs.mobile.core.GamePhoneTracker.INTERVAL_MS * subtitlePhoneFactor(now))
                        ?.takeIf { it.width == frame.width && it.height == frame.height } else null
                    val looked = if (unaided != null) {
                        com.couchsubs.mobile.core.ScreenPhoneCard.search(unaided.search, unaided.width, unaided.height)
                    } else {
                        val started = System.nanoTime()
                        try {
                            com.couchsubs.mobile.core.ScreenPhoneCard.search(com.couchsubs.mobile.ocr.LivePhoneImage(frame), near)
                        } catch (error: Exception) {
                            null
                        }.also { regionWatcher?.timing?.add(com.couchsubs.mobile.core.RegionWatcher.STAGE_TRACK, System.nanoTime() - started) }
                    }
                    // Karanlıkta arama ıskalarsa son yerinde ekranın ışığına bakılır (izleyiciyle aynı eşikler ve süre, #1443).
                    val image = com.couchsubs.mobile.ocr.LivePhoneImage(frame)
                    val glowing = subtitlePhoneGlow.observe(looked?.phone?.pose, subtitlePhone?.pose, now) {
                        try { com.couchsubs.mobile.core.GamePhoneGeometry.glow(image, it) } catch (error: Exception) { null }
                    }
                    glowing.began?.let { began ->
                        diag("telefon karanlıkta ekranının ışığıyla tutuluyor, ekranındaki satırlar altyazı sayılmıyor (ekran " +
                            "${Math.round(began.screen)}/255, çevresi ${Math.round(began.ring)}/255)")
                    }
                    val (next, misses) = com.couchsubs.mobile.core.SubtitlePipeline.heldPhone(looked?.phone, subtitlePhone,
                        subtitlePhoneMisses, glowing.holds)
                    subtitlePhone = next
                    subtitlePhoneMisses = misses
                    val (candidate, since) = com.couchsubs.mobile.core.SubtitlePipeline.candidate(
                        if (next == null) looked?.candidate else null, subtitlePhoneCandidate, subtitlePhoneCandidateSince, now)
                    subtitlePhoneCandidate = candidate
                    subtitlePhoneCandidateSince = since
                    val found = subtitlePhone != null
                    if (synchronized(gamePhoneHint) { gamePhoneHint.observePhone(found, settings.readsGamePhone, playedGame) }) {
                        diag("telefon ipucu: telefon çevirisi kapalı, GTA 6 telefonu ekranda bulundu")
                        LiveState.update { it.copy(gamePhoneHint = true) }
                    }
                }
                // Telefon doğrulanmadıysa doğrulanmayı bekleyen adayın ekranındaki satırlar kısa süre bekletilir.
                val unconfirmed = !packMode && subtitlePhone == null && playsGta6 && com.couchsubs.mobile.core.SubtitlePipeline.holdsCandidate(
                    subtitlePhoneCandidate, subtitlePhoneCandidateSince, now)
                val phone = subtitlePhone ?: if (unconfirmed) subtitlePhoneCandidate else null
                // GTA 6'nın sağ alttaki bildirim kartı (gelen arama, mesaj) altyazı alanından bağımsız kendi yerinde çevrilir
                // (NoticeCard, #1443): oyun GTA 6 iken ve ekran yazısı ya da telefon çevirisi açıkken. Kart araması kare
                // arabelleği yeniden kullanıldığı için Y düzleminin küçük kopyasında yapılır (Mac/iPhone ve Windows aynı).
                val cards = if (!packMode && !youtube && com.couchsubs.mobile.core.NoticeCard.enabled(true, playedGame, settings.autoScreenText, settings.readsGamePhone)) {
                    val buffer = frame.buffer
                    val limit = buffer.capacity()
                    com.couchsubs.mobile.core.NoticeCard.grid(frame.width, frame.height) { x, y ->
                        val index = y * frame.rowStride + x
                        if (index < limit) buffer.get(index).toInt() and 0xFF else 0
                    }
                } else null
                val buffered = if (recall) rapidFrames.take(recallKey, captureClock,
                    maxWaitMs = if (packMode) 120L else 250L) else null
                if (buffered != null) {
                    if (packMode && buffered.dropped > 0) readyDiagnostics.count("buffer_discarded", buffered.dropped)
                    Services.dubber.liveStats.bufferTake(buffered.sample != null, buffered.dropped)
                }
                val sample = buffered?.sample
                if (sample != null) offerRapidFrame()
                (sample?.value ?: SubtitleReader.copyRegion(frame, area, lumaOnly = packMode, pooled = packMode))?.let { pixels ->
                    val trace = if (packMode || (settings.dubbingEnabled && com.couchsubs.mobile.core.Alpha20.events)) readyDiagnostics.frame(sample?.capturedAt ?: capturedAt) else null
                    if (trace != null) {
                        val nextEligible = maxOf(readyLast?.plus(readyInterval) ?: callbackAt, readyWorkerFinishedAt ?: callbackAt)
                        trace.stage("frame_wait", callbackAt - nextEligible)
                        trace.stage("buffer_age", callbackAt - (sample?.lastSeenAt ?: capturedAt))
                        trace.stage("buffer_first_seen_age", callbackAt - trace.firstSeenAt)
                        trace.stage("source_capture", pixels.sourceCaptureNanos / 1_000_000)
                        trace.stage("roi_copy", (pixels.captureNanos - pixels.sourceCaptureNanos) / 1_000_000)
                        if (packMode) lastReadyReadAt = callbackAt
                    }
                    lastRead = now
                    reading.set(true)
                    val frameGeneration = sourceGeneration
                    val readyEpoch = synchronized(youtubeDispatch) {
                        syncReadySelection()
                        readyPlayback.session.epoch
                    }
                    try {
                        val submittedAt = com.couchsubs.mobile.core.monotonicClock()
                        ocr.execute {
                            trace?.stage("ocr_executor", com.couchsubs.mobile.core.monotonicClock() - submittedAt)
                            if (frameGeneration != sourceGeneration || area != region || destroyed ||
                                (youtube && (youtubePaused || youtubeUiVisible || captureEpoch != youtubeEpoch))) {
                                if (trace != null) readyWorkerFinishedAt = com.couchsubs.mobile.core.monotonicClock()
                                pixels.release()
                                reading.set(false)
                            } else read(pixels, area,
                                (if (packMode) sample?.lastSeenAt else sample?.capturedAt) ?: capturedAt,
                                phone, unconfirmed, cards, captureEpoch, frameGeneration, readyEpoch, trace)
                        }
                        if (youtube) youtubeOcrSubmitted.incrementAndGet()
                    } catch (_: java.util.concurrent.RejectedExecutionException) {
                        pixels.release()
                        reading.set(false)
                    }
                }
            }
            if (youtube || packMode) return@onFrame
            offerScreenText(frame)
            // Ek alanlar saniyede bir, kendi iş parçacığında okunur; altyazı okumasını beklemez, onu bekletmez.
            // Oyun telefonu açıkken telefonun yazıları telefon okuyucusundadır; kenar bildirimi sayılmaz (telefon çevirisi
            // kapalıyken de: görünen telefon, [phoneSeen]). Toptan kesme yok: telefon elde dururken gelen bildirim de
            // çevrilsin diye yalnız telefona (payıyla) değen alan düşer; telefonun yeri henüz bilinmiyorsa hiçbiri okunmaz
            // (Windows ScreenNotices.AreasToRead ve Mac aynı; OutsidePhone eşitliği #1379).
            val notices = ScreenNotices.areasToRead(noticeAreas, phonePresent = phoneSeen || phoneOpen, phone = phoneBounds)
            // Bütün kare, ekran yazısının çizim kipi ve yanına yazmanın boş alanı onda ölçülsün diye (#1339) yalnız turda
            // okunacak alan varsa ve turda bir kez kopyalanır; arabelleği turlar arasında yeniden kullanılır (beta.103'te her
            // turda yeni ~4 MB kopya alınıyordu).
            var screenTaken: RegionPixels? = null
            val screenText = com.couchsubs.mobile.core.ScreenTextDetector.outsidePhone(autoAreas, if (phoneSeen) phoneBounds else null)
            // "Menülerde Türkçeyi yanına yaz" kapalıyken (varsayılan) arayüz yazısı yerinde örtülür (Mac/iPhone ve Windows aynı).
            regionWatcher?.writesBeside = settings.screenTextBeside
            regionWatcher?.offer(extraAreas + presetAreas + missionAreas + notices + screenText, crop = { r ->
                SubtitleReader.copyRegion(frame, r)?.let {
                    com.couchsubs.mobile.core.RegionWatcher.Crop(it, com.couchsubs.mobile.core.RegionSignature.of(it.nv21, it.width, it.height), it.gray, it.color)
                }
            }, screen = {
                SubtitleReader.copyRegion(frame, WHOLE_FRAME, screenBuffer.getAndSet(null))?.let {
                    screenTaken = it
                    com.couchsubs.mobile.core.RegionWatcher.Screen(it.gray, it.color)
                }
            }, run = { task ->
                val used = screenTaken
                regionWork.execute {
                    try {
                        task.run()
                    } finally {
                        if (used != null) screenBuffer.set(used)
                    }
                }
            })
            FramePreview.offer(frame, now)
        }
        var wasUnreachable = false
        val onState: (SessionState) -> Unit = { state ->
            val wasStreaming = streaming
            streaming = state == SessionState.Streaming
            // "PS5 bağlantısı koptuğunda bildir" (iPhone ile aynı): uygulama ekranda değilken akış koparsa bildirim.
            if (streaming) ConnectionAlert.cancel(this)
            else if (ConnectionAlert.shouldPost(wasStreaming, (state as? SessionState.Disconnected)?.kind, demo,
                    settings.notifyDisconnect, ConnectionAlert.appVisible())) ConnectionAlert.post(this)
            if (!streaming) {
                PlayedGame.consoleReported(null)
                resetGamePhone()
                regionWatcher?.reset()
                resetScreenText()
            }
            // Bağlantı koptuysa (görüntü bekçisi dahil) TV'de eski altyazı kalmasın (iPhone, Mac ve Windows'taki gibi).
            if (state is SessionState.Disconnected || (wasStreaming && !streaming)) resetReadyPlayback(reason = "stream")
            if (state is SessionState.Disconnected) {
                pipeline?.reset()
                server?.clear()
            }
            // PS5'e uzun süre ulaşılamıyor: TV'de de kısa not (bu duruma girerken bir kez; iPhone, Mac, Windows ile aynı).
            val unreachable = (state as? SessionState.Disconnected)?.kind == DisconnectKind.UNREACHABLE
            if (unreachable && !wasUnreachable) server?.sendSubtitle(psKind.named(getString(R.string.phase_unreachable)), UNREACHABLE_NOTE_MS)
            wasUnreachable = unreachable
            val now = System.currentTimeMillis()
            val gaveUp = synchronized(reconnectOffer) {
                reconnectOffer.update(state == SessionState.Streaming, now)
                session?.hasGivenUp == true
            }
            connectingHandler.post { connectingChanged(state) }
            LiveState.update {
                it.withStreaming(state == SessionState.Streaming)
                    .copy(phase = describe(state), notLiveSince = reconnectOffer.notLiveSince, gaveUp = gaveUp)
            }
        }
        // Oynanan oyun (PS5'in bildirdiği, kullanıcının seçtiği ya da paketten tanınan; bkz. PlayedGame): havuza giden
        // satırlar bu oyunla gider. Klipte oyun aranmaz, sorulmaz.
        if (replacement == null) {
            PlayedGame.packTitles = { packTitles?.filterKeys { it != GameSense.GENERAL_PACK }?.values?.toList() ?: emptyList() }
            // Elle seçilen oyunda satırlar yalnız o oyunun paketinde aranır, paketi yoksa hiç aranmaz (#218).
            PlayedGame.packs = library
            PlayedGame.onChange = { game ->
                resetReadyPlayback()
                resetGamePhone()
                regionWatcher?.reset()
                playedGame = game?.name
                playsGta6 = game?.name?.let { com.couchsubs.mobile.core.GameName.key(it) == "gta 6" } == true
                pipeline?.lightInkGame = playsGta6
                refreshPresetAreas()
                resetScreenText()
                linePool.setGame(game)
                // Yeni oyun: o oyunun (havuzdan otomatik) paketi sunucuda yeni çıkmış olabilir; inerse bu oturumun
                // paketleri hemen yeniden okunur (iPhone'daki gibi).
                if (game != null) Services.refreshPacks(force = false, maxAgeMs = PackStore.GAME_CHECK_MS) {
                    try {
                        library.reload()
                        if (packTitles != null) packTitles = library.infos.associate { it.id to it.title }
                    } catch (error: OutOfMemoryError) {
                        Log.e(TAG, "packs reload", error)
                    }
                }
            }
            // Xbox çalışan oyunu bildirmez: Xbox için son seçilen oyun kendiliğinden kullanılır; yoksa Oyun satırı vurgulanır
            // ve günlükte tek satır (Windows, Mac, iPhone ile aynı).
            PlayedGame.log = { Log.i(TAG, it) }
            PlayedGame.start(xboxConsole?.name?.ifEmpty { "Xbox" } ?: console!!.name.ifEmpty { console.host }, settings, startedAt,
                xbox = xboxConsole != null)
            // Oyun iki dakikada tanınmazsa kart açılır (ayar ve ortak havuz açıksa, oturumda bir kez).
            background.scheduleWithFixedDelay({ PlayedGame.checkAsk(System.currentTimeMillis()) }, 15, 15, TimeUnit.SECONDS)
            // Bağlıyken iki dakikada bir PS5'e çalışan oyun sorulur (Xbox'ta bu soru yok; oyun paketten tanınır).
            if (xboxConsole == null) background.scheduleWithFixedDelay({
                try {
                    // Her yoklamada güncel kayıt kullanılır (oturum PS5'i yeni adreste bulmuş olabilir); yanıt yoksa PS5 ağda
                    // kimliğiyle aranır ve kayıt güncellenir.
                    if (streaming) {
                        val finder = ConsoleFinder(settings.console ?: console!!).also { it.onChange = { moved -> settings.console = moved } }
                        PlayedGame.consoleReported(ConsoleDiscovery.runningGame(finder))
                    }
                } catch (error: Exception) {
                    Log.w(TAG, "running game", error)
                }
            }, GAME_PROBE_MS / 4, GAME_PROBE_MS, TimeUnit.MILLISECONDS)
        } else {
            // Klipte oyun seçimi geçmez: önceki oturumun seçimi paket aramasını sınırlamasın.
            PlayedGame.packs = null
            library.limitToGame(null)
        }
        val makeSource: () -> FrameSource = {
            // Yeniden bağlanırken kapatılan eski oturumun geç gelen durumu yeni oturumun durumunu ezmez.
            val generation = ++sourceGeneration
            val stateOf: (SessionState) -> Unit = { state -> if (generation == sourceGeneration) onState(state) }
            replacement?.create(this, onFrame, stateOf)
                ?: xboxConsole?.let { XboxStreamSession(this, Services.xboxAuth, it, onFrame, stateOf, ::describeXbox,
                    playAudio = settings.xboxAudioOnDevice) }
                ?: StreamSession(settings.console ?: console!!, accountId!!, onFrame, stateOf,
                    onConsoleMoved = { moved -> settings.console = moved }, loginPasscode = settings.loginPasscode)
        }
        // A MediaProjection token is single-use. Reconnecting requires fresh consent.
        sourceFactory = makeSource.takeUnless { youtube }
        val source = makeSource()
        synchronized(lifecycle) {
            // Kurulum sürerken durdurulduysa (onDestroy çalıştı) açılan bağlantı başlatılmaz.
            if (destroyed) {
                source.dispose()
                releaseParts()
                return
            }
            session = source
            (source as? YoutubeFrameSource)?.setJarvisVisible(youtubeUiVisible)
            Backend.breadcrumb(when {
                youtube -> "çeviri: YouTube ekran paylaşımı açılıyor"
                xboxConsole != null -> "çeviri: Xbox oturumu açılıyor"
                else -> "çeviri: PS5 oturumu açılıyor"
            })
            source.start()
        }
        if (!youtube) markReconnectStart()
        background.scheduleWithFixedDelay({
            // Kare sayacıyla "oyunun kendi altyazısını açın" ipucu da güncellenir (SubtitleOffTip; GitHub #503, #566).
            session?.let { source -> LiveState.update {
                if (youtube) it.copy(framesReceived = source.framesReceived,
                    youtubeOcrSubmitted = youtubeOcrSubmitted.get(), youtubeOcrRead = youtubeOcrRead.get())
                else it.withFrames(source.framesReceived, System.currentTimeMillis())
            } }
        }, 2, 2, TimeUnit.SECONDS)
        background.scheduleWithFixedDelay({ writeHealth(); writeMemoryBreakdown() }, SessionHealth.INTERVAL_MS, SessionHealth.INTERVAL_MS, TimeUnit.MILLISECONDS)
        // Bellek hızla artarsa on dakikayı beklemeden ara satır (#1488, #1490, #1492; iPhone ile aynı).
        healthMemoryMb = android.os.Debug.getPss() / 1024
        background.scheduleWithFixedDelay({ writeMemoryRise() }, SessionHealth.RISE_INTERVAL_MS, SessionHealth.RISE_INTERVAL_MS,
            TimeUnit.MILLISECONDS)
        watchThermal()
    }

    /**
     * Telefon ısınınca okuma seyrekleşir ([ReadPace]); her ısı değişimi arka plan süresiyle günlüğe yazılır (X: "telefon
     * ısınıyor, kasıyor"; iPhone ile aynı satır). Android 10 öncesinde ısı bilinmez, okuma saniyede 5'te kalır.
     */
    private fun watchThermal() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || thermalListener != null) return
        val power = getSystemService(PowerManager::class.java) ?: return
        val listener = PowerManager.OnThermalStatusChangedListener { status ->
            thermal = SessionHealth.thermalLevel(status)
            writeThermal()
        }
        thermalListener = listener
        // Eklenince şimdiki durum da hemen bildirilir.
        runCatching { power.addThermalStatusListener(mainExecutor, listener) }
    }

    /** Isı basamağı değiştiyse (ya da [force]) tanı satırı: ısı, okuma sıklığı, arka planda geçen süre, oturum süresi. */
    private fun writeThermal(force: Boolean = false) {
        if (startedAt <= 0 || destroyed) return
        val level = thermal
        if (!force && level == loggedThermal) return
        loggedThermal = level
        val now = System.currentTimeMillis()
        val line = com.couchsubs.mobile.core.ReadPace.thermalLine(level,
            backgroundSince.takeIf { it > 0 }?.let { (now - it) / 1000 }, (now - startedAt) / 60_000)
        Log.i(TAG, "ısı: $line")
        Backend.breadcrumb("ısı: $line")
    }

    // --- Uzun oturum tanısı ---

    /** Son ara bellek satırındaki bellek (MB; [writeMemoryRise]). */
    @Volatile private var healthMemoryMb = 0L

    private fun writeMemoryRise() {
        if (startedAt <= 0 || destroyed) return
        try {
            val memory = android.os.Debug.getPss() / 1024
            val line = SessionHealth.riseLine(memory, healthMemoryMb) ?: return
            healthMemoryMb = memory
            Log.i(TAG, "sağlık: $line")
            Backend.breadcrumb("sağlık: $line")
        } catch (error: RuntimeException) {
            Log.w(TAG, "memory rise", error)
        }
    }

    /** Bu oturumda sistemin gönderdiği bellek uyarıları (onTrimMemory/onLowMemory). */
    @Volatile private var memoryWarnings = 0

    /** Bellek koruması (#1488, #1490, #1492, #1494; iPhone ile aynı kural, [MemoryGuard]). */
    private val memoryGuard = com.couchsubs.mobile.core.MemoryGuard()

    /** Ayak izi (Java + yerel yığın) ve sistemin daha verebileceği bellek, MB; saniyede bir, ucuz ölçüm. */
    private fun memoryNow(): Pair<Long, Long?> = try {
        val runtime = Runtime.getRuntime()
        val used = (runtime.totalMemory() - runtime.freeMemory() + android.os.Debug.getNativeHeapAllocatedSize()) / 1_048_576
        val info = android.app.ActivityManager.MemoryInfo()
        getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(info)
        used to (info.availMem - info.threshold).coerceAtLeast(0) / 1_048_576
    } catch (error: RuntimeException) {
        0L to null
    }

    /**
     * Bellek koruması ([MemoryGuard]): ekran kilidinin kayıtlı ekranları bırakılır; günlüğe "bellek koruması: X MB, önbellek
     * boşaltıldı". Gösterilen çeviriler, telefon izi ve oturum kalır.
     */
    private fun trimMemory(memoryMb: Long) {
        regionWatcher?.trimMemory()
        Services.dubberIfCreated?.clearPreloaded()
        val line = com.couchsubs.mobile.core.MemoryGuard.line(memoryMb)
        Log.i(TAG, "sağlık: $line")
        Backend.breadcrumb("sağlık: $line")
    }

    /**
     * Bellek koruması, ikinci kademe (CS-ESXRNP; iPhone `rebuildForMemory` ile aynı): önbellek boşaltma belleği düşürmüyor,
     * sınırın %80'i geçildi. Altyazı hattının hafızaları, ek alan izleyicisi, ekran yazısı bulucusu ve telefon izi bırakılır;
     * altyazı ve ek alan okuyucuları (ML Kit) yenisiyle değiştirilir, eskileri süren okuma bitsin diye 10 sn sonra kapatılır.
     * Gösterilen çeviriler ve PS5/Xbox oturumu kalır.
     */
    private fun rebuildForMemory(beforeMb: Long) {
        val line = "bellek koruması: $beforeMb MB, okuma hattı yeniden kuruluyor"
        Log.i(TAG, "sağlık: $line")
        Backend.breadcrumb("sağlık: $line")
        com.couchsubs.mobile.translation.TranslationLog.write(line)
        trimMemory(beforeMb)
        rapidFrames.clear()
        pipeline?.reset()
        resetGamePhone()
        regionWatcher?.reset()
        resetScreenText()
        val old = listOfNotNull(reader, regionReader)
        if (reader != null) reader = SubtitleReader(settings.sourceLanguage)
        if (regionReader != null) regionReader = SubtitleReader(settings.sourceLanguage)
        if (old.isNotEmpty()) runCatching {
            background.schedule({ old.forEach { runCatching { it.close() } } }, 10, TimeUnit.SECONDS)
        }
    }

    /**
     * Telefon uygulaması uzun oyunda (40-45 dk) kendiliğinden kapanıyordu, iz kalmıyordu. On dakikada bir (ve bellek
     * uyarısında) bellek, ısı ve süre Crashlytics izine yazılır ve saklanır; süreç ölürse sonraki açılışta kapanış
     * nedeniyle birlikte raporlanır (iPhone ile aynı).
     */
    private fun writeHealth(note: String? = null) {
        if (startedAt <= 0 || destroyed) return
        try {
            val memory = android.app.ActivityManager.MemoryInfo()
            getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(memory)
            val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                SessionHealth.thermalLevel(getSystemService(PowerManager::class.java).currentThermalStatus) else 0
            val runtime = Runtime.getRuntime()
            val line = SessionHealth.line((System.currentTimeMillis() - startedAt) / 60_000, android.os.Debug.getPss() / 1024,
                memory.availMem / 1_048_576, memoryWarnings, thermal) +
                "; java ${(runtime.totalMemory() - runtime.freeMemory()) / 1_048_576}/${runtime.maxMemory() / 1_048_576} MB" +
                "; yerel ${android.os.Debug.getNativeHeapAllocatedSize() / 1_048_576} MB"
            val text = note?.let { "$it; $line" } ?: line
            Backend.breadcrumb("sağlık: $text")
            settings.lastHealth = text
        } catch (error: RuntimeException) {
            Log.w(TAG, "health", error)
        }
    }

    /**
     * Sağlık satırının yanında bellek dökümü (CS-U6WG2E; iPhone ve Mac ile aynı "bellek dökümü:" ön eki): PSS'in java, yerel,
     * grafik, kod parçaları kalıcı ceviri.log'a. Debug.getMemoryInfo smaps okur (birkaç on ms); arka plan işinde, on dakikada
     * bir. Davranış değişmez.
     */
    private fun writeMemoryBreakdown() {
        if (startedAt <= 0 || destroyed) return
        try {
            val info = android.os.Debug.MemoryInfo()
            android.os.Debug.getMemoryInfo(info)
            // Uygulamanın kendi hafızaları ve ML Kit okumaları (CS-ESXRNP; iPhone ile aynı adlar).
            val counts = (pipeline?.memoryCounts ?: emptyList()) + (regionWatcher?.memoryCounts ?: emptyList()) +
                listOf("ekran yazısı adayı" to detector.trackedCount) +
                listOfNotNull(server?.let { "TV ek alanı" to it.liveRegionCount })
            com.couchsubs.mobile.translation.TranslationLog.write(
                SessionHealth.breakdownLine(info.memoryStats, SubtitleReader.Reads.snapshot(), counts))
        } catch (error: RuntimeException) {
            Log.w(TAG, "memory breakdown", error)
        }
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Ön plan hizmeti için RUNNING_LOW ve üstü: sistemin belleği azalıyor (arka plan uygulamaları kapatılıyor).
        if (level >= TRIM_MEMORY_RUNNING_LOW && level < TRIM_MEMORY_UI_HIDDEN || level >= TRIM_MEMORY_COMPLETE) {
            memoryWarnings++
            // Hizmet kapanırken zamanlayıcı durmuş olabilir.
            runCatching { background.execute { writeHealth("Android bellek uyarısı ($level)") } }
            if (memoryGuard.warned(System.currentTimeMillis())) trimMemory(memoryNow().first)
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        memoryWarnings++
        runCatching { background.execute { writeHealth("Android bellek az") } }
        if (memoryGuard.warned(System.currentTimeMillis())) trimMemory(memoryNow().first)
    }

    // --- Ekranı çevir ---

    /** Düğmeye basıldı: sıradaki PS5 karesi tam okunsun. */
    private val screenRequested = AtomicBoolean(false)
    private val screenWork = Executors.newSingleThreadExecutor { Thread(it, "CouchSubs screen").apply { isDaemon = true } }
    private val screenExpiry = Executors.newSingleThreadScheduledExecutor { Thread(it, "CouchSubs screen expiry").apply { isDaemon = true } }
    /** Her istek ve kaldırma bir üst numara alır; eski işin sonuçları yok sayılır. */
    private val screenGeneration = java.util.concurrent.atomic.AtomicInteger()
    @Volatile private var screenTask: java.util.concurrent.Future<*>? = null
    @Volatile private var screenReader: SubtitleReader? = null

    /**
     * Çeviri sürerken ya da sonuçlar ekrandayken basmak ("Çevirileri kaldır") çeviriyi hemen kapatır: kare yeniden
     * okunmaz, önbellekten yeniden çizilmez (iPhone ile aynı). Önceden sonuçlar ekrandayken basınca kare yine okunuyor,
     * oyunda yazılar biraz değişince ekran baştan çevriliyordu: "kapat"a basınca kapanmıyor, yazılar üst üste
     * biniyordu (#1182). Telefonda başka sohbete geçince kart kendiliğinden yenilenir ([followTick]).
     */
    private fun toggleScreen() {
        val server = server ?: return
        if (LiveState.status.value.screenState != LiveStatus.ScreenState.IDLE) {
            com.couchsubs.mobile.translation.TranslationLog.write(com.couchsubs.mobile.core.ScreenTranslateLog.REMOVED)
            hideScreen()
            return
        }
        if (!streaming) {
            server.sendSubtitle(getString(ConsoleText.screenNoPicture(Services.settings.xbox)), 4000)
            return
        }
        // Tanı (CS-K8SY6V): düğmeye basılınca ve bitince kalıcı ceviri.log'a satır (Mac/iPhone/Windows ile aynı).
        screenStartedAt = com.couchsubs.mobile.core.monotonicClock()
        com.couchsubs.mobile.translation.TranslationLog.write(com.couchsubs.mobile.core.ScreenTranslateLog.STARTED)
        // Düğmeye basıldı: süren telefon izlemesi bırakılır; yeni çeviri telefonu yeniden izlemeye başlar.
        screenFollow = null
        screenRefreshRequested.set(false)
        // Yeni kuşak: önceki sonuçların süresi dolup yeni okumayı kesmez.
        screenGeneration.incrementAndGet()
        LiveState.update { it.copy(screenState = LiveStatus.ScreenState.WORKING) }
        server.sendStyle(settings.style)
        server.sendSubtitle(getString(R.string.screen_translating), 2500)
        screenRequested.set(true)
    }

    /** "Ekranı çevir" düğmesine basıldığı an (monotonicClock); bitiş satırındaki süre buna göre. */
    @Volatile private var screenStartedAt = 0L

    /** "Ekranı çevir" bitti ya da hata verdi: süreyle günlük satırı (izlemenin yenilemesi yazılmaz). */
    private fun logScreen(line: (Long) -> String) {
        val elapsed = com.couchsubs.mobile.core.monotonicClock() - screenStartedAt
        com.couchsubs.mobile.translation.TranslationLog.write(line(elapsed))
    }

    /** Ekrandaki son sonuçlar ve kalkacakları an (ms): telefon kartı izlenirken süre bunlarla uzatılır. */
    @Volatile private var screenShown: List<ScreenTranslation.Item> = emptyList()
    @Volatile private var screenShownUntil = 0L
    /** Telefon kartı ekrandayken sohbeti izleyen yoklama ([ScreenPhoneFollow]); kart yoksa null. */
    @Volatile private var screenFollow: ScreenPhoneFollow? = null
    @Volatile private var lastFollowCheck = 0L
    private val followBusy = AtomicBoolean(false)
    /** İzleme telefonun değişip durulduğunu gördü: sıradaki kare sessizce yeniden çevrilsin. */
    private val screenRefreshRequested = AtomicBoolean(false)
    /** "Ekranı çevir" çevirilerinin hafızası (telefon mesajları sohbet başlığıyla); dil ya da motor değişince yenilenir. */
    @Volatile private var screenMemory = PhoneChatMemory()
    @Volatile private var screenMemoryKey = ""

    /** Sonuçlar gönderildi: kalkacakları an ve süre dolunca (bu kuşakta uzatılmadıysa) kaldırılmaları. */
    private fun scheduleScreenExpiry(items: List<ScreenTranslation.Item>, milliseconds: Int, generation: Int) {
        screenShown = items
        screenShownUntil = System.currentTimeMillis() + milliseconds
        screenExpiry.schedule({
            if (screenGeneration.get() == generation && System.currentTimeMillis() >= screenShownUntil - 100) hideScreen()
        }, milliseconds.toLong(), TimeUnit.MILLISECONDS)
    }

    /**
     * Telefon kartı ekrandayken her [ScreenPhoneFollow.INTERVAL_MS]'de bir telefon yoklanır (Mac/iPhone ve Windows ile
     * aynı): sohbet değişip durulunca ekran sessizce yeniden çevrilir (hafızadaki mesajlar hemen gelir), telefon aynıyken kartın süresi
     * uzar, telefon kapanınca kart kalkar. Önceden kart tek karenin çevirisiydi: başka sohbete geçince eskisi kalıyor,
     * süresi dolunca kayboluyordu.
     */
    private fun followTick(frame: com.couchsubs.mobile.remoteplay.VideoFrame, now: Long) {
        val follow = screenFollow ?: return
        if (now - lastFollowCheck < ScreenPhoneFollow.INTERVAL_MS) return
        if (LiveState.status.value.screenState != LiveStatus.ScreenState.SHOWN || screenRequested.get()) return
        if (!followBusy.compareAndSet(false, true)) return
        lastFollowCheck = now
        val pixels = SubtitleReader.copyRegion(frame, CropRegion(0.0, 1.0, 0.0, 1.0))
        if (pixels == null) {
            followBusy.set(false)
            return
        }
        val generation = screenGeneration.get()
        try {
            screenWork.execute {
                try {
                    val look = ScreenPhoneFollow.look(CopiedPhoneImage(pixels.width, pixels.height, pixels))
                    if (screenFollow === follow && screenGeneration.get() == generation) {
                        when (follow.step(look?.first, look?.second)) {
                            ScreenPhoneFollow.Step.WAIT -> Unit
                            ScreenPhoneFollow.Step.KEEP -> keepScreen(generation)
                            ScreenPhoneFollow.Step.REFRESH -> screenRefreshRequested.set(true)
                            ScreenPhoneFollow.Step.STOP -> hideScreen()
                            ScreenPhoneFollow.Step.HIDE -> hidePhoneBubbles(generation)
                        }
                    }
                } catch (error: Exception) {
                    Log.w(TAG, "screen follow", error)
                } finally {
                    followBusy.set(false)
                }
            }
        } catch (error: java.util.concurrent.RejectedExecutionException) {
            followBusy.set(false)
        }
    }

    /**
     * Telefonun ekranı değişti (sohbet kaydı/değişti): balonların üstündeki çeviriler hemen kalkar, telefon dışındaki
     * çeviriler kalır; ekran durulunca yeniden çevrilir (Mac ile aynı).
     */
    private fun hidePhoneBubbles(generation: Int) {
        val items = screenShown
        val kept = items.filter { !it.bubble }
        if (kept.size == items.size) return
        screenShown = kept
        if (kept.isEmpty()) {
            server?.clearScreen()
            return
        }
        val milliseconds = ScreenTranslation.displayMilliseconds(kept)
        server?.sendScreen(kept, milliseconds)
        scheduleScreenExpiry(kept, milliseconds, generation)
    }

    /** Telefon kartı izlenirken telefon aynı: sonuçlar süresi dolmak üzereyse yeniden gönderilip uzatılır. */
    private fun keepScreen(generation: Int) {
        val items = screenShown
        if (items.isEmpty() || screenShownUntil - System.currentTimeMillis() >= 5000) return
        val milliseconds = ScreenTranslation.displayMilliseconds(items)
        server?.sendScreen(items, milliseconds)
        scheduleScreenExpiry(items, milliseconds, generation)
    }

    /** Ekran bu kareyle çevrildi: karede telefon varsa kart ekrandayken telefon izlenir ([followTick]). */
    private fun followPhone(pixels: com.couchsubs.mobile.ocr.RegionPixels, generation: Int) {
        if (screenGeneration.get() != generation) return
        val look = ScreenPhoneFollow.look(CopiedPhoneImage(pixels.width, pixels.height, pixels))
        if (look == null) {
            screenFollow = null
            return
        }
        // Çeviriler balonların üstündeyken (kartsız) sohbet durulmadan değişmeyi sürdürürse kalkar (ScreenPhoneFollow.Step.HIDE).
        val follow = screenFollow ?: ScreenPhoneFollow(hidesOnChange = !settings.phoneMessagesPanel)
        follow.settled(look.first, look.second)
        screenFollow = follow
    }

    /**
     * Özgün yazı ekrandan kalktığı için sunucu bütün "Ekranı çevir" çevirilerini kaldırdı ([SubtitleServer.onScreenGone], TV'den
     * de kalktılar): ekran çevirisi biter, düğme yeniden "Ekranı çevir" olur. Önceden düğme "Çevirileri kaldır"da kalıyor,
     * yeni ekranı çevirmek için iki kez basmak gerekiyordu (CS-K8SY6V; Mac/iPhone/Windows aynı).
     */
    private fun screenTextLeft() {
        if (LiveState.status.value.screenState != LiveStatus.ScreenState.SHOWN || screenTask?.isDone == false) return
        com.couchsubs.mobile.translation.TranslationLog.write(com.couchsubs.mobile.core.ScreenTranslateLog.TEXT_LEFT)
        hideScreen(clearsServer = false)
    }

    /** Çeviriyi durdurur, sonuçları telefondan ve TV'den kaldırır. [clearsServer]: false ise sunucu çevirileri zaten kaldırdı. */
    private fun hideScreen(clearsServer: Boolean = true) {
        screenGeneration.incrementAndGet()
        screenRequested.set(false)
        screenRefreshRequested.set(false)
        screenFollow = null
        screenShown = emptyList()
        screenShownUntil = 0L
        screenTask?.cancel(true)
        screenTask = null
        if (clearsServer) {
            server?.clearScreen()
            server?.clear()
        }
        LiveState.update { it.copy(screen = emptyList(), screenState = LiveStatus.ScreenState.IDLE) }
    }

    /**
     * Sıradaki kare geldi: bütün kare kopyalanır, okuma ve çeviri kendi iş parçacığında sürer. [refresh]: telefon
     * izlemesinin yenilemesi (düğmeye basılmadı): "çevriliyor" yazısı çıkmaz, aynı sonuçlar yeniden gönderilmez, hata
     * olursa eski kart kalır.
     */
    private fun startScreen(frame: com.couchsubs.mobile.remoteplay.VideoFrame, refresh: Boolean = false) {
        val pixels = SubtitleReader.copyRegion(frame, CropRegion(0.0, 1.0, 0.0, 1.0))
        val generation = screenGeneration.get()
        if (pixels == null) {
            if (!refresh) {
                logScreen { com.couchsubs.mobile.core.ScreenTranslateLog.failed("kare kopyalanamadı", it) }
                failScreen(generation, getString(ConsoleText.screenNoPicture(Services.settings.xbox)))
            }
            return
        }
        val free = freeTranslator
        val server = server
        if (free == null || server == null) {
            if (!refresh) {
                logScreen { com.couchsubs.mobile.core.ScreenTranslateLog.failed("çevirmen ya da sunucu yok", it) }
                failScreen(generation, getString(R.string.error_translation))
            }
            return
        }
        val memoryKey = "${settings.target}|${settings.engine}|${settings.localAiServer?.engineId}"
        if (memoryKey != screenMemoryKey) {
            screenMemoryKey = memoryKey
            screenMemory = PhoneChatMemory()
        }
        val memory = screenMemory
        screenTask = screenWork.submit(Runnable {
            try {
                val reader = screenReader ?: SubtitleReader(settings.sourceLanguage).also { screenReader = it }
                val read = reader.read(pixels)
                // Altyazı zaten kendi yerinde çevriliyor: ekran çevirisinde ikinci kez çizilmez (bkz. SubtitleEcho).
                val echo = com.couchsubs.mobile.core.SubtitleEcho.shared
                val reading = echo.filter(read, geometry = echo.hasRecent)
                // Yapay zekâda ekranın bütün yazıları tek istekte gider (bkz. AiTranslator.translateAll).
                val translator = legacyTranslator(engineTranslator(free.separate()))
                // Yazıların içindeki kumanda simgeleri okunan kareden kesilir (ButtonIcons). Çeviriler özgün yazının
                // stilinde kendi yerlerine çizilir; GTA 6 telefonunun yazıları yanında mesaj kartında (ScreenPhoneCard).
                val phone = com.couchsubs.mobile.core.ScreenPhoneCard.phone(
                    CopiedPhoneImage(pixels.width, pixels.height, pixels))
                val items = ScreenTranslation.translate(reading, translator, { screenGeneration.get() != generation }, pixels.gray,
                    pixels.color, phone, memory, settings.phoneMessagesPanel,
                    com.couchsubs.mobile.core.ScreenPhoneCard.textScale(settings.style.fontSize)) { shown ->
                    if (screenGeneration.get() != generation) return@translate
                    // İzlemenin yenilemesinde aynı çeviriler yeniden gönderilmez (TV'de kart yeniden çizilmesin).
                    if (refresh && shown == screenShown) return@translate
                    val milliseconds = ScreenTranslation.displayMilliseconds(shown)
                    server.sendScreen(shown, milliseconds)
                    scheduleScreenExpiry(shown, milliseconds, generation)
                }
                if (screenGeneration.get() != generation) return@Runnable
                if (!refresh) logScreen {
                    com.couchsubs.mobile.core.ScreenTranslateLog.done(items.size, it, com.couchsubs.mobile.core.ScreenTranslateLog.ML_KIT)
                }
                if (!refresh) server.clear()
                if (items.isEmpty()) {
                    // Yeni karede yazı yok: önceki ekranın sonuçları da kalkar.
                    if (refresh) hideScreen()
                    LiveState.update { it.copy(screenState = LiveStatus.ScreenState.IDLE) }
                    if (!refresh) server.sendSubtitle(getString(R.string.screen_none), 2500)
                } else {
                    followPhone(pixels, generation)
                }
            } catch (error: InterruptedException) {
                return@Runnable
            } catch (error: Exception) {
                Log.w(TAG, "screen", error)
                if (!refresh) logScreen {
                    com.couchsubs.mobile.core.ScreenTranslateLog.failed("${error.javaClass.simpleName}: ${error.message.orEmpty()}", it)
                }
                // İzlemenin yenilemesi başarısızsa eski kart kalır; aynı görüntü yeniden denenmez.
                if (refresh) followPhone(pixels, generation)
                else failScreen(generation, getString(R.string.screen_failed, getString(R.string.error_translation)))
            }
        })
    }

    private fun failScreen(generation: Int, message: String) {
        if (screenGeneration.get() != generation) return
        LiveState.update { it.copy(screenState = LiveStatus.ScreenState.IDLE) }
        server?.clear()
        server?.sendSubtitle(message, 6000)
    }

    private fun read(pixels: RegionPixels, area: CropRegion, capturedAt: Long,
                     phone: com.couchsubs.mobile.core.ScreenPhoneCard.Handset?, unconfirmed: Boolean,
                     cards: com.couchsubs.mobile.core.GrayFrame?, captureEpoch: Int, frameGeneration: Int, readyEpoch: Long,
                     trace: com.couchsubs.mobile.core.ReadyFrameProbe?) {
        val workAt = com.couchsubs.mobile.core.monotonicClock()
        try {
            // Bölge değişmediyse (aynı altyazı duruyor) yeniden okunmaz; son okuma hattı yine besler (kararlılık ve
            // silme saate bağlıdır, Windows'taki ReadScheduler gibi). Aynı okuma en çok 20 kare (hızlı okumada 2) kullanılır.
            val current = pipeline ?: return
            // Bekleme ayarları çeviri sürerken de değişebilir (Ayarlar'daki kaydırıcılar); her karede güncel değer uygulanır.
            current.applyWaits(settings.misreadWaitMs, settings.partialWaitMs)
            val packMode = readyMode()
            val guarded = !packMode && settings.dubbingEnabled && settings.nativeTurkishDubbing && settings.extraDubbingOcrVerification && !demo
            val maxReuse = if (settings.fastSubtitleDetection || guarded) FAST_MAX_REUSE else DEFAULT_MAX_REUSE
            if (!guarded) dubbingReadGuard.reset()
            val started = com.couchsubs.mobile.core.monotonicClock()
            val smartRequested = packMode || settings.dubbingEnabled && settings.professionalDubbing && settings.smartSubtitleOcr && !demo
            val smart = smartRequested && !guarded && !detector.menu && !unconfirmed && phone == null && cards == null
            val epochChanged = youtube && lastYoutubeReadEpoch != captureEpoch
            if (epochChanged) dubbingReadGuard.reset()
            if (youtube) lastYoutubeReadEpoch = captureEpoch
            val modeChanged = lastSmartOcr != smartRequested || epochChanged
            lastSmartOcr = smartRequested
            if (modeChanged || !smart) inkReuse.reset()
            val activeReader = reader ?: return
            val key = listOf(activeReader, area, pixels.left, pixels.top, pixels.width, pixels.height, settings.sourceLanguage)
            val mask = if (smart) com.couchsubs.mobile.core.SubtitleFrameIdentity.of(pixels.nv21, pixels.width, pixels.height) else null
            // Recall-first mode must never fall back to the coarse signature on uncertain frames.
            val reused = if (smartRequested) smart && inkReuse.canReuse(key, mask, started)
                else !modeChanged && pixels.signature == lastSignature && reusedReads < maxReuse &&
                    (!guarded || !dubbingReadGuard.needsFreshRead)
            reusedReads = if (reused) reusedReads + 1 else 0
            if (!reused) readStartedAt = started
            val ocrStarted = com.couchsubs.mobile.core.monotonicClock()
            trace?.stage("ocr_prepare", ocrStarted - workAt)
            val result = if (reused) lastReading else {
                if (youtube) youtubeOcrRead.incrementAndGet()
                activeReader.read(pixels, trace?.let { it::stage })
            }
            val freshOcrMs = if (reused) null else (com.couchsubs.mobile.core.monotonicClock() - ocrStarted).toInt()
            val ocrMs = freshOcrMs ?: lastOcrMs
            if (packMode || settings.dubbingEnabled && settings.professionalDubbing) {
                val timing = Services.dubber.latency
                timing.add("ROI yakalama", pixels.captureNanos)
                if (freshOcrMs != null) {
                    timing.add("ilk kareden OCR başlangıcına", (ocrStarted - capturedAt).coerceAtLeast(0) * 1_000_000)
                    timing.add("OCR başlangıcı → bitişi", freshOcrMs * 1_000_000L)
                }
                timing.report(started)?.let {
                    Log.i(TAG, it)
                    com.couchsubs.mobile.translation.TranslationLog.note(it)
                }
            }
            if (smartRequested) {
                Services.dubber.liveStats.smartOcr(reused)
                if (smart && !reused) inkReuse.recordFresh(key, mask,
                    com.couchsubs.mobile.core.SubtitleInkReuse.confidentText(result), started)
            }
            lastSignature = pixels.signature
            lastReading = result
            lastOcrMs = ocrMs
            if (!reused && result.lines.isNotEmpty() && settings.dubbingEnabled && settings.professionalDubbing) {
                Services.dubber.liveStats.frame()
            }
            val beforeDispatch = com.couchsubs.mobile.core.monotonicClock()
            val routedToPack = synchronized(youtubeDispatch) {
                trace?.stage("dispatch_wait", com.couchsubs.mobile.core.monotonicClock() - beforeDispatch)
                val active = syncReadySelection()
                if (destroyed || frameGeneration != sourceGeneration || readyEpoch != readyPlayback.session.epoch ||
                    (youtube && (youtubePaused || youtubeUiVisible || captureEpoch != youtubeEpoch))) return
                if (active && freshOcrMs != null) {
                    readyDiagnostics.count("ocr_attempt")
                    if (result.lines.isNotEmpty()) readyDiagnostics.count("ocr_nonempty")
                    readyDiagnostics.record("ocr", freshOcrMs.toLong())
                }
                if (youtube && !reused && !detector.menu && !unconfirmed && phone == null && cards == null)
                    youtubeSubtitles.observeSource(result, capturedAt)
                if (youtube && !reused) LiveState.update { it.copy(youtubeReadyOcr =
                    result.lines.joinToString(" / ") { line -> line.text }.take(240)) }
                val filterAt = com.couchsubs.mobile.core.monotonicClock()
                if (youtube && !admitsYoutubeSubtitles(result, capturedAt)) {
                    trace?.stage("caption_filter", com.couchsubs.mobile.core.monotonicClock() - filterAt)
                    return
                }
                if (active && settings.sourceLanguage == "en") {
                    if (detector.menu || unconfirmed || phone != null || cards != null) {
                        resetReadyPlayback(keepVisible = true)
                    } else {
                        val reading = if (youtube) youtubeSubtitles.filter(result, area.box, maxLines = 4,
                            knownLocalCue = readyPlayback.session::matchesYoutube)
                        else result.subtitleBlock(area.box, rapidDialogue = readyPlayback.session::matches)
                        if (!reused && result.lines.isNotEmpty() && reading.lines.isEmpty())
                            readyDiagnostics.count("region_filtered")
                        if (youtube && !reused && result.lines.isNotEmpty() && reading.lines.isEmpty())
                            LiveState.update { it.copy(youtubeReadyFiltered = it.youtubeReadyFiltered + 1) }
                        trace?.stage("caption_filter", com.couchsubs.mobile.core.monotonicClock() - filterAt)
                        val filtered = result.lines.isNotEmpty() && reading.lines.isEmpty()
                        if (filtered && com.couchsubs.mobile.core.Alpha20.distinguishEmpty) {
                            readyPlayback.session.unknown()
                            com.couchsubs.mobile.core.DubEvents.log("filter_reject", frame = trace?.id ?: 0)
                        } else {
                            readyPlayback.session.observe(reading, capturedAt, fresh = !reused, youtube = youtube, trace = trace)
                        }
                    }
                }
                if (!active) trace?.stage("live_player_filter",
                    com.couchsubs.mobile.core.monotonicClock() - filterAt)
                active
            }
            if (routedToPack) return
            // Native interaction prompts intentionally bypass the dialogue-only HUD filter, but only on
            // explicit opt-in, within the selected OCR region, and never when dialogue or a menu is present.
            val liveFilterAt = System.nanoTime()
            val promptsOn = !youtube && settings.nativeTurkishDubbing && settings.nativePromptDubbing && settings.dubbingEnabled
            val dialogueReading = if (settings.nativeTurkishDubbing && settings.dubbingEnabled) com.couchsubs.mobile.core.Reading(result.lines.filterNot {
                val hud = com.couchsubs.mobile.core.LiveDubbingPolicy.isHud(it.text)
                if (hud && !reused && settings.professionalDubbing) Services.dubber.liveStats.hud(1)
                hud || com.couchsubs.mobile.core.NativePromptTracker.command(it.text) != null
            }) else result
            // Never count a reused OCR result as another independent confirmation.
            // Hold a suspect frame, rather than publishing an empty subtitle or a paid garbled line.
            if (guarded && !dubbingReadGuard.accept(dialogueReading, started, reused)) return
            if (promptsOn && !reused) {
                val command = nativePrompts.observe(result.lines.map { it.text }, started,
                    blocked = detector.menu || unconfirmed || dialogueReading.lines.any { row -> row.text.any { it.isLetter() } })
                if (command != null) Services.dubber.speak(
                    listOf(com.couchsubs.mobile.core.SpokenLine(command, command)), settings.dubbingCast, settings.dubbingOutput)
            } else if (!promptsOn) nativePrompts.reset()
            fun process(reading: com.couchsubs.mobile.core.Reading) {
                trace?.stage("live_filter", (System.nanoTime() - liveFilterAt) / 1_000_000)
                current.process(reading, area.box,
                com.couchsubs.mobile.core.RegionSignature.of(pixels.nv21, pixels.width, pixels.height),
                capturedAt, ocrMs, phone, reused = reused,
                rapidDialogue = settings.dubbingEnabled && settings.professionalDubbing &&
                    settings.rapidDialogueCapture && !demo && !detector.menu && !unconfirmed && phone == null && cards == null,
                darkInk = com.couchsubs.mobile.core.InkTone.sampler(pixels.gray),
                packageLook = com.couchsubs.mobile.core.PackageText.sampler(pixels.gray, pixels.color), unconfirmed = unconfirmed,
                noticeCard = cards?.let { com.couchsubs.mobile.core.NoticeCard.sampler(it) })
            }
            if (youtube) synchronized(youtubeDispatch) {
                if (!destroyed && !youtubePaused && !youtubeUiVisible && captureEpoch == youtubeEpoch) {
                    val filtered = youtubeSubtitles.filter(dialogueReading, area.box)
                    if (!com.couchsubs.mobile.core.Alpha20.distinguishEmpty ||
                        result.lines.isEmpty() || filtered.lines.isNotEmpty()) process(filtered)
                }
            } else if (!com.couchsubs.mobile.core.Alpha20.distinguishEmpty ||
                result.lines.isEmpty() || dialogueReading.lines.isNotEmpty()) process(dialogueReading)
        } catch (error: java.util.concurrent.TimeoutException) {
            trace?.stage("ocr_timeout_elapsed", com.couchsubs.mobile.core.monotonicClock() - workAt)
            if (trace != null) readyDiagnostics.count("ocr_timeout")
            inkReuse.reset()
            reusedReads = DEFAULT_MAX_REUSE
            pipeline?.noteReadFailure(error)
            // Okuma süresinde bitmedi: takılan tanıyıcı bırakılır, sonraki kare yenisiyle okunur (yoksa yeni okuma da
            // aynı tanıyıcının arkasında beklerdi; #679).
            Log.w(TAG, "OCR: okuma süresinde bitmedi; okuyucu yeniden kuruldu", error)
            val stuck = reader
            if (stuck != null && pipeline != null) {
                reader = SubtitleReader(settings.sourceLanguage)
                runCatching { stuck.close() }
            }
        } catch (error: Exception) {
            if (trace != null) readyDiagnostics.count("ocr_error")
            inkReuse.reset()
            reusedReads = DEFAULT_MAX_REUSE
            Log.w(TAG, "OCR", error)
            pipeline?.noteReadFailure(error)
        } finally {
            pixels.release()
            readStartedAt = 0L
            if (trace != null) readyWorkerFinishedAt = com.couchsubs.mobile.core.monotonicClock()
            reading.set(false)
        }
    }

    /** Çevrimiçi motor seçilip anahtarı girildiyse o, hatada yerel motor; yoksa null. */
    /** Seçili motor; deneme modunda motor çeviremezse örnek satırların hazır çevirisi ([DemoTranslator]). */
    private fun legacyTranslator(delegate: TextTranslator) = object : TextTranslator by delegate {
        override fun translate(text: String): String {
            check(!readyMode())
            return delegate.translate(text)
        }

        override fun translateAll(texts: List<String>): List<String> {
            check(!readyMode())
            return delegate.translateAll(texts)
        }
    }

    private fun engineTranslator(free: TextTranslator): TextTranslator {
        val engine = settings.engine
        val online = onlineTranslator(free)
        val routed = object : TextTranslator {
            private fun current(): TextTranslator = if (settings.engine == engine &&
                (engine == EngineChoice.LOCAL || settings.paidTranslationEnabled)) online ?: free else free

            override fun translate(text: String): String =
                if (settings.nativeTurkishDubbing) text else {
                    val start = System.nanoTime()
                    try { current().translate(text) } finally {
                        com.couchsubs.mobile.core.DubEvents.log("translation", ms = (System.nanoTime() - start) / 1_000_000)
                    }
                }

            override fun translateAll(texts: List<String>): List<String> =
                if (settings.nativeTurkishDubbing) texts else current().translateAll(texts)

            override val translatesTogether: Boolean get() = !settings.nativeTurkishDubbing && current().translatesTogether
            override fun cachedTranslation(text: String): String? =
                if (settings.nativeTurkishDubbing) text else current().cachedTranslation(text)

            override fun noteSpeaker(name: String) { if (!settings.nativeTurkishDubbing) current().noteSpeaker(name) }
        }
        return if (demo) DemoTranslator(routed) else routed
    }

    private fun onlineTranslator(free: TextTranslator): TextTranslator? =
        onlineEngine(free)?.also { online ->
            // Motor çeviremeyince nedeni ana ekranda söylenir, düzelince kalkar (GitHub #1322; Mac/iPhone/Windows ile aynı).
            online.onFailureChanged = { state ->
                if (state != null) "çevrimiçi motor çeviremedi: ${settings.engine} $state; yedek: ücretsiz çeviri".let { line ->
                    Log.i(TAG, line)
                    com.couchsubs.mobile.translation.TranslationLog.write(line)
                }
                LiveState.update { it.copy(onlineIssue = state) }
            }
        }

    private fun onlineEngine(free: TextTranslator): com.couchsubs.mobile.translation.SentenceTranslator<*>? {
        // Çevrimiçi motorlar yalnız İngilizce oyunları çevirir; diğer oyun dilleri ücretsiz çeviriyle (Mac/iPhone ile aynı).
        if (settings.sourceLanguage != "en") return null
        val engine = settings.engine
        if (engine == EngineChoice.LOCAL) {
            // Yerel model: anahtar isteğe bağlıdır; adres ya da model geçersizse ücretsiz çeviri kullanılır.
            val server = settings.localAiServer ?: return null
            val model = AiModel(server.model, server.model)
            return AiTranslator(AiProvider.LOCAL, settings.apiKey(engine).orEmpty(), model, free, cache = cache(server.engineId),
                playedGame = { PlayedGame.sense.current?.name }, instruction = { Services.dubber.dialogueInstruction(settings.aiInstruction) }, server = server,
                glossary = glossaryInUse)
        }
        val key = settings.apiKey(engine)?.takeIf { it.isNotBlank() } ?: return null
        val guardedHttp = com.couchsubs.mobile.translation.Http { method, url, headers, body, timeout ->
            if (settings.nativeTurkishDubbing || !settings.paidTranslationEnabled || settings.engine != engine) {
                throw java.io.InterruptedIOException("Cloud translation disabled")
            }
            com.couchsubs.mobile.translation.Http.Default.send(method, url, headers, body, timeout)
        }
        return when (engine) {
            EngineChoice.FREE -> null
            EngineChoice.DEEPL -> DeepLTranslator(key, free, http = guardedHttp, cache = cache(DeepLTranslator.ENGINE_ID), glossary = glossaryInUse,
                playedGame = { packs?.scopeTitle })
            else -> {
                val provider = when (engine) {
                    EngineChoice.GEMINI -> AiProvider.GEMINI
                    EngineChoice.OPENAI -> AiProvider.OPENAI
                    EngineChoice.DEEPSEEK -> AiProvider.DEEPSEEK
                    else -> AiProvider.CLAUDE
                }
                // Seçilen model (Ayarlar); dakikalık hakkı da modelin kendi sınırıdır (RequestBudget.shared).
                val model = AiModel.selected(aiModels()[provider.id].orEmpty(), settings.aiModel(provider)) ?: return null
                AiTranslator(provider, key, model, free, http = guardedHttp, cache = cache(AiTranslator.engineId(provider, model)),
                    // Kararlı oyun (GameSense.current), son eşleşen paket değil: tek satır adı başka oyuna geçirmez (#27).
                    playedGame = { PlayedGame.sense.current?.name }, instruction = { Services.dubber.dialogueInstruction(settings.aiInstruction) },
                    paidTier = provider == AiProvider.GEMINI && settings.geminiPaidTier,
                    // Altyazı, ek alan ve ekran çevirmenleri kota beklemesini paylaşır (CS-5KWE5M).
                    quotaHold = com.couchsubs.mobile.translation.QuotaHold.shared(provider, key),
                    // Tam satır karşılıkları ücretsiz çeviri ve DeepL ile aynı (#1713).
                    glossary = glossaryInUse)
            }
        }
    }

    private fun aiModels(): Map<String, List<AiModel>> = AiModel.load(this)

    /** Motorun kalıcı önbelleği: files/Translations/v1-<motor>-en-tr.jsonl (iPhone'daki Translations klasörüyle aynı biçim). */
    private fun cache(engine: String) = TranslationCache.shared(File(filesDir, "Translations"), engine)

    @Volatile private var glossaryInUse = Glossary.Empty

    /** Xbox hatasının ekrandaki anlatımı. */
    private fun describeXbox(kind: XboxError): String = getString(when (kind) {
        XboxError.SIGN_IN_REQUIRED, XboxError.CODE_EXPIRED, XboxError.SIGN_IN_DECLINED -> R.string.xbox_error_sign_in
        XboxError.NO_XBOX_ACCOUNT -> R.string.xbox_error_no_account
        XboxError.CONSOLE_UNAVAILABLE -> R.string.xbox_error_console
        XboxError.BUSY -> R.string.xbox_error_busy
        XboxError.TIMEOUT -> R.string.xbox_error_timeout
        XboxError.NETWORK -> R.string.xbox_error_network
        XboxError.SERVICE -> R.string.xbox_error_service
        XboxError.NO_PICTURE -> R.string.xbox_error_no_picture
        XboxError.NO_FIRST_FRAME -> R.string.xbox_error_no_first_frame
        XboxError.SERVER_CLOSED -> R.string.xbox_error_server_closed
    })

    /** Oturumun PlayStation'ı (PS5 ya da PS4): durum metinleri ve TV notu onun adıyla yazılır (#1648). */
    @Volatile private var psKind = ConsoleKind.PS5

    private fun describe(state: SessionState): String = when {
        // Xbox oturumu nedeni kullanıcının dilinde verir.
        state is SessionState.Disconnected && state.kind == DisconnectKind.OTHER && settings.xbox && state.detail != null -> state.detail
        // Xbox seçiliyken "PS5'e bağlanılıyor…" yazıyordu (#1648); bağlantı Xbox'a kuruluyor.
        settings.xbox && state == SessionState.Connecting -> getString(ConsoleText.connecting(xbox = true))
        settings.xbox -> describePs(state)
        else -> psKind.named(describePs(state))
    }

    /**
     * "Bağlanıyor…"un başladığı an (ms; bağlanmıyorsa 0). 30 sn geçince durum satırında nedeni söylenir
     * ([ConnectingHint]; Mac, iPhone ve Windows ile aynı); metin saniyede bir [connectingTick] ile yenilenir.
     */
    @Volatile private var connectingSince = 0L
    private val connectingHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val connectingTick = object : Runnable {
        override fun run() {
            if (connectingSince == 0L) return
            val phase = describe(SessionState.Connecting)
            LiveState.update { if (it.streaming || it.phase == phase) it else it.copy(phase = phase) }
            connectingHandler.postDelayed(this, 1000)
        }
    }

    private fun connectingChanged(state: SessionState) {
        val connecting = state == SessionState.Connecting && !settings.xbox && !demo
        if (!connecting) {
            connectingSince = 0L
            connectingHandler.removeCallbacks(connectingTick)
        } else if (connectingSince == 0L) {
            connectingSince = System.currentTimeMillis()
            connectingHandler.postDelayed(connectingTick, 1000)
        }
    }

    private fun connectingText(): String {
        val base = getString(ConsoleText.connecting(xbox = false))
        val since = connectingSince
        if (since == 0L) return base
        val reason = ConnectingHint.reason(System.currentTimeMillis() - since, session?.connectStep) ?: return base
        return base + "\n" + getString(when (reason) {
            ConnectStep.WAKING -> R.string.connecting_hint_waking
            ConnectStep.OPENING -> R.string.connecting_hint_opening
            ConnectStep.NO_ANSWER -> R.string.connecting_hint_no_answer
        })
    }

    private fun describePs(state: SessionState): String = when (state) {
        SessionState.Connecting -> connectingText()
        SessionState.Streaming -> getString(R.string.phase_streaming)
        is SessionState.Disconnected -> when (state.kind) {
            DisconnectKind.IN_USE -> getString(R.string.phase_in_use)
            DisconnectKind.NOT_FOUND -> state.detail?.let { getString(R.string.phase_not_found_host, it) } ?: getString(R.string.phase_not_found)
            DisconnectKind.NETWORK -> getString(R.string.phase_network)
            DisconnectKind.REGISTRATION_INVALID -> getString(R.string.phase_registration_invalid)
            // Eskiden "Bağlantı koptu, yeniden bağlanılıyor…" görünüyordu, neden anlaşılmıyordu (GitHub #33, #202).
            // 0x80108b12: PS5'te Uzaktan Oynatma kapalı (GitHub #9); genel "başka Remote Play açık olabilir" metni yanıltıyordu.
            DisconnectKind.REJECTED -> when (state.detail) {
                DisconnectKind.REMOTE_PLAY_DISABLED -> getString(R.string.phase_remote_play_disabled, state.detail)
                null -> getString(R.string.phase_rejected)
                else -> getString(R.string.phase_rejected_code, state.detail)
            }
            DisconnectKind.NO_PICTURE -> getString(R.string.phase_no_picture)
            // Eskiden İngilizce "Remote Play on Console has crashed" ile sonsuza kadar yeniden bağlanılıyordu (GitHub #519).
            DisconnectKind.CONSOLE_RP_CRASHED -> getString(R.string.phase_console_rp_crashed)
            // PS5 akışı kendisi kapattı (ör. oyun sırasında PS5'te kullanıcı değişti): eskiden "kabloyla bağla" deniyordu.
            DisconnectKind.CONSOLE_CLOSED -> getString(R.string.phase_console_closed)
            // PS5 yeniden bağlanmadan sonra da kapattı: durulur (eskiden sınırsız deneniyor, oyun bölünüyordu; GitHub #353).
            DisconnectKind.CONSOLE_CLOSED_REPEATEDLY -> getString(R.string.phase_console_closed_repeatedly)
            DisconnectKind.RECONNECT_GAVE_UP -> getString(R.string.phase_reconnect_gave_up)
            // Hızlı denemeler tutmadı; PS5 ağa dönene kadar seyrek denenir (GitHub #1590, #1592; eskiden ~1 dk sonra durulurdu).
            DisconnectKind.UNREACHABLE -> getString(R.string.phase_unreachable)
            DisconnectKind.CONSOLE_ASLEEP -> getString(R.string.phase_asleep)
            DisconnectKind.LOGIN_PASSCODE -> getString(R.string.phase_passcode)
            DisconnectKind.LOGIN_PASSCODE_INCORRECT -> getString(R.string.phase_passcode_incorrect)
            DisconnectKind.REFUSED -> getString(R.string.phase_refused)
            else -> getString(R.string.phase_reconnecting)
        }
    }

    private fun acquireLocks() {
        // Ekran kapalıyken de Wi-Fi uyumasın ve işlemci kareleri işlemeye devam etsin.
        wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CouchSubs:translate").apply { acquire() }
        wifiLocks = wifiLockModes(Build.VERSION.SDK_INT).mapNotNull { mode ->
            try {
                (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).createWifiLock(mode, "CouchSubs:$mode").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } catch (error: RuntimeException) {
                Log.w(TAG, "Wi-Fi kilidi alınamadı ($mode)", error)
                null
            }
        }
    }

    private val packsUsed = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private var startedAt = 0L

    /** Ana ekrandaki "Çeviri · DeepL" karosu ve satırlardaki motor hapı için. */
    private fun engineLabel(): String = when (settings.engine) {
        EngineChoice.FREE -> getString(R.string.engine_free_short)
        EngineChoice.DEEPL -> "DeepL"
        EngineChoice.GEMINI -> "Gemini"
        EngineChoice.OPENAI -> "OpenAI"
        EngineChoice.CLAUDE -> "Claude"
        EngineChoice.DEEPSEEK -> "DeepSeek"
        EngineChoice.LOCAL -> getString(R.string.engine_local)
    }

    /** Kurulan parçaları kapatır; onDestroy'dan ve hizmet kurulum bitmeden durdurulduysa kurulum iş parçacığından çağrılır. */
    /** Yeni oturum açıldı: "Yeniden bağlan" düğmesinin süresi baştan sayılır. */
    private fun markReconnectStart() {
        val now = System.currentTimeMillis()
        synchronized(reconnectOffer) { reconnectOffer.reset(now) }
        LiveState.update { it.copy(notLiveSince = now, gaveUp = false) }
    }

    /** [reconnect]: arka plan iş parçacığında. */
    private fun reconnectSession() {
        val factory = sourceFactory ?: return
        synchronized(lifecycle) {
            if (destroyed || session == null) return
            val text = "çeviri: kullanıcı yeniden bağlandı (son durum: ${LiveState.status.value.phase})"
            Log.i(TAG, text)
            Backend.breadcrumb(text)
            session?.dispose()
            val source = factory()
            session = source
            source.start()
        }
        markReconnectStart()
        resetReadyPlayback()
        pipeline?.reset()
        server?.clear()
    }

    private fun releaseParts() = synchronized(lifecycle) {
        PlayedGame.stop()
        packs = null
        styleListener?.let(settings::removeListener)
        styleListener = null
        targetListener?.let(settings::removeListener)
        targetListener = null
        xboxAudioListener?.let(settings::removeListener)
        xboxAudioListener = null
        areasListener?.let(settings::removeListener)
        areasListener = null
        resetGamePhone()
        regionWatcher?.reset()
        regionWatcher = null
        resetScreenText()
        regionReader?.close()
        regionReader = null
        session?.dispose()
        session = null
        connectingHandler.post { connectingChanged(SessionState.Disconnected(DisconnectKind.STOPPED)) }
        sourceFactory = null
        pipeline?.reset()
        pipeline?.shutdown()
        pipeline = null
        liveServer = null
        server?.stop()
        LiveState.update { it.copy(pairing = null) }
        server = null
        reader?.close()
        reader = null
        freeTranslator?.close()
        freeTranslator = null
        pool?.let { linePool -> Thread { linePool.flush() }.start() }
        pool = null
    }

    override fun onDestroy() {
        synchronized(lifecycle) { destroyed = true }
        readySettingsJob?.cancel()
        synchronized(youtubeDispatch) { readyPlayback.close() }
        if (youtube) {
            session?.dispose()
            flushYoutube()
            FramePreview.clear()
        }
        rapidFrames.clear()
        addressWatcher?.stop()
        addressWatcher = null
        Services.onLocalPacksChanged = null
        Services.dubberIfCreated?.let { dubber ->
            dubber.professional.stop("Canlı çeviri/Remote Play oturumu kapandı; ücretli seslendirme durduruldu.")
            dubber.stop()
        }
        Services.dubberIfCreated?.server = null
        if (startedAt > 0) settings.lastSessionMs = System.currentTimeMillis() - startedAt
        if (startedAt > 0) Telemetry.event(Telemetry.SESSION_STOP, "seconds" to (System.currentTimeMillis() - startedAt) / 1000,
            "pack_lines" to (pipeline?.packHits ?: 0), "lines" to LiveState.status.value.recent.size)
        releaseParts()
        background.shutdownNow()
        ocr.shutdownNow()
        regionWork.shutdownNow()
        detectorWork.shutdownNow()
        regionPrefetch.shutdownNow()
        screenGeneration.incrementAndGet()
        screenTask?.cancel(true)
        screenWork.shutdownNow()
        screenExpiry.shutdownNow()
        screenReader?.close()
        screenReader = null
        if (current === this) current = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) thermalListener?.let { listener ->
            runCatching { getSystemService(PowerManager::class.java)?.removeThermalStatusListener(listener) }
        }
        thermalListener = null
        wakeLock?.takeIf { it.isHeld }?.release()
        wifiLocks.forEach { lock -> runCatching { if (lock.isHeld) lock.release() } }
        wifiLocks = emptyList()
        tvReconnectTimer?.cancel(false)
        LiveState.update { it.copy(running = false, youtube = false, youtubePaused = false, youtubeCaptureIssue = null, youtubeProjectionReady = false, phase = "", streaming = false, framesSince = null, subtitleOffTip = false, tvOpenProblem = null, tvReconnecting = false, tvLostWhileAway = false, current = "", previous = "", regions = emptyList(), screen = emptyList(), screenState = LiveStatus.ScreenState.IDLE) }
        TvAwayAlert.reset(this)
        // Çeviri izi durdurma işi bittikten sonra silinir (önceden onDestroy'un başındaydı): durdurma sırasında çöken
        // süreç açılışta "önceki oturum beklenmedik bitti" olarak raporlanır (CS-K8SY6V; iPhone SessionHealth.stopping).
        settings.translating = false
        super.onDestroy()
    }
}

/**
 * Çeviri sürerken tutulan Wi-Fi kilitleri. Android 10+'da yalnız WIFI_MODE_FULL_LOW_LATENCY tutuluyordu; bu kilit yalnız
 * ekran açık ve uygulama ön plandayken etkilidir: telefon kilitlenince hiçbir kilit kalmıyor, Wi-Fi güç tasarrufuna
 * geçiyor, PS5 görüntüsü takılıp bağlantı kopabiliyordu. WifiManager belgesindeki gibi ikisi birlikte tutulur: ekran
 * açıkken düşük gecikme, kapalıyken ya da arka plandayken HIGH_PERF etkilidir. (Android 14 ve sonrası HIGH_PERF'i de düşük
 * gecikme kısıtlarıyla uygulayabilir; orada ekran kapalıyken Wi-Fi'ın uykuya geçmesini uygulama önleyemez, bkz.
 * settings_screen_on_note.)
 */
@Suppress("DEPRECATION")
internal fun wifiLockModes(sdk: Int): List<Int> =
    if (sdk >= Build.VERSION_CODES.Q) listOf(WifiManager.WIFI_MODE_FULL_HIGH_PERF, WifiManager.WIFI_MODE_FULL_LOW_LATENCY)
    else listOf(WifiManager.WIFI_MODE_FULL_HIGH_PERF)

/**
 * Bu kurulumun kalıcı kimliği (`/hello` yanıtında; Mac ve Windows'taki gibi): ilk istekte rastgele üretilir ve saklanır.
 * TV uygulaması aynı ağdaki iki CouchSubs'tan kendisininkini bununla seçer (GitHub #425).
 */
private fun installationId(context: Context): String {
    val prefs = context.getSharedPreferences("server", Context.MODE_PRIVATE)
    prefs.getString("id", null)?.takeIf { it.isNotEmpty() }?.let { return it }
    val made = java.util.UUID.randomUUID().toString()
    prefs.edit().putString("id", made).apply()
    return made
}
