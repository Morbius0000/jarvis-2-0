// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile

import android.app.Application
import android.content.Context
import android.util.Log
import com.couchsubs.mobile.account.Backend
import com.couchsubs.mobile.account.MeasurementPolicy
import com.couchsubs.mobile.account.Meta
import com.couchsubs.mobile.core.GamePackLibrary
import com.couchsubs.mobile.packs.HttpPackServer
import com.couchsubs.mobile.packs.PackSigning
import com.couchsubs.mobile.packs.PackStore
import com.couchsubs.mobile.settings.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.File

/** Uygulama açılınca: Firebase ve Meta (varsa) ve paket yenilemesi. Hesap ve reklam SDK'sı yok (yalnız kendi ürünlerimizin tanıtımı, bkz. promo); uygulama ve paketler ücretsiz. */
class CouchSubsApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Services.init(this)
    }
}

/** Uygulama genelindeki hizmetler. */
object Services {
    private const val TAG = "CouchSubsServices"
    lateinit var settings: AppSettings
        private set
    internal lateinit var readyPacks: com.couchsubs.mobile.service.ReadyPackStore
        private set
    lateinit var packStore: PackStore
        private set
    /** Paket sunucusu: workers.dev, ulaşılamazsa yedek adres (couchsubs-packs.enmeraapps.com); çalışan adres hatırlanır. */
    private val packServer by lazy {
        HttpPackServer(listOf(BuildConfig.PACKS_URL, BuildConfig.PACKS_FALLBACK_URL), secret = PackSigning.secretOrNull(BuildConfig.PACKS_APP_SECRET))
    }
    /** Uygulama sırrı yoksa (yerel geliştirici derlemesi) sunucu imzasız isteği reddeder: paket indirme sessizce kapalı. */
    val packDownloadsEnabled: Boolean get() = PackSigning.secretOrNull(BuildConfig.PACKS_APP_SECRET) != null
    /** Ayarlar › Oyun paketleri'nden içe aktarılan topluluk paketleri (yalnız bu telefonda; sunucuya gitmez). */
    lateinit var importedPacksDirectory: File
        private set
    /** Çalışan çeviri hizmeti: paket içe aktarılınca ya da silinince kitaplığını yeniden okur. */
    @Volatile var onLocalPacksChanged: (() -> Unit)? = null
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    /** Paket listesi değişince (indirme) artar; ekranlar yeniden okur. */
    val packsVersion = MutableStateFlow(0)
    /** Kurulu paketlerin listesi; dosyalar değişmedikçe ekranlar paketleri yeniden çözmez (#1465). */
    private val packInfos = com.couchsubs.mobile.packs.PackInfoCache { listOf(packStore.directory, importedPacksDirectory) }

    /** Paket güncellemesinin durumu (iPhone'daki AppModel.PackStatus): Oyun paketleri ekranı gösterir. */
    enum class PackStatus { IDLE, DOWNLOADING, READY, OFFLINE, FAILED }

    /** Son paket güncellemesinin durumu; hata sessizce yutulmaz, ekranda yazar ("Paketleri güncelle" işe yaramıyor sanılıyordu). */
    val packStatus = MutableStateFlow(PackStatus.IDLE)

    /** Ağ hatası mı (ulaşılamadı) yoksa sunucu/doğrulama hatası mı. */
    fun packStatus(error: Throwable): PackStatus =
        if (error is com.couchsubs.mobile.packs.PackDownloadException && error.status == null) PackStatus.OFFLINE else PackStatus.FAILED

    fun packStatus(result: PackStore.Refresh): PackStatus = when {
        result.failed.isEmpty() -> PackStatus.READY
        result.offline -> PackStatus.OFFLINE
        else -> PackStatus.FAILED
    }

    /** Xbox (Beta) Microsoft girişi ve jetonları: kullanıcı jetonu her yenilendiğinde Keystore'a yazılır. */
    val xboxAuth: com.couchsubs.mobile.xbox.XboxAuth by lazy {
        com.couchsubs.mobile.xbox.XboxAuth(userToken = com.couchsubs.mobile.xbox.XboxUserToken.parse(settings.xboxUserToken),
            onUserToken = { settings.xboxUserToken = it?.serialize() })
    }

    /** Bu ve önceki oturumlarda çevrilen son 200 altyazı (history.json; "Geçmiş" ekranı, iPhone ile aynı). */
    var history = com.couchsubs.mobile.core.SubtitleHistory()
        private set
    /** Geçmiş değişince artar; ekran yeniden okur. */
    val historyVersion = MutableStateFlow(0)
    private var historyFile: File? = null
    private val historyWriter = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "CouchSubs history").apply { isDaemon = true } }

    fun addToHistory(source: String, translation: String, origin: String) {
        history.add(source, translation, origin)
        historyChanged()
    }

    fun clearHistory() {
        history.clear()
        historyChanged()
    }

    private fun historyChanged() {
        historyVersion.value++
        val file = historyFile ?: return
        historyWriter.execute { runCatching { history.save(file) } }
    }

    /** Türkçe dublaj (telefonun kendi sesi; iPhone PhoneDubber ile aynı). Ayarlardaki "Dinle" çeviri dışında da çalar. */
    private val dubberHolder = lazy { com.couchsubs.mobile.service.PhoneDubber(application) }
    val dubber: com.couchsubs.mobile.service.PhoneDubber by dubberHolder
    /** Dublaj hiç kullanılmadıysa ses motoru kurulmaz (oturum sonunda durdurmak için kurulmasın). */
    val dubberIfCreated: com.couchsubs.mobile.service.PhoneDubber? get() = if (dubberHolder.isInitialized()) dubber else null
    private lateinit var application: Application

    fun init(app: Application) {
        application = app
        // LG'nin ekran satırı kalıcı: 1280x720 paket kararı uygulama yeniden açılınca da verilebilir (#1098 CS-PAPP76).
        com.couchsubs.mobile.tv.lg.LgHdPackage.storeFile = File(app.filesDir, "lg-screens.txt")
        historyFile = File(app.filesDir, "history.json").also { file ->
            historyWriter.execute {
                history = com.couchsubs.mobile.core.SubtitleHistory.load(file)
                historyVersion.value++
            }
        }
        settings = AppSettings(app)
        readyPacks = com.couchsubs.mobile.service.ReadyPackStore(app)
        scope.launch(Dispatchers.IO) { readyPacks.restore() }
        Backend.init(app)
        // Yakalanmamış Java hatasının yığını files/cokme'ye ("Günlüğü gönder"in çökme bölümü); Crashlytics'e de gider.
        com.couchsubs.mobile.core.CrashSummaries.installJavaCrashLog(crashFolder(app))
        Meta.init(app)
        applyMeasurement()
        packStore = PackStore(File(app.filesDir, "packs-remote"), packServer, bundledHashes = { bundledPackHashes(app) })
        importedPacksDirectory = File(app.filesDir, "packs-imported")
        // Açılışta hemen, sonra uygulama açık kaldıkça günde bir yeni ve güncellenen paketlere bakılır (iPhone'daki gibi).
        refreshPacks(force = true)
        scope.launch {
            while (true) {
                kotlinx.coroutines.delay(PackStore.REFRESH_INTERVAL_MS)
                refreshPacks(force = false)
            }
        }
        reportPreviousExits(app)
        // Kalıcı günlük (ceviri.log) açılıştan itibaren: bağlantı ve sağlık satırları (Backend.breadcrumb) çeviri başlamadan
        // önce de (PSN girişi, konsol araması, TV kurulumu) kalsın.
        com.couchsubs.mobile.translation.TranslationLog.file = File(app.filesDir, com.couchsubs.mobile.translation.TranslationLog.FILE_NAME)
    }

    /**
     * Önceki kapanış yerel çökme, bellek yetmemesi ya da ANR idiyse raporlanır (Crashlytics bunları kendisi görmez;
     * bkz. ExitReport). Süreç yeni açıldığı için çeviri hizmeti çalışmıyor: "translating" kaldıysa süreç çeviri
     * sürerken ölmüştür.
     */
    private fun reportPreviousExits(app: Application) {
        val duringTranslation = settings.translating
        val lastHealth = settings.lastHealth
        val since = settings.translatingSince
        settings.translating = false
        // Bu açılışın satırları (ceviri.log artık açılıştan yazılıyor) "son satır" sayılmasın: süreç başlamadan önceki an.
        val opened = java.util.Date(System.currentTimeMillis() - 1000)
        scope.launch(Dispatchers.IO) {
            // Dört platformda aynı satır: "önceki oturum beklenmedik bitti: başlangıç …, süre …, son satır …" (ceviri.log'a;
            // logcat süreçle birlikte silinir).
            if (duringTranslation && since > 0) runCatching {
                val log = File(app.filesDir, com.couchsubs.mobile.translation.TranslationLog.FILE_NAME)
                val lines = com.couchsubs.mobile.core.LogShare.tail(log)?.split("\n").orEmpty()
                val last = com.couchsubs.mobile.core.CrashSummaries.lastLogLine(lines, opened)
                val line = com.couchsubs.mobile.core.CrashSummaries.unexpectedEndLine(java.util.Date(since), last?.first, last?.second)
                Log.w(TAG, line)
                if (com.couchsubs.mobile.translation.TranslationLog.file == null) com.couchsubs.mobile.translation.TranslationLog.file = log
                com.couchsubs.mobile.translation.TranslationLog.write(line)
            }
            settings.lastExitReportAt = Backend.reportPreviousExits(app, settings.lastExitReportAt, duringTranslation, lastHealth)
        }
    }

    /** Uygulamanın kendi çökme özetleri (yakalanmamış Java hatası). */
    fun crashFolder(context: Context): File = File(context.filesDir, "cokme")

    @Volatile private var bundledHashes: Map<String, String>? = null

    /** Uygulamayla gelen paketlerin SHA-256'sı (kimlik → özet); bir kez hesaplanır, sürüm içinde değişmez. */
    private fun bundledPackHashes(context: Context): Map<String, String> = bundledHashes ?: try {
        (context.assets.list("packs") ?: emptyArray()).filter { GamePackLibrary.isPackFile(it) }.associate { name ->
            GamePackLibrary.baseName(name) to PackStore.sha256(context.assets.open("packs/$name").use { it.readBytes() })
        }
    } catch (error: java.io.IOException) {
        Log.w(TAG, "uygulamayla gelen paketler okunamadı", error)
        emptyMap()
    }.also { bundledHashes = it }

    /** Profil › Kullanım verisi değişince ya da karşılama geçilince (iPhone'daki gibi). */
    fun applyMeasurement() {
        val flags = MeasurementPolicy.flags(settings.usageData, settings.welcomeSeen)
        Backend.apply(flags)
        Meta.apply(flags)
    }

    fun setUsageData(enabled: Boolean) {
        settings.usageData = enabled
        applyMeasurement()
    }

    /**
     * Paket sunucusuna bakar (son bakış [maxAgeMs]'den eskiyse; [force] ile hemen). Yeni ya da güncellenen paket inince
     * [onChanged] çağrılır (çalışan çeviri hizmeti kendi kitaplığını yeniden okur).
     */
    fun refreshPacks(force: Boolean, maxAgeMs: Long = PackStore.REFRESH_INTERVAL_MS, onChanged: (() -> Unit)? = null) {
        if (BuildConfig.PACKS_URL.isBlank() || !packDownloadsEnabled) return
        if (force) packStatus.value = PackStatus.DOWNLOADING
        scope.launch(Dispatchers.IO) { runRefresh(force, maxAgeMs, onChanged) }
    }

    /**
     * Oyun paketleri › "Paketleri güncelle": süresine bakmadan listeyi sunucudan (önbelleksiz, gerekirse yedek adresten)
     * alır, değişen paketleri indirir ve neyin geldiğini özetler. [before]: ekrandaki kurulu paketler (kimlik → satır).
     * Paket sunucusu yapılandırılmamışsa null.
     */
    suspend fun updatePacksNow(before: List<Pair<String, Int>>): com.couchsubs.mobile.packs.PackUpdateOutcome? {
        if (BuildConfig.PACKS_URL.isBlank() || !packDownloadsEnabled) return null
        packStatus.value = PackStatus.DOWNLOADING
        val (result, error) = kotlinx.coroutines.withContext(Dispatchers.IO) {
            // Çalışan çeviri hizmeti de yeni paketleri okusun (TranslationService'teki yenilemede olduğu gibi).
            runRefresh(force = true, maxAgeMs = 0, onChanged = { onLocalPacksChanged?.invoke() })
        }
        return com.couchsubs.mobile.packs.PackUpdateOutcome.of(before, result, error)
    }

    /** Yenilemeyi şimdi yapar (bloklar); durumu ve ekranın sürümünü günceller. Sonuç ya da hata döner. */
    private fun runRefresh(force: Boolean, maxAgeMs: Long, onChanged: (() -> Unit)?): Pair<PackStore.Refresh?, Throwable?> =
        try {
            val started = android.os.SystemClock.elapsedRealtime()
            val result = packStore.refresh(force, maxAgeMs)
            // Paket indirme ve doğrulamanın sonucu günlükte (Mac ve Windows'taki gibi): neden indiği, değişmeyenler, inemeyenler.
            if (!result.skipped) result.logLines().forEach {
                Log.i(TAG, "$it (${android.os.SystemClock.elapsedRealtime() - started} ms)")
            }
            if (result.downloaded.isNotEmpty() || result.removed.isNotEmpty()) onChanged?.invoke()
            // "Yeni bir paket geldiğinde" (Profil; iPhone ile aynı): yeni ya da güncellenen paket bildirilir.
            if (com.couchsubs.mobile.packs.PackNotice.shouldNotify(settings.notifyNewPacks, result.firstCheck, result.downloadedPacks.size,
                    com.couchsubs.mobile.service.ConnectionAlert.appVisible()))
                application.let { app -> com.couchsubs.mobile.packs.PackNotice.post(app, result.downloadedPacks.map { it.title }) }
            if (!result.skipped) {
                packStatus.value = packStatus(result)
                packsVersion.value++
            }
            result to null
        } catch (error: Throwable) {
            // Exception değil Throwable: bellek yetmezse (OutOfMemoryError) durum "güncelleniyor"da kalıyor, düğme bir
            // daha basılamıyordu.
            Log.w(TAG, "Paketlere bakılamadı", error)
            packStatus.value = packStatus(error)
            // Ekran yeniden okusun: sunucudaki liste alınamadıysa yalnız bu telefondakiler görünür.
            packsVersion.value++
            null to error
        }

    /** Paket ekranında gösterilen oyun; [installed] false ise sunucuda var ama henüz inmedi. */
    data class CatalogEntry(val id: String, val title: String, val entries: Int, val installed: Boolean)

    /**
     * Bu telefondaki paketler (bloklar). Paket dosyaları son okumadan beri değişmediyse önbellekten hemen döner; eskiden
     * ekran her açılışta bütün paketleri baştan çözüyordu (#1465). Okunamazsa (bellek yetmezse) boş liste: ekran çökmez.
     */
    fun installedPacks(context: Context): List<GamePackLibrary.Info> = try {
        packInfos.get {
            val started = android.os.SystemClock.elapsedRealtime()
            packLibrary(context).infos.also { infos ->
                Log.i(TAG, "Paket listesi okundu: ${infos.size} paket, ${infos.sumOf { it.entries }} satır " +
                    "(${android.os.SystemClock.elapsedRealtime() - started} ms)")
            }
        }
    } catch (error: Throwable) {
        if (error is kotlinx.coroutines.CancellationException) throw error
        Log.w(TAG, "Paket listesi okunamadı", error)
        emptyList()
    }

    /** Bu telefondaki paketler, ekran için (hepsi kurulu). */
    fun localCatalog(context: Context): List<CatalogEntry> = merge(installedPacks(context), emptyList())

    /** Sunucuda olan paketler (bloklar, ağ). Alınamazsa durum yazılır ve boş liste döner. */
    fun remotePacks(): List<com.couchsubs.mobile.packs.RemotePack> =
        if (BuildConfig.PACKS_URL.isBlank() || !packDownloadsEnabled) emptyList()
        else try {
            packServer.list()
        } catch (error: Exception) {
            Log.w(TAG, "paket listesi", error)
            if (packStatus.value != PackStatus.DOWNLOADING) packStatus.value = packStatus(error)
            emptyList()
        }

    /** Kurulu paketler, ardından sunucuda olup henüz inmemiş olanlar (aynı kimlik bir kez). */
    fun merge(local: List<GamePackLibrary.Info>, remote: List<com.couchsubs.mobile.packs.RemotePack>): List<CatalogEntry> =
        local.map { CatalogEntry(it.id, it.title, it.entries, true) } +
            remote.filter { pack -> local.none { it.id == pack.id } }.map { CatalogEntry(it.id, it.title, it.entries, false) }

    /**
     * Okuma hattının paket kitaplığı: uygulamayla gelen paketler, üstüne sunucudan inmiş yeni ya da güncel sürümler
     * (aynı kimlikte indirilen kazanır).
     */
    fun packLibrary(context: Context): GamePackLibrary {
        val bundled: () -> List<Pair<String, () -> ByteArray>> = {
            (context.assets.list("packs") ?: emptyArray()).map { name -> name to { context.assets.open("packs/$name").use { s -> s.readBytes() } } }
        }
        return GamePackLibrary(bundled, packStore.directory, importedPacksDirectory).also { it.setDisabled(settings.disabledPacks) }
    }

    /** İçe aktarılan bir paket (Ayarlar › Oyun paketleri'ndeki liste). */
    data class ImportedPack(val id: String, val title: String, val entries: Int, val file: File)

    /** İçe aktarılan paketler, ada göre (bloklar). */
    fun importedPacks(): List<ImportedPack> =
        importedPacksDirectory.listFiles()?.filter { it.isFile && it.name.endsWith(".json") && !it.name.startsWith(".") }?.mapNotNull { file ->
            try {
                val pack = com.couchsubs.mobile.core.GamePack.decode(file.readBytes(), GamePackLibrary.baseName(file.name))
                ImportedPack(pack.id, pack.title, pack.size, file)
            } catch (error: java.io.IOException) {
                null
            }
        }?.sortedBy { it.title.lowercase() }.orEmpty()

    /** Paket içe aktarıldı ya da silindi: ekranlar ve çalışan çeviri yeniden okur. */
    fun localPacksChanged() {
        packInfos.invalidate()
        packsVersion.value++
        onLocalPacksChanged?.invoke()
    }

    fun deleteImportedPack(pack: ImportedPack) {
        if (pack.file.parentFile == importedPacksDirectory) pack.file.delete()
        localPacksChanged()
    }
}
