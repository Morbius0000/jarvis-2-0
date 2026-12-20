// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.settings

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.couchsubs.mobile.core.AreaProfile
import com.couchsubs.mobile.core.AreaProfiles
import com.couchsubs.mobile.core.AreaSet
import com.couchsubs.mobile.core.AreaStore
import com.couchsubs.mobile.core.ChoiceFields
import com.couchsubs.mobile.core.GamePacksChoice
import com.couchsubs.mobile.core.GamePhoneChoice
import com.couchsubs.mobile.core.ScreenTextChoice
import com.couchsubs.mobile.core.SettingsChoices
import com.couchsubs.mobile.core.SubtitlePipeline
import com.couchsubs.mobile.core.SubtitlePlacement
import com.couchsubs.mobile.core.toJson
import com.couchsubs.mobile.core.SubtitleStyle
import com.couchsubs.mobile.core.SubtitleTextColor
import com.couchsubs.mobile.core.TranslationPace
import com.couchsubs.mobile.remoteplay.LoginPasscode
import com.couchsubs.mobile.remoteplay.RegisteredConsole
import com.couchsubs.mobile.translation.AiProvider
import com.couchsubs.mobile.tv.InstalledTv
import com.couchsubs.mobile.tv.LgSessionRenewalPolicy
import com.couchsubs.mobile.tv.TvBrand
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Uygulamanın görünümü (Mac/iPhone AppAppearance, Windows AppAppearance ile aynı); varsayılan koyu. */
enum class AppAppearance { DARK, LIGHT, SYSTEM }

/** Okunan konsol: PlayStation (varsayılan, Remote Play) ya da Xbox (Beta, ev yayını). */
enum class ConsolePlatform { PLAYSTATION, XBOX }

/**
 * Altyazının gösterildiği yer; [BOTH]: TV'de ve bu telefonda (Mac ve Windows'taki "İkisi de", iPhone ile aynı). [OBS]: yalnız
 * OBS katmanı (Mac ve Windows'taki "Yalnız OBS (yayın)"): TV aranmaz ve açılmaz, bu telefonda altyazı ekranı açılmaz; aynı
 * ağdaki bilgisayarda OBS'in tarayıcı kaynağı telefonun /obs adresini açar.
 */
enum class SubtitleTarget {
    TV, PHONE, BOTH, OBS;

    val showsOnTv: Boolean get() = this == TV || this == BOTH
    val showsOnPhone: Boolean get() = this == PHONE || this == BOTH

    /** Yer (üstünde/altında/sabit) ve zemin alanı yalnız TV'de ve OBS katmanında işler; bu telefonun ekranı onları kullanmaz. */
    val usesPlacement: Boolean get() = showsOnTv || this == OBS
}

/** Çeviri motoru: ücretsiz cihaz üstü (ML Kit) ya da kullanıcının anahtarıyla çevrimiçi hizmet. */
/** LOCAL: aynı ağdaki bilgisayarda Ollama / LM Studio (Mac ve Windows'taki "Yerel model"). */
enum class EngineChoice { FREE, DEEPL, GEMINI, OPENAI, CLAUDE, DEEPSEEK, LOCAL }

/**
 * "Ekran yazılarını otomatik çevir" bir kerelik göçü (Windows AutoScreenTextMigration, Mac/iPhone
 * migratingAutoScreenText ile aynı kural). Göç işareti varsa null (bir şey yapılmaz); yoksa ayar kapatılıp işaret
 * konur. Ayar açıktıysa — açık kaydedilmiş ya da hiç değiştirilmemiş eski kurulumda (beta.63 varsayılanı açıktı) —
 * kullanıcıya bir kez bilgi gösterilir; yeni kurulumda (kayıt yok) gösterilmez.
 */
object AutoScreenTextMigration {
    data class Step(val notice: Boolean)

    /** [stored]: kayıttaki değer (yoksa null); [existing]: kayıt dosyasında başka ayar var (eski kurulum). */
    fun apply(reset: Boolean, stored: Boolean?, existing: Boolean): Step? =
        if (reset) null else Step(notice = stored ?: existing)
}

/**
 * "Bilinen oyunlarda hazır alanları kullan" bir kerelik göçü (Windows ScreenTextExtrasMigration, Mac/iPhone
 * migratingScreenTextExtras ile aynı kural); [AutoScreenTextMigration]'dan sonra uygulanır. Hazır alanlar beta.63–68'de
 * varsayılan açık geliyordu ve otomatik ekran yazısı kapalıyken de GTA 6'da menüyü ve bildirimleri çeviriyordu. İşaret
 * varsa null (bir şey yapılmaz); yoksa işaret konur ve otomatik ekran yazısı kapalıysa hazır alanlar kapatılır (true);
 * kullanıcı onu açmışsa dokunulmaz (false). GTA 6 telefonuna artık dokunmaz ([GamePhoneMigration]).
 */
object ScreenTextExtrasMigration {
    /** [reset]: göç işareti; [autoScreenText]: otomatik ekran yazısı (önceki göçten sonraki) değeri. */
    fun apply(reset: Boolean, autoScreenText: Boolean): Boolean? = if (reset) null else !autoScreenText
}

/**
 * "GTA 6 telefonunu otomatik çevir" bir kerelik açılışı (Windows GamePhoneMigration, Mac/iPhone migratingGamePhone ile
 * aynı kural); [ScreenTextExtrasMigration]'dan hemen sonra uygulanır. Eski göç otomatik ekran yazısı kapalıyken telefonu
 * da kapatıyordu; GTA 6 oyuncularının telefonu hiç çevrilmiyordu (#1202, #1197, #1193, #1170). Telefon yalnız GTA 6'da
 * okunur; varsayılan açıktır. İşaret ("gamePhoneReenabled") varsa false (bir şey yapılmaz); yoksa ayar açılır, işaret
 * konur (true).
 */
object GamePhoneMigration {
    fun apply(reenabled: Boolean): Boolean = !reenabled
}

/** Oturum başı günlük satırının ayar kısmı (Mac/iPhone SubtitleLog.areaSummary'nin sonu, Windows ile aynı). */
object SessionLogSummary {
    fun of(autoScreenText: Boolean, readsGamePhone: Boolean): String =
        "otomatik ekran yazısı: ${if (autoScreenText) "açık" else "kapalı"}, telefon: ${if (readsGamePhone) "açık" else "kapalı"}"

    /**
     * Ekran yazısı türlerinin anahtarları ve "Menülerde Türkçeyi yanına yaz" (#1391: günlükte ayar görünmüyordu, aynı ekranda
     * örtü ile yanın birlikte geçmesinin ayardan mı geldiği anlaşılamıyordu). "oturum başladı" satırının sonu ve paylaşılan
     * günlüğün başlığı. Mac/iPhone (SubtitleLog.screenTextKinds) ve Windows (SessionSummary.ScreenTextKinds) aynı.
     */
    fun kinds(phone: Boolean, mission: Boolean, help: Boolean, menus: Boolean, other: Boolean, beside: Boolean): String {
        fun on(value: Boolean) = if (value) "açık" else "kapalı"
        return "ekran yazısı türleri: telefon ${on(phone)}, görev ${on(mission)}, yardım ${on(help)}, menü ${on(menus)}, " +
            "diğer ${on(other)}, menülerde yanına yaz: ${on(beside)}"
    }

    /**
     * Kayıtlı ayarlardan bütün ayar kısmı: [of], [kinds] ve paket özeti (oyun dili, paketlerin durumu, yüklü paketler,
     * seçili oyun; [com.couchsubs.mobile.core.PackLogSummary], CS-23K2TN).
     */
    fun of(settings: AppSettings): String =
        of(settings.autoScreenText, settings.readsGamePhone) + ", " + kinds(settings.screenTextPhone, settings.screenTextMission,
            settings.screenTextHelp, settings.screenTextMenus, settings.screenTextOther, settings.screenTextBeside) + ", " +
            com.couchsubs.mobile.core.PackLogSummary.line(settings.sourceLanguage, settings.packsEnabled)
}

/**
 * Anahtarlar ve PS5 kaydı Android Keystore'daki (donanım destekli, dışarı çıkarılamayan) AES-GCM anahtarıyla şifrelenip
 * saklanır. Windows'taki SecureStore (DPAPI) ve Mac'teki Anahtar Zinciri karşılığı. Uygulama silinince gider.
 */
class SecretStore(context: Context) {
    private val prefs = context.getSharedPreferences("secrets", Context.MODE_PRIVATE)
    private val alias = "couchsubs-secrets"

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    fun put(name: String, value: String?) {
        if (value.isNullOrEmpty()) {
            prefs.edit().remove(name).apply()
            return
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val sealed = cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        prefs.edit().putString(name, Base64.encodeToString(sealed, Base64.NO_WRAP)).apply()
    }

    /** Bütün şifreli değerler ve anahtarın kendisi silinir. */
    fun clear() {
        prefs.edit().clear().commit()
        try {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
        } catch (error: Exception) {
        }
    }

    fun get(name: String): String? {
        val stored = prefs.getString(name, null) ?: return null
        return try {
            val sealed = Base64.decode(stored, Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, sealed, 0, 12))
            String(cipher.doFinal(sealed, 12, sealed.size - 12), Charsets.UTF_8)
        } catch (error: Exception) {
            // Anahtar silinmiş (ör. yedekten geri yükleme): değer okunamaz, yeniden girilir.
            null
        }
    }
}

/** Uygulama ayarları; gizli olanlar [SecretStore]'da. */
class AppSettings(context: Context) : AreaStore {
    private val prefs: SharedPreferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    val secrets = SecretStore(context)

    /** Kuruluma özel; sunucu durdurulup başlatılınca değişmez. */
    val subtitleAccessKey: String
        get() = synchronized(AppSettings::class.java) {
            secrets.get("subtitleAccessKey")?.takeIf { it.isNotEmpty() }
                ?: com.couchsubs.mobile.core.SubtitleAccess.createKey().also { secrets.put("subtitleAccessKey", it) }
        }

    fun renewSubtitleAccessKey(): String = synchronized(AppSettings::class.java) {
        com.couchsubs.mobile.core.SubtitleAccess.createKey().also { secrets.put("subtitleAccessKey", it) }
    }

    var onboarded: Boolean
        get() = prefs.getBoolean("onboarded", false)
        set(value) = prefs.edit().putBoolean("onboarded", value).apply()

    /** Kurulumda PSN girişi ve PS5 eşlemesi "Şimdilik geç" ile atlandı; eşleme sonra Ayarlar'dan yapılır. */
    var setupSkipped: Boolean
        get() = prefs.getBoolean("setupSkipped", false)
        set(value) = prefs.edit().putBoolean("setupSkipped", value).apply()

    var target: SubtitleTarget
        get() = enumOr(prefs.getString("target", null), SubtitleTarget.TV)
        set(value) = prefs.edit().putString("target", value.name).apply()

    var engine: EngineChoice
        get() = enumOr(prefs.getString("engine", null), EngineChoice.FREE)
        set(value) = prefs.edit().putString("engine", value.name).apply()

    /**
     * Hizmetin seçili yapay zekâ modeli (ai-models.json'daki kimlik); kayıt yoksa ya da listede yoksa listenin ilki
     * (varsayılan) kullanılır. Adlar Mac/iPhone UserSettings ile aynı: geminiModel, openAIModel, claudeModel, deepSeekModel.
     */
    fun aiModel(provider: AiProvider): String? = prefs.getString(modelKey(provider), null)
    fun setAiModel(provider: AiProvider, id: String) = prefs.edit().putString(modelKey(provider), id).apply()

    /**
     * Ayarlardaki "Ek talimat" (#306): yapay zekâ çevirmeninin sistem talimatının sonuna eklenir; boşsa hiçbir şey
     * değişmez. Ad iPhone UserSettings ile aynı: aiInstruction.
     */
    var aiInstruction: String
        get() = prefs.getString("aiInstruction", null).orEmpty()
        set(value) = prefs.edit().putString("aiInstruction", value.trim()).apply()

    private fun modelKey(provider: AiProvider) = when (provider) {
        AiProvider.GEMINI -> "geminiModel"
        AiProvider.OPENAI -> "openAIModel"
        AiProvider.CLAUDE -> "claudeModel"
        AiProvider.DEEPSEEK -> "deepSeekModel"
        AiProvider.LOCAL -> "localAIModel"
    }

    /**
     * Yerel model sunucusunun adresi ("http://192.168.1.20:11434/v1"; Mac/iPhone localAIBaseURL). Telefonda varsayılan
     * yoktur: 127.0.0.1 telefonun kendisidir, sunucu aynı ağdaki bir bilgisayardadır.
     */
    var localAiBaseUrl: String
        get() = prefs.getString("localAIBaseURL", null).orEmpty()
        set(value) = prefs.edit().putString("localAIBaseURL", value.trim()).apply()

    /** Yerel modelin adı (Mac/iPhone localAIModel); varsayılan qwen2.5:7b. */
    var localAiModel: String
        get() = prefs.getString("localAIModel", null)?.takeIf { it.isNotBlank() } ?: com.couchsubs.mobile.translation.LocalAiServer.DEFAULT_MODEL
        set(value) = prefs.edit().putString("localAIModel", value.trim()).apply()

    /** Geçerli adres ve model varsa sunucu; yoksa null (yerel model seçilemez). */
    val localAiServer: com.couchsubs.mobile.translation.LocalAiServer?
        get() = com.couchsubs.mobile.translation.LocalAiServer.of(localAiBaseUrl, localAiModel)

    var packsEnabled: Boolean
        get() = prefs.getBoolean("packsEnabled", true)
        set(value) = prefs.edit().putBoolean("packsEnabled", value).apply()

    /**
     * "Yalnızca Oyun Paketi" (#1431): altyazıda yalnız oyun paketindeki hazır çeviriler gösterilir, pakette eşleşmeyen okuma
     * çeviri motoruna gitmez. Varsayılan kapalı; paketler kullanılmıyorsa etkisizdir ([PackOnlyMode]). Mac/iPhone
     * UserSettings.packOnlySubtitles ve Windows ile aynı.
     */
    var packOnlySubtitles: Boolean
        get() = prefs.getBoolean("packOnlySubtitles", false)
        set(value) = prefs.edit().putBoolean("packOnlySubtitles", value).apply()

    /** "Yalnızca Oyun Paketi" etkili mi (Mac/iPhone usesPackOnlySubtitles). */
    val usesPackOnlySubtitles: Boolean
        get() = com.couchsubs.mobile.core.PackOnlyMode.active(packsEnabled, sourceLanguage, targetLanguage, packOnlySubtitles)

    var disabledPacks: Set<String>
        get() = prefs.getStringSet("disabledPacks", emptySet()) ?: emptySet()
        set(value) = prefs.edit().putStringSet("disabledPacks", value).apply()

    /** Ortak havuz: varsayılan açık (masaüstüyle aynı), ayarlardan kapatılır. */
    var sharePool: Boolean
        get() = prefs.getBoolean("sharePool", true)
        set(value) = prefs.edit().putBoolean("sharePool", value).apply()

    /** Oynanan oyun paketle tanınmazsa çeviri başladıktan iki dakika sonra bir kez sorulur (bkz. GameSense). */
    var askGame: Boolean
        get() = prefs.getBoolean("askGame", true)
        set(value) = prefs.edit().putBoolean("askGame", value).apply()

    /** Altyazıdaki konuşan adı ("ARTHUR: …") çeviride gösterilir; kapalıysa yalnız Türkçe cümle görünür. */
    var showSpeakerNames: Boolean
        get() = prefs.getBoolean("showSpeakerNames", true)
        set(value) = prefs.edit().putBoolean("showSpeakerNames", value).apply()

    /**
     * "Bilinen oyunlarda hazır alanları kullan": tabloda satırı olan oyunda (GTA 6) yardım kutusu ve mesajlar
     * kendiliğinden okunur ([com.couchsubs.mobile.core.GameAreaPresets]). Varsayılan kapalı (beta.63–68'de açık
     * geliyordu: otomatik ekran yazısı kapalıyken de GTA 6'da menüyü ve bildirimleri çeviriyordu); kullanıcı açmadıkça
     * altyazı alanı dışında hiçbir şey çevrilmez.
     */
    var gameAreaPresets: Boolean
        get() = prefs.getBoolean("gameAreaPresets", false)
        set(value) = prefs.edit().putBoolean("gameAreaPresets", value).apply()

    /**
     * "Ekran yazılarını otomatik çevir": ekranda beliren yazı kutuları (görev, yardım, mesaj) bulunup kendi yerinde
     * çevrilir; oyundan bağımsızdır. Varsayılan kapalı (beta.63'te açık geliyordu; oyun dünyasındaki poster ve
     * plakaları da çeviriyordu). Kullanıcı Ayarlar'dan açar. Değiştirilince göç bilgisi kalkar.
     */
    var autoScreenText: Boolean
        get() = prefs.getBoolean("autoScreenText", false)
        set(value) {
            prefs.edit().putBoolean("autoScreenText", value).apply()
            autoScreenTextNotice = false
        }

    /**
     * Otomatik ekran yazısında hangi türler çevrilir ([com.couchsubs.mobile.core.ScreenTextKind]). Eski kayıtlarda
     * yoktur; varsayılanla gelir (telefon, görev, yardım/eylemler açık; menüler ve diğerleri kapalı).
     */
    var screenTextPhone: Boolean
        get() = prefs.getBoolean("screenTextPhone", true)
        set(value) = prefs.edit().putBoolean("screenTextPhone", value).apply()
    var screenTextMission: Boolean
        get() = prefs.getBoolean("screenTextMission", true)
        set(value) = prefs.edit().putBoolean("screenTextMission", value).apply()
    var screenTextHelp: Boolean
        get() = prefs.getBoolean("screenTextHelp", true)
        set(value) = prefs.edit().putBoolean("screenTextHelp", value).apply()
    var screenTextMenus: Boolean
        get() = prefs.getBoolean("screenTextMenus", false)
        set(value) = prefs.edit().putBoolean("screenTextMenus", value).apply()
    var screenTextOther: Boolean
        get() = prefs.getBoolean("screenTextOther", false)
        set(value) = prefs.edit().putBoolean("screenTextOther", value).apply()
    /**
     * "Menülerde Türkçeyi yanına yaz" (varsayılan kapalı): kapalıyken menü, görev kutusu, kart ve istem Türkçesi özgün
     * yazının kendi dikdörtgenine, o kutunun ölçülen zemin renginde örtülerek çizilir ([com.couchsubs.mobile.core.RegionWatcher.writesBeside]).
     * Mac/iPhone (screenTextBeside) ve Windows (ScreenTextBeside) aynı.
     */
    var screenTextBeside: Boolean
        get() = prefs.getBoolean("screenTextBeside", false)
        set(value) = prefs.edit().putBoolean("screenTextBeside", value).apply()

    /** Türlerin şu anki hali. */
    val screenTextKinds: com.couchsubs.mobile.core.ScreenTextKinds
        get() = com.couchsubs.mobile.core.ScreenTextKinds(screenTextPhone, screenTextMission, screenTextHelp, screenTextMenus, screenTextOther)

    /** Bu tür ekran yazısı çevrilir mi (ana ayar kapalıyken hepsi). */
    fun screenTextAllows(kind: com.couchsubs.mobile.core.ScreenTextKind): Boolean = screenTextKinds.allows(autoScreenText, kind)

    /** GTA 6 telefonu okunur mu: kendi ayarı ya da otomatik ekran yazısında Telefon türü açık. */
    val readsGamePhone: Boolean get() = screenTextKinds.readsGamePhone(autoReadGamePhone, autoScreenText)

    /**
     * Ayarlardaki tek "GTA 6 Telefonunu Çevir" anahtarı (dört platformda aynı; Mac/iPhone translatesGamePhone). İki eski
     * alan (autoReadGamePhone ve Telefon türü screenTextPhone) birlikte yazılır, kayıt anahtarları değişmez. Okunan değer
     * [readsGamePhone]'dur (iki alan eşitken onların değeri).
     */
    fun setGamePhone(on: Boolean) {
        prefs.edit().putBoolean("autoReadGamePhone", on).putBoolean("screenTextPhone", on).apply()
    }

    init {
        migrateAutoScreenText()
        migrateScreenTextExtras()
        migrateGamePhone()
        mergeGamePhoneSwitches()
    }

    /**
     * Eski iki telefon anahtarı tek "GTA 6 Telefonunu Çevir"de birleşir (Windows GamePhoneSwitchMerge, Mac/iPhone
     * mergingGamePhoneSwitches): ikisi farklıysa telefonun o an gerçekten okunup okunmadığı ([readsGamePhone]) ikisine de
     * yazılır; kullanıcının açık seçimi korunur. Her açılışta güvenle çalışır.
     */
    private fun mergeGamePhoneSwitches() {
        if (autoReadGamePhone != screenTextPhone) setGamePhone(readsGamePhone)
    }

    /** Hazır alanlar bir kerelik göçü ([ScreenTextExtrasMigration]). */
    private fun migrateScreenTextExtras() {
        val turnOff = ScreenTextExtrasMigration.apply(prefs.getBoolean("screenTextExtrasReset", false), autoScreenText) ?: return
        val edit = prefs.edit().putBoolean("screenTextExtrasReset", true)
        if (turnOff) edit.putBoolean("gameAreaPresets", false)
        edit.apply()
    }

    /** GTA 6 telefonu bir kez açılır ([GamePhoneMigration]). */
    private fun migrateGamePhone() {
        if (!GamePhoneMigration.apply(gamePhoneReenabled)) return
        prefs.edit().putBoolean("gamePhoneReenabled", true).putBoolean("autoReadGamePhone", true).putBoolean("screenTextPhone", true).apply()
    }

    /**
     * Bir kerelik göç (Windows AutoScreenTextMigration, Mac/iPhone migratingAutoScreenText ile aynı kural): işaret yoksa
     * ayar kapatılır, işaret konur. Ayar açıktıysa (beta.63'te açık kaydedilmiş ya da hiç değiştirilmemiş eski kurulum)
     * bu süreçte bir kez "kapatıldı; Ayarlar › Gelişmiş › Ekran yazıları'ndan açabilirsiniz" bilgisi gösterilir. Yeni kurulumda bilgi yok.
     */
    private fun migrateAutoScreenText() {
        val stored = if (prefs.contains("autoScreenText")) prefs.getBoolean("autoScreenText", false) else null
        val step = AutoScreenTextMigration.apply(prefs.getBoolean("autoScreenTextReset", false), stored, prefs.all.isNotEmpty())
            ?: return
        prefs.edit().putBoolean("autoScreenText", false).putBoolean("autoScreenTextReset", true).apply()
        if (step.notice) autoScreenTextNotice = true
    }

    /**
     * "Ekran yazılarını altyazıdan ayır": ek alan ve otomatik ekran yazısı kutuları özgün rengini ve zeminini korur,
     * altyazı kutusuna benzemez (zemin yoksa zeminsiz, koyu gölgeli). Eski kayıtlarda yoktur; açık başlar.
     */
    var setTextApart: Boolean
        get() = prefs.getBoolean("setTextApart", true)
        set(value) = prefs.edit().putBoolean("setTextApart", value).apply()

    /**
     * "Konuşan adını renklendir": satır başındaki konuşan adı o konuşanın renginde görünür; cümle her zaman "Yazı rengi"nde
     * kalır. Eski kayıtlarda yoktur; açık başlar.
     */
    var speakerColors: Boolean
        get() = prefs.getBoolean("speakerColors", true)
        set(value) = prefs.edit().putBoolean("speakerColors", value).apply()

    /**
     * Xbox ev yayınında oyunun sesi bu telefonda çalınır. Xbox uzaktan oynatma sürerken sesi istemciye verip TV'yi
     * susturabilir; kapalıyken ses hiçbir yerden gelmeyebilir, bu yüzden varsayılan açık. PS5'i etkilemez.
     */
    var xboxAudioOnDevice: Boolean
        get() = prefs.getBoolean("xboxAudioOnDevice", true)
        set(value) = prefs.edit().putBoolean("xboxAudioOnDevice", value).apply()

    /** Değişmeyen altyazı bölgesi 20 yerine en fazla 2 kare yeniden kullanılır (Mac/Windows ile aynı); varsayılan kapalı. */
    var fastSubtitleDetection: Boolean
        get() = prefs.getBoolean("fastSubtitleDetection", false)
        set(value) = prefs.edit().putBoolean("fastSubtitleDetection", value).apply()

    var nativeTurkishDubbing: Boolean
        get() = prefs.getBoolean("dubbing.nativeTurkish", false)
        set(value) = prefs.edit().putBoolean("dubbing.nativeTurkish", value).apply()

    var extraDubbingOcrVerification: Boolean
        get() = prefs.getBoolean("dubbing.extraOcrVerification", false)
        set(value) = prefs.edit().putBoolean("dubbing.extraOcrVerification", value).apply()

    var professionalSessionLimit: Int
        get() = prefs.getInt("dubbing.professional.sessionLimit", 200).coerceIn(1, 100_000)
        set(value) = prefs.edit().putInt("dubbing.professional.sessionLimit", value.coerceIn(1, 100_000)).apply()

    var nativePromptDubbing: Boolean
        get() = prefs.getBoolean("dubbing.nativePrompts", false)
        set(value) = prefs.edit().putBoolean("dubbing.nativePrompts", value).apply()

    var paidTranslationEnabled: Boolean
        get() = prefs.getBoolean("translation.paidEnabled", false)
        set(value) = prefs.edit().putBoolean("translation.paidEnabled", value).apply()

    /** "Çeviriyi Türkçe seslendir" (Türkçe dublaj; Mac/iPhone settings.dubbing.enabled); varsayılan kapalı. */
    var dubbingEnabled: Boolean
        get() = prefs.getBoolean("dubbing.enabled", false)
        set(value) = prefs.edit().putBoolean("dubbing.enabled", value).apply()

    /** "Sesi çal": TV ya da bu telefon; varsayılan TV (masaüstüyle aynı). */
    var dubbingOutput: com.couchsubs.mobile.core.DubbingOutput
        get() = com.couchsubs.mobile.core.DubbingOutput.of(prefs.getString("dubbing.output", null))
        set(value) = prefs.edit().putString("dubbing.output", value.id).apply()

    var professionalDubbing: Boolean
        get() = prefs.getBoolean("dubbing.professional", false)
        set(value) = prefs.edit().putBoolean("dubbing.professional", value).apply()

    var professionalModel: String
        get() = prefs.getString("dubbing.professional.model", null) ?: "eleven_v4_turbo"
        set(value) = prefs.edit().putString("dubbing.professional.model", value).apply()

    /** Playback only: stored WAV and provider request identity are unchanged. */
    /** Recall-first exact frame tracking; old reader remains available. */
    var rapidDialogueCapture: Boolean
        get() = prefs.getBoolean("dubbing.professional.rapidDialogueCapture", true)
        set(value) = prefs.edit().putBoolean("dubbing.professional.rapidDialogueCapture", value).apply()

    var smartSubtitleOcr: Boolean
        get() = prefs.getBoolean("dubbing.professional.smartSubtitleOcr", true)
        set(value) = prefs.edit().putBoolean("dubbing.professional.smartSubtitleOcr", value).apply()

    var experimentalReadyWarmAudio: Boolean
        get() = prefs.getBoolean("dubbing.ready.warmAudio", false)
        set(value) = prefs.edit().putBoolean("dubbing.ready.warmAudio", value).apply()

    var experimentalMultiContext: Boolean
        get() = prefs.getBoolean("dubbing.professional.multiContext", false)
        set(value) = prefs.edit().putBoolean("dubbing.professional.multiContext", value).apply()

    var adaptiveDubbingSpeed: Boolean
        get() = prefs.getBoolean("dubbing.professional.adaptiveSpeed", true)
        set(value) = prefs.edit().putBoolean("dubbing.professional.adaptiveSpeed", value).apply()

    var professionalPlaybackPercent: Int
        get() = prefs.getInt("dubbing.professional.playbackPercent", 105).takeIf { it in 100..150 && it % 5 == 0 } ?: 105
        set(value) = prefs.edit().putInt("dubbing.professional.playbackPercent", ((value.coerceIn(100, 150) + 2) / 5 * 5)).apply()

    var professionalAdaptiveCeilingPercent: Int
        get() = prefs.getInt("dubbing.professional.adaptiveCeilingPercent", 125)
            .takeIf { it in 100..150 && it % 5 == 0 } ?: 125
        set(value) = prefs.edit().putInt("dubbing.professional.adaptiveCeilingPercent",
            (value.coerceIn(100, 150) + 2) / 5 * 5).apply()

    var professionalProfiles: String
        get() = prefs.getString("dubbing.professional.profiles", null) ?: "{}"
        set(value) = prefs.edit().putString("dubbing.professional.profiles", value).apply()

    var professionalAssignments: String
        get() = prefs.getString("dubbing.professional.assignments", null) ?: "{}"
        set(value) = prefs.edit().putString("dubbing.professional.assignments", value).apply()

    fun professionalRequest(line: com.couchsubs.mobile.core.SpokenLine): com.couchsubs.mobile.core.VoiceRequest? {
        return com.couchsubs.mobile.core.ProfessionalVoiceProfiles.request(
            line, professionalModel, professionalProfiles, professionalAssignments
        )
    }

    /** Karakter sesleri (JSON, bkz. VoiceCast.toJson). */
    var dubbingCast: String?
        get() = prefs.getString("dubbing.cast", null)
        set(value) = prefs.edit().putString("dubbing.cast", value).apply()

    /**
     * "Bozuk okunan satır için bekleme" (ms): sözlükte olmayan sözcüklerle okunan satırın daha iyi okuması için en çok bu
     * kadar beklenir (Windows MisreadWaitMs, Mac/iPhone misreadWaitMs); önerilen 800.
     */
    var misreadWaitMs: Int
        get() = prefs.getInt("misreadWaitMs", SubtitlePipeline.PACK_WAIT_MS)
        set(value) = prefs.edit().putInt("misreadWaitMs", value).apply()

    /** "Yarım okunan satır için bekleme" (ms): yarım görünen satırın tamamı için en çok bu kadar beklenir; önerilen 300. */
    var partialWaitMs: Int
        get() = prefs.getInt("partialWaitMs", SubtitlePipeline.CLEAN_WAIT_MS)
        set(value) = prefs.edit().putInt("partialWaitMs", value).apply()

    /**
     * "GTA 6 telefonunu otomatik çevir" (Ayarlar'da tek "GTA 6 Telefonunu Çevir" anahtarı, [setGamePhone]): GTA 6 oynanırken oyun içi telefon açılınca ekranı okunup çevrilir
     * (Mac/Windows autoReadGamePhone); varsayılan açık (telefon yalnız GTA 6'da okunur).
     */
    var autoReadGamePhone: Boolean
        get() = prefs.getBoolean("autoReadGamePhone", true)
        set(value) = prefs.edit().putBoolean("autoReadGamePhone", value).apply()

    /** GTA 6 telefonu bir kerelik açıldı ([GamePhoneMigration]; Mac/iPhone gamePhoneReenabled). Eski kurulumlarda false. */
    var gamePhoneReenabled: Boolean
        get() = prefs.getBoolean("gamePhoneReenabled", false)
        set(value) = prefs.edit().putBoolean("gamePhoneReenabled", value).apply()

    /**
     * "GTA 6 Telefon Mesajları": açıkken (Yanda Panel, varsayılan) telefonun mesajları telefonun yanındaki sohbet panelinde
     * (karşı taraf solda, oyuncu sağda), kapalıyken (Balonların Üstünde) her mesajın çevirisi kendi balonunun üstünde
     * gösterilir. Otomatik telefon okuması ve "Ekranı çevir" aynı ayarı kullanır. Eski "phoneChatCard" kaydı (varsayılanı
     * kapalıydı) okunmaz; herkes panelle başlar (Mac/Windows phoneMessagesPanel).
     */
    var phoneMessagesPanel: Boolean
        get() = prefs.getBoolean("phoneMessagesPanel", true)
        set(value) = prefs.edit().putBoolean("phoneMessagesPanel", value).apply()

    /**
     * Sadeleştirilmiş Ayarlar'ın "Ayarlar yenilendi" notu gösterildi (yeni düzenden sonraki ilk açılışta bir kez). Eski
     * kayıtlarda yoktur (false). Mac/iPhone settingsLayoutNoticeSeen, Windows SettingsLayoutNoticeSeen.
     */
    var settingsLayoutNoticeSeen: Boolean
        get() = prefs.getBoolean("settingsLayoutNoticeSeen", false)
        set(value) = prefs.edit().putBoolean("settingsLayoutNoticeSeen", value).apply()

    /**
     * Sadeleştirilmiş Ayarlar'ın seçimlerinin okuyup yazdığı eski kayıt alanları ([ChoiceFields]; core/SettingsChoices.kt).
     * Seçimler hesaplanır; kayıt anahtarları değişmez (Mac/iPhone ve Windows SettingsChoices ile aynı kurallar).
     */
    val choiceFields: ChoiceFields
        get() = ChoiceFields(
            autoScreenText = autoScreenText, gameAreaPresets = gameAreaPresets, screenTextPhone = screenTextPhone,
            screenTextMission = screenTextMission, screenTextHelp = screenTextHelp, screenTextMenus = screenTextMenus,
            screenTextOther = screenTextOther, autoReadGamePhone = autoReadGamePhone, phoneMessagesPanel = phoneMessagesPanel,
            packsEnabled = packsEnabled, packOnlySubtitles = packOnlySubtitles, misreadWaitMs = misreadWaitMs,
            partialWaitMs = partialWaitMs, speakerColors = speakerColors, nameColorMode = nameColorMode,
            fastSubtitleDetection = fastSubtitleDetection, setTextApart = setTextApart, screenTextBeside = screenTextBeside,
        )

    /**
     * Seçimin hesapladığı alanları kayda yazar: yalnız değişen anahtarlar (değişmeyen ve hiç kaydedilmemiş anahtar kayda
     * eklenmez; "Özel" yazmak kaydı hiç değiştirmez). Otomatik ekran yazısı değişirse göç bilgisi kalkar (autoScreenText gibi).
     */
    fun applyChoiceFields(fields: ChoiceFields) {
        val changes = fields.changes(choiceFields)
        if (changes.isEmpty()) return
        val edit = prefs.edit()
        for ((key, value) in changes) {
            when (value) {
                is Boolean -> edit.putBoolean(key, value)
                is Int -> edit.putInt(key, value)
                else -> edit.putString(key, value.toString())
            }
        }
        edit.apply()
        if ("autoScreenText" in changes) autoScreenTextNotice = false
    }

    /** Ekran yazıları: Kapalı · Görev ve ipuçları · Hepsi (+ Özel). */
    val screenTextChoice: ScreenTextChoice get() = SettingsChoices.screenText(choiceFields)
    fun setScreenTextChoice(choice: ScreenTextChoice) = applyChoiceFields(SettingsChoices.withScreenText(choiceFields, choice))

    /** Görev ve ipuçlarının alt anahtarı "Tuş ipuçlarını da çevir" (#1662; screenTextHelp). */
    val translatesButtonPrompts: Boolean get() = SettingsChoices.buttonPrompts(choiceFields)
    fun setTranslatesButtonPrompts(on: Boolean) = applyChoiceFields(SettingsChoices.withButtonPrompts(choiceFields, on))

    /** GTA 6 telefonu: Kapalı · Yanda panel · Balonların üstünde. */
    val gamePhoneChoice: GamePhoneChoice get() = SettingsChoices.gamePhone(choiceFields)
    fun setGamePhoneChoice(choice: GamePhoneChoice) = applyChoiceFields(SettingsChoices.withGamePhone(choiceFields, choice))

    /** Oyun paketleri: Kapalı · Açık · Yalnız paket. */
    val gamePacksChoice: GamePacksChoice get() = SettingsChoices.gamePacks(choiceFields)
    fun setGamePacksChoice(choice: GamePacksChoice) = applyChoiceFields(SettingsChoices.withGamePacks(choiceFields, choice))

    /** Hız; null "Özel" (bekleme kaydırıcıları elle başka değerde). null yazmak hiçbir şeyi değiştirmez. */
    val translationPace: TranslationPace? get() = SettingsChoices.pace(choiceFields)
    fun setTranslationPace(pace: TranslationPace?) = applyChoiceFields(SettingsChoices.withPace(choiceFields, pace))

    /** Karakter adı rengi: mod ve speakerColors birlikte yazılır. */
    val nameColorChoice: com.couchsubs.mobile.core.NameColorMode get() = SettingsChoices.nameColor(choiceFields)
    fun setNameColorChoice(mode: com.couchsubs.mobile.core.NameColorMode) = applyChoiceFields(SettingsChoices.withNameColor(choiceFields, mode))

    /** Uygulama › Gelişmiş › "Tümünü varsayılana döndür" (Mac/iPhone restoringAdvancedDefaults). */
    fun restoreAdvancedDefaults() = applyChoiceFields(SettingsChoices.restoringAdvancedDefaults(choiceFields))

    /** Bu PS5'te son seçilen oyun ("Hangi oyunu oynuyorsunuz?" kartının ilk önerisi). */
    fun lastGame(console: String): String? = prefs.getString("lastGame.$console", null)

    fun rememberGame(console: String, name: String) = prefs.edit().putString("lastGame.$console", name).apply()

    /** Bu konsolda hatırlanan oyun silinir ("Seçimi kaldır", #1731). */
    fun forgetGame(console: String) = prefs.edit().remove("lastGame.$console").apply()

    var keepScreenOn: Boolean
        get() = prefs.getBoolean("keepScreenOn", true)
        set(value) = prefs.edit().putBoolean("keepScreenOn", value).apply()

    /** Telefon ekranındaki altyazının yazı boyu (sp). */
    var phoneTextSize: Int
        get() = prefs.getInt("phoneTextSize", 34)
        set(value) = prefs.edit().putInt("phoneTextSize", value).apply()

    var textColor: SubtitleTextColor
        get() = enumOr(prefs.getString("textColor", null), SubtitleTextColor.WHITE)
        set(value) = prefs.edit().putString("textColor", value.name).apply()

    /** TV'deki altyazı kutusunun koyuluğu, yüzde (100: tamamen opak; oyundaki İngilizce yazıyı kapatır). */
    var tvBackground: Int
        get() = prefs.getInt("tvBackground", 90).coerceIn(0, 100)
        set(value) = prefs.edit().putInt("tvBackground", value.coerceIn(0, 100)).apply()

    var tvBackgroundShape: com.couchsubs.mobile.core.SubtitleBackgroundShape
        get() = enumOr(prefs.getString("tvBackgroundShape", null), com.couchsubs.mobile.core.SubtitleBackgroundShape.FIT)
        set(value) = prefs.edit().putString("tvBackgroundShape", value.name).apply()

    /**
     * Altyazı kutusunun köşesi (Ayarlar › Altyazı › Görünüm › Köşe, #1613). Eski kayıtta anahtar yoktur ve tanınmayan değer
     * de yuvarlak sayılır: güncellemeden sonra görünüm değişmez.
     */
    var corners: com.couchsubs.mobile.core.SubtitleCorners
        get() = com.couchsubs.mobile.core.SubtitleCorners.stored(prefs.getString("corners", null))
        set(value) = prefs.edit().putString("corners", value.name).apply()

    /** Hızlı konuşmada önceki satırları üstte tut: varsayılan açık (Windows, Mac ve iPhone ile aynı). */
    var stackPrevious: Boolean
        get() = prefs.getBoolean("stackPrevious", true)
        set(value) = prefs.edit().putBoolean("stackPrevious", value).apply()

    /**
     * Android TV'de PS5 görüntüsünün nasıl gösterileceği. Bazı TV'lerde (ör. TCL) uygulama içindeki görüntü siyah kalıyor;
     * Katman'da TV, PS5'i kendi HDMI girişinde gösterir, altyazı üstte çıkar (Mac, Windows ve iPhone ile aynı seçim).
     */
    var tvDisplayMode: com.couchsubs.mobile.core.TvDisplayMode
        // Eski kayıttaki "IN_APP" (eski varsayılan) artık yoktur: Otomatik olur (bkz. TvDisplayMode).
        get() = enumOr(prefs.getString("tvDisplayMode", null), com.couchsubs.mobile.core.TvDisplayMode.AUTO)
        set(value) = prefs.edit().putString("tvDisplayMode", value.name).apply()

    /** Katmanda TV resmi büyütüyor mu (Mac, Windows ve iPhone'daki "TV görüntüyü büyütüyor mu" seçimi). */
    var tvOverlayZoom: com.couchsubs.mobile.core.TvOverlayZoom
        get() = enumOr(prefs.getString("tvOverlayZoom", null), com.couchsubs.mobile.core.TvOverlayZoom.AUTO)
        set(value) = prefs.edit().putString("tvOverlayZoom", value.name).apply()

    /**
     * TV'de çevirinin yeri: İngilizce altyazının üstünü örtsün (varsayılan), üstünde, altında ya da sabit yükseklikte.
     * Üstünde/altında seçilince oyundaki İngilizce altyazı da görünür (Mac ve Windows'taki Yeri seçimi, iPhone ile aynı).
     */
    var tvPlacement: SubtitlePlacement
        get() = enumOr(prefs.getString("tvPlacement", null), SubtitlePlacement.COVER)
        set(value) = prefs.edit().putString("tvPlacement", value.name).apply()

    /** Sabit yerdeyken altyazının ekranın altından yüksekliği, yüzde (0-85; TV uygulamasıyla aynı sınır). */
    var tvBottomPercent: Int
        get() = prefs.getInt("tvBottomPercent", 7).coerceIn(0, 85)
        set(value) = prefs.edit().putInt("tvBottomPercent", value.coerceIn(0, 85)).apply()

    /** TV'deki yazı boyu: 36, 46, 58, 72. */
    var tvFontSize: Int
        get() = prefs.getInt("tvFontSize", 46)
        set(value) = prefs.edit().putInt("tvFontSize", value).apply()

    /**
     * TV'ye giden görünüm. Yazı boyu Ayarlar › Altyazı görünümündeki ölçekle TV'deki varsayılana (46) göre büyür
     * (iPhone ile aynı: %120 → 55); eskiden ölçek yalnız telefon ekranını değiştiriyor, TV hep 46 kalıyordu.
     */
    val style: SubtitleStyle
        get() = SubtitleStyle(fontSize = fontSize, placement = tvPlacement,
            bottomPercent = tvBottomPercent, background = tvBackground, backgroundShape = tvBackgroundShape, corners = corners, bold = bold, textColor = textColor,
            stackPrevious = stackPrevious, displayMode = tvDisplayMode, backgroundColor = backgroundColor, textHex = textHex,
            nameColorMode = nameColorMode, nameHex = nameHex, characterColors = characterColors, nameOnly = nameOnly, hdmiInput = hdmiInput,
            overlayZoom = tvOverlayZoom)

    /**
     * TV'deki yazı boyu (Mac/iPhone style.fontSize; Ayarlar › Altyazı Görünümü › Yazı Boyutu 16–50 px kaydırıcısı bunu
     * [com.couchsubs.mobile.core.SubtitlePalette.fontSize] ile yazar). Eski kayıtta yoktur: eski ölçekten (%40–160 × 46) gelir.
     */
    var fontSize: Int
        get() = if (prefs.contains("fontSize")) prefs.getInt("fontSize", 46).coerceIn(16, 90)
            else scaledFontSize(tvFontSize, prefs.getInt("subtitleScale", 100))
        set(value) = prefs.edit().putInt("fontSize", value.coerceIn(16, 90)).apply()

    /** Kalın yazı (Mac/iPhone style.bold); varsayılan kapalı. */
    var bold: Boolean
        get() = prefs.getBoolean("bold", false)
        set(value) = prefs.edit().putBoolean("bold", value).apply()

    /** Zemin rengi ("#RRGGBB"; Mac/iPhone style.backgroundColor). Koyuluğu [tvBackground]. */
    var backgroundColor: String
        get() = com.couchsubs.mobile.core.SubtitleStyle.hex(prefs.getString("backgroundColor", null)) ?: com.couchsubs.mobile.core.SubtitleStyle.DEFAULT_BACKGROUND_COLOR
        set(value) = prefs.edit().putString("backgroundColor", value).apply()

    /** Yazı rengi ("#RRGGBB"; Mac/iPhone style.textHex). Eski kayıtta yoktur: [textColor] (beyaz/sarı) geçerli. */
    var textHex: String?
        get() = com.couchsubs.mobile.core.SubtitleStyle.hex(prefs.getString("textHex", null))
        set(value) = prefs.edit().putString("textHex", value).apply()

    /** Karakter adının rengi (Mac/iPhone style.nameColorMode). Eski kayıtta yoktur: "Konuşana göre renk" kapalıysa Yazıyla Aynı. */
    var nameColorMode: com.couchsubs.mobile.core.NameColorMode
        get() = enumOr(prefs.getString("nameColorMode", null), com.couchsubs.mobile.core.NameColorMode.SPEAKER)
        set(value) = prefs.edit().putString("nameColorMode", value.name).apply()

    /** "Tek Renk"te adların rengi. */
    var nameHex: String?
        get() = com.couchsubs.mobile.core.SubtitleStyle.hex(prefs.getString("nameHex", null))
        set(value) = prefs.edit().putString("nameHex", value).apply()

    /** "Karaktere Göre"de kullanıcının seçtiği renkler (küçük harfli ad → "#RRGGBB"). */
    var characterColors: Map<String, String>
        get() = prefs.getString("characterColors", null)?.let { text ->
            runCatching {
                val json = JSONObject(text)
                json.keys().asSequence().mapNotNull { key -> com.couchsubs.mobile.core.SubtitleStyle.hex(json.optString(key))?.let { key to it } }.toMap()
            }.getOrNull()
        } ?: emptyMap()
        set(value) = prefs.edit().putString("characterColors", JSONObject(value).toString()).apply()

    /** Konuşan rengi yalnız adı boyar (Mac/iPhone style.nameOnly); Altyazı Görünümü'nde her değişiklikte açılır. */
    var nameOnly: Boolean
        get() = prefs.getBoolean("nameOnly", false)
        set(value) = prefs.edit().putBoolean("nameOnly", value).apply()

    /** Kurulumda seçilen TV girişi (HDMI 1–4; Mac/iPhone style.hdmiInput); seçilmediyse null. */
    var hdmiInput: Int?
        get() = prefs.getInt("hdmiInput", 0).takeIf { it in 1..4 }
        set(value) = prefs.edit().putInt("hdmiInput", value ?: 0).apply()

    /** TV girişi sorulur mu (Mac asksTVInput): TV seçili, altyazı TV'de ve TV Android TV değil (orada uygulama girişi kendisi açar). */
    val asksTvInput: Boolean
        get() = target.showsOnTv && installedTv?.let { it.brand != TvBrand.ANDROID_TV } == true

    /** Ücretli Gemini API anahtarı (Mac/iPhone geminiPaidTier): istek bütçesi ücretsiz sınırla kısılmaz. Varsayılan kapalı. */
    var geminiPaidTier: Boolean
        get() = prefs.getBoolean("geminiPaidTier", false)
        set(value) = prefs.edit().putBoolean("geminiPaidTier", value).apply()

    /** Ayarlar › Temel › Açılış Sesi: karşılamanın ilk açılışındaki ses. Varsayılan açık (Mac/iPhone startupSound). */
    var startupSound: Boolean
        get() = prefs.getBoolean("startupSound", true)
        set(value) = prefs.edit().putBoolean("startupSound", value).apply()

    /** Ayarlar › Temel › Geçiş Animasyonları: kapalıyken yalnız kısa solma. Varsayılan açık (Mac/iPhone transitionAnimations). */
    var transitionAnimations: Boolean
        get() = prefs.getBoolean("transitionAnimations", true)
        set(value) = prefs.edit().putBoolean("transitionAnimations", value).apply()
    /** Ayarlar › Uygulama › Ekran: "Çeviri Başlayınca Ekranı Karart" (#1584). Varsayılan kapalı (Mac/iPhone dimScreenOnStart). */
    var dimScreenOnStart: Boolean
        get() = prefs.getBoolean("dimScreenOnStart", false)
        set(value) = prefs.edit().putBoolean("dimScreenOnStart", value).apply()

    /** Ayarlar › Temel › Görünüm: açık, koyu ya da sisteme uy. Varsayılan koyu (Mac/iPhone appearance). */
    var appearance: AppAppearance
        get() = enumOr(prefs.getString("appearance", null), AppAppearance.DARK)
        set(value) = prefs.edit().putString("appearance", value.name).apply()

    /** Oyunun dili (Mac/iPhone sourceLanguage): en, ja, de, fr, es. Çevrimiçi motorlar yalnız İngilizceyi çevirir. */
    var sourceLanguage: String
        get() = prefs.getString("sourceLanguage", null)?.takeIf { it in GAME_LANGUAGES } ?: "en"
        set(value) {
            // Kim değiştirirse değiştirsin kalıcı günlükte görünsün (CS-23K2TN: "o ayara dokunmadım" bildirimi).
            com.couchsubs.mobile.core.PackLogSummary.languageChange(sourceLanguage, value)
                ?.let { com.couchsubs.mobile.translation.TranslationLog.write(it) }
            prefs.edit().putString("sourceLanguage", value).apply()
        }

    /** Çeviri dili (Mac/iPhone targetLanguage): bu sürümde yalnız Türkçe. */
    val targetLanguage: String get() = "tr"

    /** Altyazının arandığı bölge (Ayarlar › Altyazı alanı; iPhone ile aynı hazır seçimler ve Özel). */
    var region: com.couchsubs.mobile.core.CropRegion
        get() = com.couchsubs.mobile.core.cropRegionFrom(prefs.getString("region", null)?.let { runCatching { JSONObject(it) }.getOrNull() })
            ?: com.couchsubs.mobile.core.CropRegion()
        set(value) = prefs.edit().putString("region", value.toJson().toString()).apply()

    var areaPreset: com.couchsubs.mobile.core.AreaPreset
        get() = prefs.getString("areaPreset", null)?.let { name -> runCatching { com.couchsubs.mobile.core.AreaPreset.valueOf(name) }.getOrNull() }
            ?: com.couchsubs.mobile.core.AreaPreset.matching(region)
        set(value) = prefs.edit().putString("areaPreset", value.name).apply()

    /**
     * "Ortada tut": altyazı alanının çerçevesi kenarından boyutlandırılırken karşı kenar da aynı kadar oynar, alan ortalı
     * kalır (oyunların çoğu altyazıyı ortalar). Kapalıysa yalnız tutulan kenar oynar (sola yaslı ya da köşedeki altyazı).
     * Eski kayıtlarda yoktur; açık başlar (iPhone: keepAreaCentered, Windows: KeepAreaCentered).
     */
    var keepAreaCentered: Boolean
        get() = prefs.getBoolean("keepAreaCentered", true)
        set(value) = prefs.edit().putBoolean("keepAreaCentered", value).apply()

    /** Hazır seçim: bölgesi de kaydedilir (Özel'de kayıtlı bölge kalır). */
    fun selectAreaPreset(preset: com.couchsubs.mobile.core.AreaPreset) {
        preset.region?.let { region = it }
        areaPreset = preset
    }

    fun setCustomRegion(value: com.couchsubs.mobile.core.CropRegion) {
        region = value
        areaPreset = com.couchsubs.mobile.core.AreaPreset.CUSTOM
    }

    /** Altyazının yanında sürekli okunan ek alanlar (görev, bildirim, telefon; en çok üç). Varsayılan: hiç yok. */
    var extraAreas: List<com.couchsubs.mobile.core.ExtraArea>
        get() = com.couchsubs.mobile.core.ExtraArea.listFromJson(prefs.getString("extraAreas", null))
        set(value) = prefs.edit().putString("extraAreas", com.couchsubs.mobile.core.ExtraArea.listToJson(value.take(com.couchsubs.mobile.core.ExtraArea.MAX_COUNT))).apply()

    /** Şu an okunan alanlar (altyazı alanı, hazır seçimi ve ek alanlar); oyuna göre alanlar bunu değiştirir. */
    override var areas: AreaSet
        get() = AreaSet(region, areaPreset, extraAreas)
        set(value) = prefs.edit()
            .putString("region", value.region.toJson().toString())
            .putString("areaPreset", value.areaPreset.name)
            .putString("extraAreas", com.couchsubs.mobile.core.ExtraArea.listToJson(value.extraAreas.take(com.couchsubs.mobile.core.ExtraArea.MAX_COUNT)))
            .apply()

    /** Oyuna göre kaydedilmiş alanlar (son kullanılan sonda, en çok [AreaProfiles.MAX_COUNT]). Eski kurulumlarda boş. */
    override var areaProfiles: List<AreaProfile>
        get() = AreaProfile.listFromJson(prefs.getString("areaProfiles", null))
        set(value) = prefs.edit().putString("areaProfiles", AreaProfile.listToJson(value.takeLast(AreaProfiles.MAX_COUNT))).apply()

    override var activeAreaProfile: String?
        get() = prefs.getString("activeAreaProfile", null)
        set(value) = prefs.edit().apply { if (value == null) remove("activeAreaProfile") else putString("activeAreaProfile", value) }.apply()

    override var generalAreas: AreaSet?
        get() = AreaSet.fromJson(prefs.getString("generalAreas", null)?.let { runCatching { JSONObject(it) }.getOrNull() })
        set(value) = prefs.edit().apply { if (value == null) remove("generalAreas") else putString("generalAreas", value.toJson().toString()) }.apply()

    /**
     * Bölge, hazır seçimi ya da ek alanlar değişince (çeviri sürerken yeni bölge hemen okunur). Hazır seçim de dinlenir:
     * Tam ekran seçilince ek alanlar okunmaz, başka seçime dönünce yeniden okunur.
     */
    fun onAreasChanged(action: () -> Unit): SharedPreferences.OnSharedPreferenceChangeListener {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "region" || key == "areaPreset" || key == "extraAreas" || key == "activeAreaProfile" || key == "gameAreaPresets") action()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return listener
    }

    /**
     * Altyazının gideceği yer (TV ya da telefon) değişince çağrılır. Çeviri sürerken Ayarlar'dan TV seçilir ya da
     * telefondan TV uygulaması kurulursa altyazı hemen TV'ye gider (iPhone: outputChanged ile aynı). Eskiden yeni seçim
     * ancak çeviri yeniden başlayınca geçerli oluyordu: TV bağlı göründüğü halde altyazı yalnız telefonda kalıyordu.
     */
    fun onTargetChanged(action: () -> Unit): SharedPreferences.OnSharedPreferenceChangeListener {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "target") action()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return listener
    }

    /** "Xbox sesini bu cihazda çal" değişince çağrılır; çeviri sürerken yalnız yerel ses açılır/kısılır (#871). */
    fun onXboxAudioChanged(action: () -> Unit): SharedPreferences.OnSharedPreferenceChangeListener {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "xboxAudioOnDevice") action()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return listener
    }

    /** Görünüm ayarı değişince (ölçek, renk) çağrılır; çeviri sürerken TV'ye yeni görünüm gider. */
    fun onStyleChanged(action: () -> Unit): SharedPreferences.OnSharedPreferenceChangeListener {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key in STYLE_KEYS) action()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return listener
    }

    fun removeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.unregisterOnSharedPreferenceChangeListener(listener)

    companion object {
        /** Otomatik ekran yazısı bu süreçte göçle kapatıldı: ana ekranda bir kez bilgi görünür. */
        @Volatile
        var autoScreenTextNotice = false
        /**
         * Yazı ölçeğinin sınırları, yüzde (iPhone ile aynı). Alt sınır eskiden %80'di (TV'de 37 piksel); TV'de en küçüğü
         * bile büyük kalıyordu (#218). %40, TV'de 18 piksel: Mac'teki (20) ve Windows'taki (16) en küçük boya denk.
         */
        const val MIN_SUBTITLE_SCALE = 40
        const val MAX_SUBTITLE_SCALE = 160

        /** Görünüm ayarlarının kayıt adları: biri değişince TV'ye yeni görünüm gider. */
        val STYLE_KEYS = setOf("subtitleScale", "fontSize", "textColor", "textHex", "tvFontSize", "tvBackground", "backgroundColor",
            "tvBackgroundShape", "corners", "bold", "stackPrevious", "tvDisplayMode", "tvPlacement", "tvBottomPercent", "nameColorMode", "nameHex",
            "characterColors", "nameOnly", "hdmiInput", "speakerColors", "tvOverlayZoom")

        /** Oyunun dili seçenekleri (Mac/iPhone LanguageCard ile aynı sıra). */
        val GAME_LANGUAGES = listOf("en", "ja", "de", "fr", "es")

        /** Yüzde ölçekle yazı boyu (yuvarlanır). */
        fun scaledFontSize(base: Int, percent: Int): Int =
            Math.round(base * percent.coerceIn(MIN_SUBTITLE_SCALE, MAX_SUBTITLE_SCALE) / 100.0).toInt()
    }

    /** PSN hesap kimliği (8 bayt, base64). */
    var accountId: ByteArray?
        get() = secrets.get("accountId")?.let { Base64.decode(it, Base64.NO_WRAP) }?.takeIf { it.size == 8 }
        set(value) = secrets.put("accountId", value?.let { Base64.encodeToString(it, Base64.NO_WRAP) })

    var console: RegisteredConsole?
        get() = secrets.get("console")?.let(RegisteredConsole::fromJson)
        set(value) = secrets.put("console", value?.toJson())

    /**
     * Girişten gelen hesap kimliği kaydedilir. Başka bir hesapla girildiyse eski hesabın PS5 eşleşmesi ve giriş şifresi
     * silinir ([PsnAccountSwitch]); dönen true: eşleşme silindi, çağıran çeviriyi durdurur ve PS5 yeniden eşlenir
     * (iPhone/Mac adoptAccountId, Windows AdoptAccountId ile aynı).
     */
    fun adoptAccountId(id: ByteArray): Boolean {
        val drops = PsnAccountSwitch.dropsPairing(accountId, id, console != null, loginPasscode != null)
        if (drops) {
            console = null
            loginPasscode = null
        }
        accountId = id
        return drops
    }

    /** Konsol türü; seçilmediyse null (kurulumda sorulur). Eski kurulumlar PlayStation sayılır. */
    var platformChoice: ConsolePlatform?
        get() = prefs.getString("platform", null)?.let { name -> ConsolePlatform.entries.firstOrNull { it.name == name } }
        set(value) = prefs.edit().putString("platform", value?.name).apply()

    val platform: ConsolePlatform get() = platformChoice ?: ConsolePlatform.PLAYSTATION
    val xbox: Boolean get() = platform == ConsolePlatform.XBOX

    /** Microsoft kullanıcı jetonu (Windows'taki userToken JSON'u); Keystore ile şifreli. */
    var xboxUserToken: String?
        get() = secrets.get("xboxUserToken")
        set(value) = secrets.put("xboxUserToken", value)

    /** Seçilen Xbox (kimlik, ad). */
    var xboxConsole: com.couchsubs.mobile.xbox.XboxConsole?
        get() = com.couchsubs.mobile.xbox.XboxConsole.fromJson(prefs.getString("xboxConsole", null))
        set(value) = prefs.edit().putString("xboxConsole", value?.toJson()).apply()

    /** İkinci hesabın PS5 giriş şifresi (4 hane, isteğe bağlı); PS5 isterse oturum açılırken gönderilir. */
    var loginPasscode: String?
        get() = LoginPasscode.normalized(secrets.get("loginPasscode"))
        set(value) = secrets.put("loginPasscode", LoginPasscode.normalized(value))

    /** Hedef seçiminde görülen TV'nin adı (ana ekrandaki "Altyazı · Salon TV"). */
    var tvName: String?
        get() = prefs.getString("tvName", null)
        set(value) = prefs.edit().putString("tvName", value).apply()

    /** Son okuma oturumunun süresi (ms). */
    var lastSessionMs: Long
        get() = prefs.getLong("lastSessionMs", 0)
        set(value) = prefs.edit().putLong("lastSessionMs", value).apply()

    /** Çeviri sürerken son yazılan sağlık satırı (SessionHealth); süreç ölürse kapanış raporuna eklenir. */
    var lastHealth: String?
        get() = prefs.getString("lastHealth", null)
        set(value) = prefs.edit().putString("lastHealth", value).apply()

    /** Çeviri hizmeti çalışıyor mu; süreç ölünce true kalır, sonraki açılışta kapanışın çeviri sırasında olduğu anlaşılır. */
    var translating: Boolean
        get() = prefs.getBoolean("translating", false)
        set(value) = prefs.edit().putBoolean("translating", value).apply()

    /** Süren çeviri oturumunun başladığı an (ms); "önceki oturum beklenmedik bitti" satırının başlangıcı. */
    var translatingSince: Long
        get() = prefs.getLong("translatingSince", 0)
        set(value) = prefs.edit().putLong("translatingSince", value).apply()

    /** Son raporlanan önceki kapanışın anı (ApplicationExitInfo.timestamp; bkz. ExitReport). */
    var lastExitReportAt: Long
        get() = prefs.getLong("lastExitReportAt", 0)
        set(value) = prefs.edit().putLong("lastExitReportAt", value).apply()

    /** Telefon ekranındaki altyazının ölçeği, yüzde: TV yazı boyunun varsayılana (46) oranı (iPhone ile aynı). */
    val subtitleScale: Int
        get() = Math.round(fontSize * 100.0 / 46).toInt()

    /** "Bu telefonda" ekranında iki parmakla verilen yazı boyu çarpanı (TV'ye dokunmaz; iPhone ile aynı sınırlar). */
    var phoneSubtitleScale: Float
        get() = com.couchsubs.mobile.core.PhoneSubtitleLayout.clampScale(prefs.getFloat("phoneSubtitleScale", 1f))
        set(value) = prefs.edit().putFloat("phoneSubtitleScale", com.couchsubs.mobile.core.PhoneSubtitleLayout.clampScale(value)).apply()

    /** "Bu telefonda" ekranında parmakla verilen yer: varsayılan yerden ekran yüksekliğine oranla kaydırma (negatif: yukarı). */
    var phoneSubtitleOffset: Float
        get() = com.couchsubs.mobile.core.PhoneSubtitleLayout.clampOffset(prefs.getFloat("phoneSubtitleOffset", 0f))
        set(value) = prefs.edit().putFloat("phoneSubtitleOffset", com.couchsubs.mobile.core.PhoneSubtitleLayout.clampOffset(value)).apply()

    /** Profil › Kullanım verisi: hata ve kullanım istatistikleri (Firebase, Meta olay adları). Varsayılan açık. */
    var usageData: Boolean
        get() = prefs.getBoolean("usageData", true)
        set(value) = prefs.edit().putBoolean("usageData", value).apply()

    /** Tanıtım (3 sayfa) ve ana ekran turu (4 adım) bir kez gösterilir. */
    var welcomeSeen: Boolean
        get() = prefs.getBoolean("welcomeSeen", false)
        set(value) = prefs.edit().putBoolean("welcomeSeen", value).apply()

    var tourShown: Boolean
        get() = prefs.getBoolean("tourShown", false)
        set(value) = prefs.edit().putBoolean("tourShown", value).apply()

    /**
     * "Arka planda sürdür (Resim içinde resim)": çeviri sürerken uygulamadan çıkınca oyun görüntüsü ve canlı altyazı
     * küçük pencerede kalır (iPhone ile aynı ad ve açıklama). Çeviri ön plan hizmetinde zaten sürer; bu yalnız pencereyi açar.
     */
    var backgroundPip: Boolean
        get() = prefs.getBoolean("backgroundPip", true)
        set(value) = prefs.edit().putBoolean("backgroundPip", value).apply()

    /** Bildirim tercihleri: bağlantı koptuğunda ve yeni paket geldiğinde. */
    var notifyDisconnect: Boolean
        get() = prefs.getBoolean("notify.disconnect", true)
        set(value) = prefs.edit().putBoolean("notify.disconnect", value).apply()

    var notifyNewPacks: Boolean
        get() = prefs.getBoolean("notify.packs", true)
        set(value) = prefs.edit().putBoolean("notify.packs", value).apply()

    /** Kurulum ekranında son seçilen marka; hiç seçilmediyse null (ekran ağda bulduğu TV'nin markasını seçer). */
    var tvInstallBrand: TvBrand?
        get() = prefs.getString("experimental.tvInstallBrand", null)?.let { runCatching { enumValueOf<TvBrand>(it) }.getOrNull() }
        set(value) = prefs.edit().putString("experimental.tvInstallBrand", value?.name).apply()

    /**
     * Bu telefonun TV uygulamasını kurduğu (ya da sürümüne baktığı) TV: marka, adres ve TV'deki sürüm. Uygulama açılınca
     * ve TV her bağlandığında bu TV'deki sürüme bakılır; telefondaki paketten eskiyse güncelleme önerilir.
     */
    /**
     * TV uygulamasının daha önce bağlandığı Samsung TV'nin adresi: o TV'de uygulamanın kurulu olduğu bilinir, açma
     * komutundan önce TV'nin kurulu uygulama listesine bakılmaz (bkz. TvSessionLauncher.samsungKnownInstalled).
     */
    var samsungAppSeenHost: String?
        get() = prefs.getString("tvApp.samsungSeenHost", null)
        set(value) = prefs.edit().putString("tvApp.samsungSeenHost", value).apply()

    var installedTv: InstalledTv?
        get() {
            val brand = prefs.getString("tvApp.brand", null)?.let { runCatching { enumValueOf<TvBrand>(it) }.getOrNull() } ?: return null
            val host = prefs.getString("tvApp.host", null)?.takeIf { it.isNotBlank() } ?: return null
            return InstalledTv(brand, host, prefs.getInt("tvApp.port", 0), prefs.getString("tvApp.version", null),
                prefs.getString("tvApp.uuid", null), prefs.getString("tvApp.mac", null))
        }
        set(value) = prefs.edit().apply {
            if (value == null) listOf("tvApp.brand", "tvApp.host", "tvApp.port", "tvApp.version", "tvApp.uuid", "tvApp.mac").forEach { remove(it) }
            else putString("tvApp.brand", value.brand.name).putString("tvApp.host", value.host).putInt("tvApp.port", value.port)
                .putString("tvApp.version", value.version).putString("tvApp.uuid", value.uuid).putString("tvApp.mac", value.mac)
        }.apply()

    /** LG geliştirici modu için son başarılı uzatma zamanı (ms), TV adresine göre saklanır. */
    fun lgSessionRenewedAt(host: String): Long? {
        val key = LgSessionRenewalPolicy.storageKey(host)
        return if (prefs.contains(key)) prefs.getLong(key, 0L) else null
    }

    fun setLgSessionRenewedAt(host: String, value: Long) {
        prefs.edit().putLong(LgSessionRenewalPolicy.storageKey(host), value).apply()
    }

    fun apiKey(engine: EngineChoice): String? = secrets.get("key." + engine.name)
    fun setApiKey(engine: EngineChoice, key: String?) = secrets.put("key." + engine.name, key?.trim())

    /**
     * Denenmiş anahtarı gizli depoya yazar ve geri okur; Keystore yazamadıysa ya da değer geri okunamadıysa false (kayıt
     * başarılı sayılmaz, Mac'teki Anahtar Zinciri ve Windows'taki şifreli depo kuralıyla aynı).
     */
    fun storeApiKey(engine: EngineChoice, key: String): Boolean {
        val trimmed = key.trim()
        try {
            setApiKey(engine, trimmed)
        } catch (error: Exception) {
            return false
        }
        return apiKey(engine) == trimmed
    }

    private inline fun <reified T : Enum<T>> enumOr(name: String?, fallback: T): T =
        name?.let { runCatching { enumValueOf<T>(it) }.getOrNull() } ?: fallback
}
