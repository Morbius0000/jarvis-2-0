// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.core

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Çeviri motoru. Bloklayarak çevirir (hattın kendi iş parçacığında çağrılır); başarısızsa istisna atar. */
fun interface TextTranslator {
    fun translate(text: String): String

    /** Birbirinden bağımsız metinleri ("ekranı çevir"deki menü satırları, görev yazıları) aynı sırada çevirir. */
    fun translateAll(texts: List<String>): List<String> = texts.map(::translate)

    /** [translateAll] hepsini tek istekte çevirir (yapay zekâ); öyleyse ekran çevirisi parça parça istek göndermez. */
    val translatesTogether: Boolean get() = false

    /**
     * Hat satır başındaki konuşan adını ("PRICE: …") ayırıp çevirmene yalnız cümleyi verir; ad buradan öğrenilir ve
     * sonraki cümlelerin içinde geçince çeviriden korunur (#287).
     */
    fun noteSpeaker(name: String) {}

    /**
     * Diskteki önbellekte duran çevirisi (istek göndermeden); yoksa null. "Ekranı çevir" önbellekteki yazıları çeviri
     * isteğini beklemeden hemen çizer (Mac ve Windows ile aynı).
     */
    fun cachedTranslation(text: String): String? = null
}

/**
 * Gösterilen bir çeviri: nereden geldiği ("paket", "motor" ya da ünlemde [SubtitlePipeline.ORIGINAL]) ve paketse hangi
 * oyunun paketi. Ölçümler (iPhone'daki LineMetrics ile aynı): yazı tanımanın süresi, çevirinin süresi (paketse yok) ve
 * karenin geldiği andan TV'ye gönderildiği ana kadar geçen süre; bilinmeyen değer null.
 */
data class ShownPair(
    val source: String,
    val translation: String,
    val origin: String,
    val packId: String? = null,
    val ocrMs: Int? = null,
    val translationMs: Int? = null,
    val totalMs: Int? = null,
    val displayOnly: Boolean = false,
)

/**
 * Okunan satırlar → kararlılık → paket / çeviri → TV (Windows: SubtitlePipeline.cs, Mac/iPhone: SubtitlePipeline.swift,
 * aynı kurallar). Yazı tanıma çağıranda yapılır; çeviri ayrı bir iş parçacığında sırayla yürür: aynı anda yalnız bir
 * çeviri sürer, en çok [MAX_WAITING] satır sırada bekler; bekleyen satırın uzamış ya da düzelmiş okuması gelirse eskisi
 * sıradan çıkar.
 */
class SubtitlePipeline(
    private val translator: TextTranslator,
    private val sender: SubtitleSender,
    clock: (() -> Long)? = null,
    /** Testlerde çeviri aynı iş parçacığında yapılır. */
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "CouchSubs translate").apply { isDaemon = true } },
) {
    companion object {
        /** [ShownPair.origin]: satır çevrilmeden aslıyla gösterildi (ünlem, [Interjection]). */
        const val ORIGINAL = "aslı"
        const val NATIVE_TURKISH = "Türkçe kaynak"
        /**
         * Aramanın sonucundan sonra süzgecin kullanacağı telefon ve yeni ıska sayısı: bulunduysa o (sayaç sıfırlanır);
         * açık telefon ([shown]) bulunamadıysa [GamePhoneTracker.MISS_GRACE] arama boyunca son yeri kalır, sonra null.
         * Sinan Bey (beta.100, 3418, 3420, 3421): telefon tek aramada ıskalanınca süzgeç o an kapanıyor, gönderinin
         * açıklaması hem balonda hem altyazıda, haber kaynağı ("Weazel News") ve makale satırı altyazıda çıkıyordu. Açık
         * telefon artık izleyicinin toleransıyla tutulur ve son yerinde gevşek doğrulanır ([GamePhoneGeometry.locate] near;
         * Mac/iPhone ve Windows ile aynı).
         */
        /**
         * Doğrulanmamış telefon adayının (sıkı aramada yanları zayıf kalan; [GamePhoneGeometry.Probe.weak]) ekranındaki
         * satırların en çok bekletildiği süre (ms). Sonraki aramada adayın yerinde gevşek doğrulama telefonu bulursa süzgeç
         * telefonu tutar, bulamazsa satırlar süre dolunca altyazıya geçer (#1251: telefon mesajları telefon bulunana dek
         * altyazı gibi çevriliyordu; Mac/iPhone ve Windows ile aynı).
         */
        const val CANDIDATE_HOLD_MS = 1500L

        /**
         * Aramadan sonra doğrulanmamış telefon adayı ve ilk görüldüğü an: aday yoksa null; önceki adayın yakınındaysa ilk
         * görüldüğü an korunur (bekletme süresi uzamaz), değilse şimdi başlar.
         */
        fun candidate(weak: ScreenPhoneCard.Handset?, previous: ScreenPhoneCard.Handset?, since: Long,
                      now: Long): Pair<ScreenPhoneCard.Handset?, Long> {
            if (weak == null) return null to 0L
            fun region(box: TextBox) = CropRegion(box.top, box.bottom, box.left, box.right)
            val same = previous != null && region(weak.bounds).isClose(region(previous.bounds), 0.035)
            return weak to if (same && now >= since) since else now
        }

        /** Doğrulanmamış adayın satırları hâlâ bekletilir mi ([CANDIDATE_HOLD_MS]). */
        fun holdsCandidate(candidate: ScreenPhoneCard.Handset?, since: Long, now: Long): Boolean =
            candidate != null && now >= since && now - since < CANDIDATE_HOLD_MS

        /**
         * [glowing]: açık telefon son yerinde ekran ışığıyla tutuluyor ([PhoneGlowKeeper], #1443): telefon bırakılmaz,
         * ıskalar [GamePhoneTracker.MISS_GRACE]'te durur; ışık tutmayınca (süre doldu, telefon indirildi) ilk ıskada kalkar
         * (izleyiciyle aynı süre).
         */
        fun heldPhone(found: ScreenPhoneCard.Handset?, shown: ScreenPhoneCard.Handset?,
                      misses: Int, glowing: Boolean = false): Pair<ScreenPhoneCard.Handset?, Int> {
            if (found != null) return found to 0
            if (shown != null && glowing) return shown to minOf(misses + 1, GamePhoneTracker.MISS_GRACE)
            if (shown == null || misses >= GamePhoneTracker.MISS_GRACE) return null to 0
            return shown to misses + 1
        }

        /**
         * Satır ekrandan bundan uzun süre önce kalktıysa geç gelen çevirisi gösterilmez (sonraki sahnenin üstüne düşmesin).
         * Yavaş çeviride (ücretsiz motor, zayıf işlemci) art arda gelen satırların çevirisi satır kalktıktan bir iki saniye
         * sonra gelir; sınır 1 sn iken üç satırlık konuşmanın yalnız ilki görünüyordu. Süre satırın kalktığı andan, satır
         * sırada beklediyse çevirisinin başladığı andan sayılır: önceki satırların çevirisini bekleyen satır sıranın
         * gecikmesi yüzünden atılmaz.
         */
        const val LATE_RESULT_MS = 2500
        /**
         * Arkasından yeni satır gelmiş (konuşma sürüyor) satırın geç gelen çevirisi bu süreye kadar yine gösterilir; yeni
         * satır onun ardından gider, sıra bozulmaz. Daha eskisi hiçbir zaman gösterilmez. GitHub #893: yapay zekâ çevirisi
         * satır başına bir iki saniye sürüyor; art arda gelen satırların ilki yenisi geldikten 2,5 sn sonra çevrilince
         * atılıyor ya da yarıda bırakılıyordu, bazı satırlar TV'ye hiç gitmiyordu (ücretsiz motorda olmuyordu).
         */
        const val QUEUED_LATE_RESULT_MS = 8000
        /** Çeviri sürerken sırada en çok bu kadar satır bekler; daha eskisi atlanır (kuyruk konuşma hızıyla büyümesin). */
        const val MAX_WAITING = 4
        private const val REMEMBERED_PAIRS = 8
        /**
         * Bozuk okunan (OCR izi taşıyan) ve pakette bulunmayan satır en çok bu kadar bekletilir: aynı satırın düzgün
         * okuması gelirse o çevrilir (Windows: PackWaitMs).
         */
        const val PACK_WAIT_MS = 800
        /**
         * Temiz ama yarım olabilecek satırın (küçük harfle başlıyor ya da cümle sonu işareti yok) bekleme süresi. Telefon
         * yarım okumayı ("Get Franklin close to the") hemen çevirmene gönderiyordu; çeviri bilgisayardakinden kötü
         * görünüyordu (Windows: CleanWaitMs).
         */
        const val CLEAN_WAIT_MS = 300
        /** Ayarlardaki bekleme kaydırıcılarının üst sınırı ve hatta uygulanan en uzun bekleme (ms). */
        const val WAIT_SLIDER_MAX_MS = 1000
        const val MAX_WAIT_MS = 2000
        /** Çevrilen satırın daha iyi olmayan yeniden okuması bu süre içinde yeni satır sayılmaz. */
        const val REREAD_WITHIN_MS = 4000
        /**
         * Aynı yerde bu süre içinde gelen bozuk okunuş ([Rereads.isMisreadVariant]) az önce çevrilen satırın okunuşudur
         * (Mac/iPhone: misreadVariantMs, Windows: MisreadVariantMs).
         */
        const val MISREAD_VARIANT_MS = 2000

        /**
         * Bu süre içinde aynı yerde gelen, az önce çevrilen adlı satırın adı düşmüş okunuşu ([isShortenedReread]) yeni satır
         * değildir (Windows: ShortenedRereadMs, Mac/iPhone: shortenedRereadMs).
         */
        const val SHORTENED_REREAD_MS = 3000

        /** Satır ekrandan kalktıktan sonra gelen çevirinin TV'de kalacağı süre (TV uygulamasıyla aynı kural). */
        fun readingTime(text: String) = minOf(8000, 2000 + text.length * 60)

        /** Gecikme dökümünün aşama adları (Mac/iPhone ve Windows aynı). */
        const val STAGE_FRAME_GAP = "kare aralığı"
        const val STAGE_OCR = "yazı tanıma"
        const val STAGE_SETTLE = "kararlılık"
        const val STAGE_HOLD = "okuma+bekletme"
        const val STAGE_QUEUE = "çeviri sırası"
        const val STAGE_ENGINE = "çeviri"
        const val STAGE_TOTAL = "ilk okumadan TV'ye"
    }

    /**
     * [firstSeenAt]: satırın (kararlayıcının adayının) ilk okunduğu karenin geldiği an; [enqueuedAt]: çeviri sırasına
     * (ya da pakete) verildiği an. Canlı ses süresi ilk görülen kareden, kare zamanı yoksa sıra girişinden başlar.
     */
    private class Request(source: String, val number: Int, val box: TextBox?, val session: Int,
                          val capturedAt: Long? = null, val ocrMs: Int? = null, val firstSeenAt: Long? = null,
                          val enqueuedAt: Long = 0, val liveSpeech: Boolean = false) {
        val traceId = if (liveSpeech) DubEvents.next() else 0L
        init {
            if (liveSpeech) DubEvents.log("live_detected", traceId, ms = ocrMs?.toLong() ?: 0L)
        }
        var preparedSpeech: List<SpokenLine>? = null
        /** Ad sonradan okunursa ([nameRead]) adlı okumaya döner; çeviriye giden cümle aynı kalır. */
        @Volatile var source = source
        /** Baştaki konuşan adı ("ARTHUR: …"); çeviriye yalnız cümle gider. */
        @Volatile var prefix = SpeakerPrefix.split(source)
        @Volatile var leftAt: Long? = null
        /** Çevirisinin başladığı an (sırada bekliyorsa null). */
        @Volatile var startedAt: Long? = null
        /** Yerine aynı cümlenin uzamış okuması geldi (daktilo efekti); çevirisi gösterilmez. */
        @Volatile var superseded = false
        /**
         * Mevcut gösterim kurallarına göre elendi (daha yeni satır gösterildi ya da süresi doldu); iptali dinlemeyen
         * motorun sonucu da gösterilmez.
         */
        @Volatile var abandoned = false
        /**
         * Üstteki satırlar az önce tek başına gösterildi, alttakiler başka konuşanın sözü ([LateReply]): iki parça ayrı
         * çevrilir. Değer üstteki satır sayısıdır.
         */
        @Volatile var replyAt: Int? = null
        /** Önceki kartın süren cümlesi ([CardContinuation]): çeviriye bu satırın önüne eklenip birlikte gider. */
        @Volatile var leadIn: String? = null
    }

    private data class Pair3(val number: Int, val source: String, val translation: String?)

    /** Bekletilen okuma: kaynak, yer, bekletilmeye başlandığı an, en çok bekleme, puanı, ilk okunduğu kare. */
    private data class Held(val source: String, val box: TextBox?, val since: Long, val wait: Int, val score: Int,
                            val capturedAt: Long?, val ocrMs: Int?, val firstSeenAt: Long? = null)

    /** Son çevrilen (motora ya da pakete giden) okuma, puanı ve zamanı. */
    private data class Sent(val source: String, val score: Int, val at: Long)

    private val lock = Any()
    private val now: () -> Long = clock ?: monotonicClock
    /**
     * Gösterilen çeviriler: karede okunan kendi altyazımız (OBS Program projektörü) yeni satır sayılmaz (bkz.
     * [OwnSubtitles]). Telefonda OBS yolu yoktur; süzgeç Mac/Windows ile aynı kalsın diye burada da çalışır.
     */
    val own = OwnSubtitles(now)
    /** Günlüğe yazılmış son kendi altyazısı (her karede yeniden yazılmasın). */
    private var loggedOwn: String? = null
    /** Günlüğe yazılmış son telefon yazısı (her karede yeniden yazılmasın). */
    private var loggedPhone: String? = null
    /** Son gönderilen çevirinin İngilizce satırının yeri. */
    private var lastSentBox: TextBox? = null
    private val stabilizer = SubtitleStabilizer(clock = now)
    /** Konuşma değişirken sabit duran görev/HUD satırları (GTA 6). */
    private val stickyRows = StickyRows()
    /** Tuş ipucu sayılmış yazılar; simgesiz okunuşları da çevrilmez (#1576). Hat sıfırlanınca unutulmaz. */
    private val learnedPrompts = LearnedPrompts()
    /** Günlüğe son yazılan, hatırlanan ipucu diye atılan satır (her karede yinelenmesin). */
    private var loggedLearnedPrompt = ""
    /**
     * Çeviriye giden satırlardan öğrenilen konuşan adları; bozuk okunan etiket bilinen ada düzeltilir ya da atılır
     * ([SpeakerLabels], #1735). Hat sıfırlanınca unutulmaz.
     */
    private val speakerLabels = SpeakerLabels()
    /** Günlüğe son yazılan etiket onarımı (her karede yinelenmesin). */
    private var loggedLabelFix = ""
    /** Kamerayla kayan yazı (plaka, tabela) altyazı alanına girse de altyazı sayılmaz ([SceneMotion]). */
    private val sceneMotion = SceneMotion()
    /** Az önce sahne yazısı sayılıp atılan satırın başka okunuşu altyazı olmaz ([SceneTextMemory], #1411). */
    private val sceneMemory = SceneTextMemory()
    /** Bu oturumda kesin altyazının okunduğu yükseklikler: oradaki kısa satır sahne yazısı sayılmaz ([SceneText]). */
    private val subtitleBand = SubtitleBand()
    /** Oyunun altyazısı koyu yazı mı (açık zemindeki koyu yazı kuralı o oturumda kapanır, [InkTone]; GitHub #1124). */
    private val darkInkStyle = DarkInkStyle()
    /**
     * Oyunun altyazısı bilinen açık renkli yazı (GTA 6; hizmet oyun değişince ayarlar): açık zemindeki koyu yazı kuralı
     * ([InkTone]) oturumda kapanmaz; telefon bulunamasa da sohbet balonları altyazı olmaz ([DarkInkStyle.lightInk]).
     */
    @Volatile var lightInkGame = false
    /** Günlüğe yazılmış son sahne yazıları (her karede yeniden yazılmasın). */
    private val loggedSceneText = ArrayDeque<String>()
    /**
     * Karara bağlanmış (atılan ya da gösterilen) satırlar, ekranda durdukça ([SettledText]): zaten hedef dilde olan
     * bloğun bozuk okunmuş parçası çevrilmez, aynı satır değişmeyen ekranda yeniden işlenmez.
     */
    private val settled = SettledText()
    /** Son günlüğe yazılan sabit blok ([logStale]; aynı bant her karede yazılmasın). */
    private var loggedStale = ""

    /** Altyazı günlüğü (Mac/iPhone `onLog`, Windows `Log`): şimdilik sahne yazısı sayılıp atılan bloklar. */
    var onLog: ((String) -> Unit)? = null
    /**
     * Altyazı alanında konuşan adıyla başlayan bir satır okundu (her okumada) ya da altyazı alanından okunan konuşma
     * satırı ([SilenceWatch.isSpokenLine], adı olmasa da) çevrilip gönderiliyor. Hizmet ekran yazısı bulucusuna bildirir
     * ([ScreenTextDetector.noteDialogue]): konuşma sürerken menü sayılmaz (#1240). Mac/iPhone ve Windows aynı.
     */
    @Volatile var onDialogue: (() -> Unit)? = null

    /**
     * Altyazı alanında menünün geçmiş listesi okundu ([Reading.isHistoryList]; her okumada). Uygulama ekran yazısı
     * dedektörüne ([ScreenTextDetector.noteList]) ve menü göndericisine ([MenuHeldSender.forget]) bildirir: liste ekranda
     * durdukça menü sürer, listeden bekletilen satır menü kapanınca altyazı olarak gönderilmez. Mac/iPhone ve Windows aynı.
     */
    @Volatile var onList: (() -> Unit)? = null
    /**
     * Doğruysa bu karede okunan blok [echo]'ya kaydedilmez: ekranda menü var, altyazı bekletiliyor; okunan menü satırları
     * altyazı sayılmaz (yoksa menünün kendi çevirisi metin eşleşmesiyle atılırdı). Windows: EchoPaused.
     */
    @Volatile var echoPaused: (() -> Boolean)? = null

    /**
     * Altyazı alanında yazı çıkmayan sürenin tanısı ([QuietReads]); sessizlik [QuietReads.REPORT_AFTER_MS] sürerse nedeni
     * (okunmadı mı, boş mu okundu, süzgeçte mi kaldı, hata mı) günlüğe yazılır (Mac, iPhone, Windows ile aynı).
     */
    private var quiet = QuietReads(now())

    /**
     * Ekranda menü var (otomatik ekran yazısı menü durumunda): bu karenin altyazısı gönderilmez, bekletilir
     * ([MenuHeldSender]). Sessizlik özetinde sayılır. Eskiden bu atlama günlüğe
     * hiç yazılmıyordu: Mac'te (beta.80, PS5, GTA 6) ekranda diyalog varken altyazı günlüğüne dakikalarca hiçbir satır
     * düşmüyor, okunmadığı mı, boş mu okunduğu mu anlaşılmıyordu.
     */
    fun skipForMenu() {
        // Geçiş günlüğe hizmette yazılır (TranslationService); burada yalnız sessizlik özetine sayılır.
        val message = synchronized(lock) {
            quiet.menu++
            quietReport()
        }
        message?.let { onLog?.invoke(it) }
    }

    /** Altyazı okuması hata verdi (zaman aşımı dahil); kare boş sayılır, hata sessizlik özetine yazılır. */
    fun noteReadFailure(error: Throwable) {
        val message = synchronized(lock) {
            quiet.frames++
            quiet.reads++
            quiet.failures++
            quiet.lastError = error.message ?: error.javaClass.simpleName
            quietReport()
        }
        message?.let { onLog?.invoke(it) }
    }

    /** Kilit altında: `REPORT_AFTER_MS`'dir yazı çıkmadıysa özet döner, sayaç yeniden başlar. */
    private fun quietReport(): String? {
        val time = now()
        if (time - quiet.since < QuietReads.REPORT_AFTER_MS) return null
        return quiet.summary(time).also { quiet = QuietReads(time) }
    }

    /** Uzun süredir değişmeyen ortalı blok (haber bandı) yeni beliren bloğun yanında altyazı sayılmadı (GitHub #933). */
    private fun logStale(texts: List<String>) {
        if (texts.isNotEmpty()) countReject("sabit blok (${Reading.STALE_MS / 1000} sn değişmeyen)")
        val key = texts.joinToString("\n")
        if (key == loggedStale) return
        loggedStale = key
        if (texts.isEmpty()) return
        val excerpt = key.replace('\n', ' ').let { if (it.length > 120) it.take(120) + "…" else it }
        onLog?.invoke("sabit blok atlandı: \"$excerpt\" ${Reading.STALE_MS / 1000} sn'dir değişmiyor, yanında yeni ortalı blok var")
    }

    /**
     * Sahne yazısı sayılıp atılan blok günlüğe nedeniyle bir kez yazılır (GitHub #822). Her eleme nedeniyle sayılır
     * ([RejectTally]): satır sonunda o nedenin sayısı, dakikada bir neden başına özet.
     */
    private fun logSceneText(text: String, reason: String) {
        val key = "$text|$reason"
        val fresh = key !in loggedSceneText
        if (fresh) {
            loggedSceneText.addLast(key)
            if (loggedSceneText.size > 20) loggedSceneText.removeFirst()
        }
        val excerpt = text.replace('\n', ' ').let { if (it.length > 120) it.take(120) + "…" else it }
        val line = if (fresh) "sahne yazısı: \"$excerpt\" altyazı sayılmadı ($reason)" else null
        for (entry in rejects.note(reason, line, now())) onLog?.invoke(entry)
    }

    /** Kendi satırı ayrıca yazılan eleme (telefon, sabit blok) yalnız sayılır ([RejectTally]). */
    private fun countReject(reason: String) {
        for (entry in rejects.note(reason, null, now())) onLog?.invoke(entry)
    }

    /** Altyazı sayılmayan satırların neden başına sayacı ([RejectTally]; beta.103 kaçan altyazı). */
    private val rejects = RejectTally()
    private val mission = MissionLine()
    /** Görev kutusunda tutulan satır günlüğe bir kez yazıldı (görev kalkınca yeniden). */
    private var missionClaimLogged = false
    /** TV'ye son bildirilen görev satırı yeri ([MissionLine.clearance]). */
    private var sentClearance: TextBox? = null
    /** Düşürülen ya da bekletilen satırın nedeni, sınırlı ve tekrarsız ([DropLog]). */
    private val drops = DropLog(now)
    /** Bozuk okunduğu için çeviriye gönderilmeyen satırların günlüğü, seyreltilmiş ([ReadPlausibility.Log]; GitHub #1293). */
    private val implausibleLog = ReadPlausibility.Log(now)
    /** Kararlayıcının son "çevir" dediği satır: bozuk okuma reddedilince kararlayıcı onu gönderilmemiş sayar, satır yeniden okunur. */
    private var stabilizerSource = ""
    /** Son reddedilen bozuk okuma (ekranda kaldıkça her karede yeniden pakette aranmasın). */
    private var lastImplausible = ""

    /**
     * Görev satırının bölgesi değişti (null: görev kalktı). Görev altyazıya girmez; bölgesi "auto-mission" ek alanı olarak
     * kendi yerinde ve özgün stilinde gösterilir (bkz. [MissionLine]).
     */
    @Volatile var onMissionChanged: ((CropRegion?) -> Unit)? = null
    private val notices = ScreenNotices()

    /**
     * Ekranın kenarındaki bildirim kartlarının alanları değişti (boş: hiç yok). Bildirim altyazıya girmez; alanları
     * "auto-notice-<n>" ek alanı olarak kendi yerinde ve özgün stilinde gösterilir (bkz. [ScreenNotices]).
     */
    @Volatile var onNoticesChanged: ((List<ExtraArea>) -> Unit)? = null
    /**
     * Altyazının son okunan satırları ve alanı; ekran yazısı okuyucuları bunlarla altyazıyı dışlar (bkz. [SubtitleEcho]).
     * Uygulama [SubtitleEcho.shared] verir.
     */
    @Volatile var echo: SubtitleEcho? = null
        set(value) {
            field = value
            value?.own = own
        }
    private var lastRequested = 0
    private var lastShown = 0
    private var inFlight: Request? = null
    /** Çevirmenin şu an çalıştığı istek ve onu çalıştıran iş parçacığı (iptal için kesilir); çeviri sürmüyorsa null. */
    private var translating: Request? = null
    private var worker: Thread? = null
    private val waiting = mutableListOf<Request>()
    /** Son gösterilen satırın kaynağı: yeni satır onun düzelmiş okumasıysa TV yerine koyar. */
    private var lastShownSource: String? = null
    private var lineOnScreen: Int? = null
    private val pairs = mutableListOf<Pair3>()
    private var session = 0
    /** İşlenen karenin geldiği an (hattın saatiyle) ve okumasının süresi; ölçüm satırı için. */
    private var frameAt: Long? = null
    private var frameOcrMs: Int? = null
    /** Bu karede doğrulanan satırın ilk okunduğu karenin geldiği an (gecikme dökümü). */
    private var frameFirstSeen: Long? = null

    /**
     * Altyazının gecikme dökümü ([StageTiming]): kare aralığı, yazı tanıma, kararlılık beklemesi (satırın ilk okunduğu
     * kareden doğrulandığı kareye), okuma ve bekletme (doğrulanan kareden çeviri sırasına), çeviri sırası, çeviri ve
     * toplam (ilk okumadan TV'ye). 30 sn'de bir [onTiming]'e tek satır: kullanıcı "gecikme var" dediğinde gecikmenin hangi
     * aşamada biriktiği günlükte görünsün (beta-104). Mac/iPhone ve Windows aynı adlar.
     */
    val timing = StageTiming()
    /** [timing] satırı (uygulama altyazı günlüğüne yazar; [onLog]'dan ayrı). */
    @Volatile var onTiming: ((String) -> Unit)? = null

    /**
     * Altyazı satırlarının kaynağı (paket, önbellek, sözlük, aslı, motor) 30 sn'de bir tek satır ([TranslationSources];
     * CS-UPX35S). Uygulama kalıcı günlüğe yazar. Mac/iPhone ve Windows'ta aynı satır altyazı günlüğüne gider.
     */
    @Volatile var onSourceSummary: ((String) -> Unit)? = null
    private val sources = TranslationSources()

    /** Paketlerin neden kullanılmadığı ([PackLogSummary.unusedReason]); kaynak özetinde paket 0 iken bir kez yazılır. */
    var packsUnusedReason: String?
        get() = sources.packsUnused
        set(value) { sources.packsUnused = value }

    /** Gösterilen satırı kaynak özetine sayar; pencere dolduysa özet satırı yazılır. */
    private fun countSource(origin: String, engine: String?, source: String) {
        sources.record(origin, engine, source, now())?.let { line -> onSourceSummary?.invoke(line) }
    }
    /** Kararlayıcının son adayının başladığı an ve o adayın ilk okunduğu karenin geldiği an. */
    private var stabilizerSince = Long.MIN_VALUE
    private var candidateSeenAt = 0L
    private var lastCapturedAt: Long? = null

    private fun stage(name: String, ms: Long) = timing.add(name, maxOf(0L, ms) * 1_000_000L)

    /** TV'ye giden satırın aşama süreleri (lock tutulurken çağrılır). */
    private fun measureStages(request: Request, started: Long?, finished: Long?) {
        val captured = request.capturedAt ?: return
        val first = minOf(request.firstSeenAt ?: captured, captured)
        stage(STAGE_SETTLE, captured - first)
        stage(STAGE_HOLD, request.enqueuedAt - captured)
        if (started != null && finished != null) {
            stage(STAGE_QUEUE, started - request.enqueuedAt)
            stage(STAGE_ENGINE, finished - started)
        }
        stage(STAGE_TOTAL, now() - first)
    }
    private var held: Held? = null
    private var lastSent: Sent? = null
    /** Çeviriye verilen son kart (önceki kartla birleştiyse birleşmiş cümlesiyle) ve zamanı ([CardContinuation]). */
    private var lastCard: kotlin.Pair<String, Long>? = null
    private var lastClearAt = Long.MIN_VALUE

    /**
     * Yarım ya da bozuk okuma kısa süre bekletilip aynı satırın en iyi okuması mı çevrilsin (Windows'ta yazım denetimiyle
     * açık). Telefon uygulaması açar; kapalıyken her kararlı okuma hemen çevrilir.
     */
    @Volatile var holdReadings = false
    @Volatile var rapidDubbingQueue: () -> Boolean = { false }
    @Volatile internal var dubbingLatency: (() -> StageTiming)? = null
    @Volatile internal var onPrepareSpeech: ((List<SpokenLine>) -> Unit)? = null
    @Volatile internal var onSpeechDrop: ((String, Int) -> Unit)? = null
    @Volatile var onDubbingTranslationDrop: ((Int) -> Unit)? = null
    /**
     * "Yalnızca Oyun Paketi" (#1431, [PackOnlyMode]): pakette eşleşmeyen okuma motora gitmez, bekletilmez; ekrandaki
     * altyazı temizlenir. Altyazı bölgesine düşen tabela ve menü satırları diyalog arasında görünmesin. Sessizlik bekçisi
     * de satır göndermez. Her okumada sorulur (ayar oturum sırasında değişebilir). Mac/iPhone (packOnly) ve Windows aynı.
     */
    @Volatile var packOnly: () -> Boolean = { false }
    /** Bozuk okumanın bekleme süresi (0: beklenmez); testler değiştirir. */
    @Volatile var packWait = PACK_WAIT_MS
    /** Yarım olabilecek temiz okumanın bekleme süresi (0: beklenmez); testler değiştirir. */
    @Volatile var cleanWait = CLEAN_WAIT_MS

    /**
     * Ayarlardaki "Bozuk okunan satır için bekleme" ve "Yarım okunan satır için bekleme" sürelerini uygular (Windows
     * ApplyWaits, Mac/iPhone applyWaits ile aynı sınırlar: 0–2 sn). Hat yeniden kurulmaz.
     */
    fun applyWaits(misreadMs: Int, partialMs: Int) {
        packWait = misreadMs.coerceIn(0, MAX_WAIT_MS)
        cleanWait = partialMs.coerceIn(0, MAX_WAIT_MS)
    }

    private fun totalMs(request: Request): Int? = request.capturedAt?.let { maxOf(0, (now() - it).toInt()) }

    /** Oyun paketi: kararlı satırın hazır Türkçesi (yoksa null). Motordan önce bakılır. */
    @Volatile var packLookup: ((String) -> PackMatch?)? = null
    /** Konuşan adı ("ARTHUR: …") TV'ye giden çeviride gösterilir; kapalıysa yalnız cümle gider (her satırda sorulur). */
    @Volatile var showSpeakerNames: () -> Boolean = { true }
    /** Hedef dil Türkçe: yüksek güvenle Türkçe olan satır ([TurkishText.isSure]) çevirmene gönderilmez (#289). */
    @Volatile var skipsTurkish = true
    var nativeTurkish: () -> Boolean = { false }
    var publishesTurkishSource = false
    /** Hiçbir pakette bulunmayan kararlı satır (ortak havuz için). */
    @Volatile var onPackMissed: ((String) -> Unit)? = null
    /** Altyazı alanında okunan blok sahne yazısı sayılıp atıldı (nedeni; [GamePhoneHint], Mac/iPhone ve Windows ile aynı). */
    @Volatile var onSceneTextDropped: ((String) -> Unit)? = null
    /** Yeni çeviri gösterilince. */
    @Volatile var liveSpeechEnabled: () -> Boolean = { false }
    /** Called in request order under the pipeline lock. The receiver only enqueues work. */
    @Volatile var onLiveSpeech: ((List<SpokenLine>, Long) -> Unit)? = null
    private var lastSpoken: Request? = null

    @Volatile var onPairShown: ((ShownPair) -> Unit)? = null
    /** Her çeviri denemesinden sonra (başarılıysa null). */
    @Volatile var onTranslationResult: ((Throwable?) -> Unit)? = null

    var packHits = 0
        private set

    /** Günlüğe yazılmış son bildirim kartı (her karede yeniden yazılmasın). */
    private var loggedCard = ""

    /** Bulunan bildirim kartları günlüğe (yazısı değişince bir kez): yazısı, karedeki yeri ve altyazı sayılmadığı. */
    private fun logCards(cards: List<Pair<Reading, TextBox>>) {
        val line = cards.joinToString("; ") { (block, card) ->
            "\"${excerpt(block.lines.joinToString(" / ") { it.text })}\" sağda açık kart (" +
                String.format(java.util.Locale.ROOT, "x %.2f-%.2f, y %.2f-%.2f", card.left, card.right, card.top, card.bottom) + ")"
        }
        val fresh = synchronized(lock) { (line != loggedCard).also { loggedCard = line } }
        if (fresh && line.isNotEmpty()) onLog?.invoke("bildirim kartı: $line, altyazı sayılmadı; kart kendi yerinde çevrilecek")
    }

    /**
     * Bir karenin okuması ve okunan alanın karedeki yeri. [signature]: bölgenin izi ([RegionSignature.of]); okuma boş
     * dönse de satırın yeri değişmediyse satır silinmez (parlak zemin). [darkInk]: okunan alanın görüntüsünde satır kutusu
     * açık zeminde koyu yazı mı ([InkTone.sampler]; kâğıt ilan altyazı değildir, GitHub #1124). [packageLook]: satırın
     * görünüşü ([PackageText.sampler]; ürün/ambalaj yazısı altyazı değildir). [unconfirmed]: [phone] doğrulanmamış aday
     * ([CANDIDATE_HOLD_MS]); ekranındaki satırlar yine altyazı sayılmaz, günlükte "telefon adayı" yazılır. [noticeCard]:
     * GTA 6'nın sağ alttaki bildirim kartının karedeki yeri ([NoticeCard.sampler]; blok kutusu karede); verilirse kart
     * blokları sahne yazısı süzgeçlerinden önce ayrılır, kartın tamamı "auto-notice-<n>" olur (#1443). Uygulama oyun GTA 6
     * iken ve ekran yazısı ya da telefon çevirisi açıkken verir (Mac/iPhone ve Windows: findsNoticeCards).
     */
    fun process(raw: Reading, area: TextBox, signature: ByteArray? = null, capturedAt: Long? = null, ocrMs: Int? = null,
                phone: ScreenPhoneCard.Handset? = null, reused: Boolean = false, darkInk: ((TextBox) -> Boolean)? = null,
                packageLook: ((TextBox, List<TextBox>) -> PackageText.Look?)? = null, unconfirmed: Boolean = false,
                noticeCard: ((TextBox) -> TextBox?)? = null,
                rapidDialogue: Boolean = false) {
        frameAt = capturedAt
        frameOcrMs = ocrMs
        synchronized(lock) {
            quiet.frames++
            if (!reused) {
                quiet.reads++
                if (raw.lines.isEmpty()) quiet.empty++
                if (ocrMs != null) stage(STAGE_OCR, ocrMs.toLong())
            }
            // Değişmeyen ekranda kare gelmez; uzun boşluklar kare aralığı sayılmaz.
            val captured = capturedAt ?: now()
            lastCapturedAt?.let { previous -> if (captured > previous && captured - previous <= 2000) stage(STAGE_FRAME_GAP, captured - previous) }
            lastCapturedAt = captured
        }
        // Kumanda ipuçları ve yazı tanıma çöpleri çevrilmez; yalnız altyazı bloğu çevrilir.
        // Konuşma değişirken sabit duran görev/HUD satırı ("Get in the sea plane", GTA 6) altyazı bloğuna katılmaz.
        // Karede kendi altyazımız (OBS Program projektörü, CouchSubs'ın OBS katmanı) varsa okunmaz (bkz. [OwnSubtitles]).
        var (seen, ownLines) = own.split(raw, area)
        // Karede açık GTA 6 telefonunun ekranındaki satırlar altyazı değildir ([ScreenPhoneCard.holds]); telefonun çevirisi
        // kendi yerindedir. Kullanıcı bildirimleri (X, beta.79): telefonun alt kısmındaki mesajlar (telefon ortaya yakın
        // tutulunca bütün sohbet) altyazı sanılıp ekranın ortasında tek uzun satır olarak çevriliyordu (Mac, Windows ile aynı).
        if (phone != null) {
            val kept = seen.lines.filter { line ->
                line.box?.let {
                    val placed = it.placedIn(area)
                    !(if (unconfirmed) ScreenPhoneCard.holdsUnconfirmed(line.text, placed, phone) else ScreenPhoneCard.holds(placed, phone))
                } ?: true
            }
            if (kept.size < seen.lines.size) {
                val text = seen.lines.filter { it !in kept }.joinToString(" ") { it.text }
                val fresh = synchronized(lock) {
                    if (!unconfirmed) {
                        sceneMemory.remember(seen.lines.filter { it !in kept }.map { it.text }, SceneTextMemory.PHONE_REASON, now())
                    }
                    (text != loggedPhone).also { loggedPhone = text }
                }
                val excerpt = if (text.length > 120) text.take(120) + "…" else text
                if (fresh) onLog?.invoke(
                    if (unconfirmed) "telefon adayı: \"$excerpt\" telefon doğrulanana dek bekletildi, altyazı sayılmadı"
                    else "telefon yazısı: \"$excerpt\" telefonun ekranında, altyazı sayılmadı")
                seen = Reading(kept)
                countReject(if (unconfirmed) "telefon adayı bekletti" else "telefon yazısı")
            }
        }
        if (ownLines.isNotEmpty()) {
            val fresh = synchronized(lock) { (ownLines[0].text != loggedOwn).also { loggedOwn = ownLines[0].text } }
            val excerpt = ownLines.joinToString(" ") { it.text }.let { if (it.length > 120) it.take(120) + "…" else it }
            if (fresh) onLog?.invoke("kendi altyazısı: \"$excerpt\" karede okundu, " +
                "yok sayıldı (görüntü kaynağı CouchSubs'ın OBS katmanını da içeriyor; OBS'te Kaynak projektörünü seçin)")
        }
        var rows = repairingSpeakerLabels(learnedPrompts.filter(seen).withLatinLetters().withoutOcrNoise()
            .joiningRows().withoutLeadingMarks().withoutRepeatedNames())
        for (prompt in learnedPrompts.removed) {
            if (prompt == loggedLearnedPrompt) continue
            loggedLearnedPrompt = prompt
            onLog?.invoke("tuş ipucu: \"${excerpt(prompt)}\" daha önce tuş ipucu sayılan yazının simgesiz okunuşu, çevrilmiyor")
        }
        for (action in learnedPrompts.removedActions) {
            if (action == loggedLearnedPrompt) continue
            loggedLearnedPrompt = action
            onLog?.invoke("tuş ipucu: \"${excerpt(action)}\" yalnız menü tuş çubuğu eylemi, çevrilmiyor")
        }
        // Sağ alttaki bildirim kartı (#1443) görev/HUD, sahne yazısı ve koyu yazı (kâğıt/tabela) süzgeçlerinden önce
        // ayrılır: altyazı alanı kartı kesse de kartın tamamı kendi yerinde çevrilir ([NoticeCard]).
        var cards: List<Pair<Reading, TextBox>> = emptyList()
        if (noticeCard != null) {
            val split = NoticeCard.split(rows, area, noticeCard)
            rows = split.kept
            cards = split.cards
            logCards(cards)
            // Kartı henüz bulunamayan sağ kenar bloğu (kayan uzun mesaj, karanlık sahne) da altyazı değildir (#1443). "Tam
            // ekran" alanda kenar bloğu zaten altyazıya girmez, kenar bildirimi olarak izlenir ([ScreenNotices]).
            if (!ScreenNotices.isWholeScreen(area)) {
                val side = NoticeCard.withoutSide(rows, area)
                rows = side.kept
                if (side.side.isNotEmpty()) synchronized(lock) { for (block in side.side) logSceneText(block.text, NoticeCard.SIDE_REASON) }
            }
        }
        // Menünün geçmiş listesi ([Reading.isHistoryList]; sabit satır süzgecinden önce: liste bir satır kayınca yalnız yeni
        // satır "sabit değil" kalıp altyazı seçiliyordu): hiçbir satırı altyazı olmaz, konuşan adlı satırı menü durumunu
        // bitirmez, bekçi de listeden satır çevirmez.
        val listed = rows.isHistoryList
        if (listed) onList?.invoke()
        var missionChanged = false
        var missionRegion: CropRegion? = null
        var clearanceChanged = false
        var clearance: TextBox? = null
        var noticesChanged = false
        var noticeAreas: List<ExtraArea> = emptyList()
        var filteredRows = Reading(emptyList())
        val reading = synchronized(lock) {
            // Görev sayılmış satır (kendi kutusunda gösteriliyor) tek başına kalsa ya da ıskadan sonra dönse de altyazı olmaz
            // ([MissionLine.claim]); görev satırı olarak görülmüş sayılır.
            val (unclaimed, claimed) = mission.claim(rows, area)
            if (claimed.isNotEmpty() && !missionClaimLogged) {
                missionClaimLogged = true
                onLog?.invoke("görev satırı: \"${excerpt(claimed.joinToString(" ") { it.text })}\" görev kutusunda kalıyor, altyazı sayılmadı")
            } else if (claimed.isEmpty() && mission.region == null) {
                missionClaimLogged = false
            }
            // Kamerayla kayan yazı (plaka, tabela, dükkân adı) altyazı değildir ([SceneMotion], GitHub #1259).
            val moving = sceneMotion.filter(stickyRows.filter(unclaimed, now()), area, now())
            for (line in sceneMotion.removed) logSceneText(line.text, SceneMotion.REASON)
            // Hareketsiz ürün/ambalaj yazısı (bira kutusu, süt kartonu) altyazı değildir ([PackageText], Sinan Bey beta.101).
            val (filtered, packaged) = PackageText.filter(moving, area, packageLook)
            for (line in packaged) logSceneText(line.text, PackageText.REASON)
            // Az önce sahne yazısı (plaka, tabela, telefon mesajı) sayılıp atılan satırın başka okunuşu ([SceneTextMemory], #1411).
            // Satırlarının çoğu böyle çıkarılan bloğun (tabela, kitap kapağı, telefon sohbeti) kalan satırı da çıkarılır;
            // konuşan adlı satır ve altyazının okunduğu yükseklik hariç ([SceneTextMemory.leftovers]).
            val remembered = sceneMemory.filter(filtered, now(), area, subtitleBand)
            for ((line, first) in sceneMemory.removed) logSceneText(line.text, "${SceneTextMemory.REASON} ($first)")
            for ((line, first) in sceneMemory.leftovers) logSceneText(line.text, "${SceneTextMemory.BLOCK_REASON} ($first)")
            filteredRows = filtered
            if (mission.observe(stickyRows.removed + claimed, area, now())) {
                missionChanged = true
                missionRegion = mission.region
            }
            clearance = mission.clearance
            if (clearance != sentClearance) {
                clearanceChanged = true
                if ((clearance == null) != (sentClearance == null)) onLog?.invoke(clearance?.let {
                    "görev satırının yeri y " + String.format(java.util.Locale.ROOT, "%.2f-%.2f", it.top, it.bottom) +
                        ": altyazı kutusu onu örtmez, üstüne kayar"
                } ?: "görev satırının yeri kalktı: altyazı kutusu yerine döner")
                sentClearance = clearance
            }
            for (line in mission.dropped) {
                drops.note("MissionLine", "${MissionLine.SETTLE_MS / 1000} sn dolmadan kalktı, görev sayılmadı, çevrilmedi", line, onLog)
            }
            // Bu oturumda altyazının okunduğu yükseklikteki kısa satır tabela sayılmaz; atılan blok günlüğe (GitHub #822).
            val edge = mutableListOf<Reading>()
            val staleTexts = mutableListOf<String>()
            val readAt = now()
            // Açık zemindeki koyu yazı (duvardaki kâğıt ilan) altyazı değildir ([InkTone], GitHub #1124); oyunun altyazısı
            // koyu yazıysa ([DarkInkStyle]) renge bakılmaz.
            val darkBlocks = mutableListOf<Reading>()
            darkInkStyle.lightInk = lightInkGame
            if (listed) logSceneText(rows.text, Reading.LIST_REASON)
            (if (listed) Reading.Empty else remembered).subtitleBlock(area, subtitleBand, notices = { block ->
                edge.add(Reading(block.lines.map { it.copy(box = it.box?.placedIn(area)) }))
            }, age = { stickyRows.unchangedMs(it, readAt) }, stale = { block -> staleTexts += block.lines.map { it.text } },
                darkInk = if (darkInkStyle.isGameStyle) null else darkInk,
                 rapidDialogue = if (rapidDialogue && !reused) ({ block -> RapidDialoguePolicy.accepts(block, area, nativeTurkish()) }) else null) { block, reason ->
                sceneMemory.remember(block.lines.map { it.text }, reason, readAt)
                if (reason == InkTone.REASON) darkBlocks += block
                logSceneText(block.text, reason)
                onSceneTextDropped?.invoke(reason)
            }.also {
                for (block in darkBlocks) {
                    if (darkInkStyle.observe(block, area)) {
                        sceneMemory.forget(InkTone.REASON)
                        onLog?.invoke(
                            "koyu yazılı altyazı: bu oyunun altyazısı koyu yazı sayıldı, açık zemindeki koyu yazı bu oturumda atılmıyor")
                    }
                }
                logStale(staleTexts)
                subtitleBand.record(it, area)
                if (notices.observe(edge, now(), cards.map { it.second })) {
                    noticesChanged = true
                    noticeAreas = notices.areas
                }
            }
        }
        // Kenardaki bildirim kartı altyazının yerinde (ekranın ortasında) değil, kendi yerinde çevrilir.
        if (noticesChanged) {
            onLog?.invoke(if (noticeAreas.isEmpty()) "kenar bildirimi kalktı" else "kenar bildirimi kendi yerinde gösteriliyor (${noticeAreas.size})")
            onNoticesChanged?.invoke(noticeAreas)
        }
        onDialogue?.let { dialogue -> if (reading.lines.any { SpeakerPrefix.split(it.text) != null }) dialogue() }
        // Ekran yazısı okuyucuları altyazıyı ikinci kez çizmesin (bkz. [SubtitleEcho]).
        if (echoPaused?.invoke() != true) echo?.record(reading, area)
        val quietMessage = synchronized(lock) {
            if (reading.text.isBlank()) {
                if (filteredRows.lines.isNotEmpty()) quiet.dropped++ else if (raw.lines.isNotEmpty()) quiet.filtered++
                quietReport()
            } else {
                quiet = QuietReads(now())
                null
            }
        }
        quietMessage?.let { onLog?.invoke(it) }
        // Görev satırının yeri TV'ye: altyazı kutusu onu örtmez ([SubtitleServer.sendObjective]; Mac/iPhone ve Windows aynı).
        if (clearanceChanged) sender.sendObjective(clearance)
        if (missionChanged) onMissionChanged?.invoke(missionRegion)
        var flushed: (() -> Unit)? = null
        val after: (() -> Unit)? = synchronized(lock) {
            // Altyazının yerinde yalnız kendi çevirimiz okunduysa (örtme ya da üst üste binen katman) satır kalkmış sayılmaz.
            val ownOnly = ownLines.isNotEmpty() && reading.lines.isEmpty() && OwnSubtitles.coversLine(ownLines, lastSentBox)
            // Karara bağlanmış satırlar karede hâlâ okunuyor mu (ekran değişti mi; [SettledText]).
            settled.observe(raw.lines.map { it.text }, now())
            val rapid = rapidDialogue && !reused && RapidDialoguePolicy.accepts(reading, area, nativeTurkish())
            var action = if (ownOnly) StabilizerAction.None else stabilizer.feed(reading.text, signature, reading.box, rapid)
            // Gecikme dökümü: kararlayıcının adayı bu karede başladıysa satır bu karede ilk kez okundu.
            if (stabilizer.candidateStartedAt != stabilizerSince) {
                stabilizerSince = stabilizer.candidateStartedAt
                candidateSeenAt = frameAt ?: now()
            }
            frameFirstSeen = if (action.kind == StabilizerKind.TRANSLATE) candidateSeenAt else null
            if (action.kind == StabilizerKind.TRANSLATE) stabilizerSource = action.text!!
            val box = reading.box?.placedIn(area)?.centeredOnScreen()
            frameLines = reading.lines.map { it.text.trim() to it.box?.placedIn(area)?.centeredOnScreen() }
            var fromHold: (() -> Unit)? = null
            held?.let { waiting ->
                val time = now()
                if (action.kind == StabilizerKind.TRANSLATE) {
                    // Bozuk ve yarım okumaların her biri kararlayıcıya yeni satır gibi görünür.
                    val source = action.text!!
                    val wait = maxOf(waiting.wait, waitFor(source))
                    if (findPack(source) != null) {
                        // Preserve a distinct clean dialogue line when the next line comes from the game pack.
                        if (liveSpeechEnabled() && !Rereads.discards(waiting.source) &&
                            !Rereads.related(source, waiting.source) && SubtitleStabilizer.endsSentence(waiting.source)) {
                            flushed = flushHeld()
                        } else held = null
                    } else if (TextMatch.addsMeaning(source, waiting.source) &&
                        TextMatch.isSimilar(TextMatch.normalize(source), TextMatch.normalize(waiting.source))) {
                        // Olumsuzluk/sayı düzeltmesi bekleyenin yerini alır; yanlış ilk okuma çevrilmez.
                        val merged = Rereads.keepMissingLines(source, waiting.source)
                        held = waiting.copy(source = merged, box = box ?: waiting.box, wait = wait, score = Rereads.score(merged))
                        action = StabilizerAction.None
                        lineLeft()
                        if (time - waiting.since >= wait) fromHold = flushHeld()
                    } else if (TextMatch.isLooseGrowth(source, waiting.source)) {
                        // Bekleyen yarım okumanın uzamış hali (daktilo efekti, iki satırlık altyazının ikinci satırı; sözcükleri
                        // yazı tanıma farkıyla başka okunmuş olabilir): yarım okuma çevrilmez, yerine uzamış okuma bekler.
                        // Bekleme süresi baştan başlamaz (gecikme birikmesin). Mac/iPhone ve Windows aynı.
                        held = waiting.copy(source = source, box = box ?: waiting.box, wait = wait, score = Rereads.score(source))
                        action = StabilizerAction.None
                        lineLeft()
                        if (time - waiting.since >= wait) fromHold = flushHeld()
                    } else if ((Rereads.isRereadOf(source, waiting.source) || Rereads.isRereadOf(waiting.source, source) ||
                            (time - waiting.since < MISREAD_VARIANT_MS && Rereads.sameSpot(box, waiting.box) &&
                                Rereads.isMisreadVariant(source, waiting.source))) &&
                        time - waiting.since < wait) {
                        // Aynı satırın başka bir okuması: daha iyisi tutulur, süre baştan başlamaz. Bozuk okunuşlardan bilinen
                        // sözcüğü çok olan iyidir (Rereads.readsBetter).
                        val better = if (Rereads.isMisreadVariant(source, waiting.source)) {
                            Rereads.readsBetter(source, waiting.source)
                        } else {
                            Rereads.score(source) > waiting.score
                        }
                        if (better) {
                            val merged = Rereads.keepMissingLines(source, waiting.source)
                            held = waiting.copy(source = merged, box = box ?: waiting.box, wait = wait, score = Rereads.score(merged))
                        }
                        action = StabilizerAction.None
                        lineLeft()
                    } else if (Rereads.discards(waiting.source)) {
                        // Bekleyen bozuk okumaydı ve yerine başka bir okuma geldi: bozuk okuma çevrilmez.
                        held = null
                    } else if (Rereads.looksMisread(source) && time - waiting.since < waiting.wait) {
                        // Araya giren bozuk ve ilgisiz okuma bekleyeni bozmaz; yok sayılır.
                        // Kararlayıcı onu gönderilmiş saymasın: gerçek yeni satırsa bekleme bitince çevrilir.
                        stabilizer.withdrawSent()
                        action = StabilizerAction.None
                    } else {
                        // Bekleyen temiz bir satırdı, yerine başka satır geldi: önce o çevrilir.
                        flushed = flushHeld()
                    }
                } else if (action.kind != StabilizerKind.NONE) {
                    // Bölge boşaldı ya da eski satır geri geldi: bekleyen temiz satır çevrilir, bozuk okuma çevrilmez.
                    if (Rereads.discards(waiting.source)) held = null else flushed = flushHeld()
                } else {
                    // Kararlayıcı aynı satır saydı; okuma daha iyiyse (ör. yarım okumanın tamamı) o tutulur.
                    val text = reading.text.trim()
                    var current = waiting
                    if (text.length >= 3 && Rereads.related(text, waiting.source) && Rereads.score(text) > waiting.score) {
                        val merged = Rereads.keepMissingLines(text, waiting.source)
                        current = waiting.copy(source = merged, box = box ?: waiting.box, score = Rereads.score(merged))
                        held = current
                    }
                    if (time - current.since >= current.wait) fromHold = flushHeld()
                }
            }
            val result = when (action.kind) {
                StabilizerKind.CLEAR -> {
                    lastClearAt = now()
                    lineLeft()
                    clearScreen()
                    null
                }
                StabilizerKind.TRANSLATE -> {
                    translateOrHold(action.text!!, box, rapid)
                }
                StabilizerKind.RESTORE -> {
                    lineLeft()
                    restore(action.text!!, box)
                }
                StabilizerKind.NONE -> fromHold
            }
            // Restore önce işlenir: geri görünen satırın leftAt bilgisi temizlenmeden iptal edilmemeli.
            abandonUndisplayableTranslation()
            result
        }
        val forced = synchronized(lock) {
            // Menü listesi okunurken bekçi saymaz: listenin bir satırı 10 sn sonra süzgeçleri atlayıp altyazı olmasın.
            if (listed) {
                silence = SilenceWatch()
                return@synchronized null
            }
            watchSilence(raw, listOf("kendi altyazısı" to ownLines, "telefon yazısı" to seen.lines,
                "kumanda ipucu ya da okuma gürültüsü" to rows.lines, "sabit satır (görev/HUD)" to filteredRows.lines,
                "altyazı bloğu seçilmedi (sahne yazısı, menü ya da başka blok)" to reading.lines), area)
        }
        // Gecikme dökümü 30 sn'de bir tek satır ([StageTiming] kendi sınırlar).
        timing.report(now())?.let { line -> onTiming?.invoke("altyazı $line") }
        // Olaylar kilidin dışında çağrılır.
        flushed?.invoke()
        after?.invoke()
        forced?.invoke()
    }

    /** Sessizlik bekçisi ([watchSilence]). */
    private var silence = SilenceWatch()

    /**
     * lock tutulurken çağrılır. Alanda konuşmaya benzeyen satır 10 sn okunup hiçbir şey gönderilmediyse süzgeçleri atlayıp
     * o satırı doğrudan çeviriye verir (en çok 10 sn'de bir, aynı satırı bir kez); hangi aşamanın tuttuğu günlüğe yazılır.
     * Kendi altyazımız ve telefon yazısı hiçbir zaman gönderilmez (Mac/iPhone, Windows ile aynı).
     */
    private fun watchSilence(raw: Reading, stages: List<Pair<String, List<TextLine>>>, area: TextBox): (() -> Unit)? {
        if (packOnly() || nativeTurkish()) return null
        val candidate = silence.due(raw.lines.map { it.text }, now()) ?: return null
        val key = TextMatch.normalize(candidate)
        fun holds(lines: List<TextLine>) = lines.any { line ->
            val text = TextMatch.normalize(line.text)
            text.contains(key) || (text.isNotEmpty() && key.contains(text) && text.length * 2 >= key.length)
        }
        val holder = if (holds(stages[0].second)) stages[0].first
            else stages.drop(1).firstOrNull { !holds(it.second) }?.first ?: "kararlayıcı ya da bekleme (çeviri gönderilmedi)"
        if (holder == "kendi altyazısı" || holder == "telefon yazısı") return null
        silence.fired(candidate, now())
        val excerpt = candidate.replace('\n', ' ').let { if (it.length > 120) it.take(120) + "…" else it }
        onLog?.invoke("bekçi: \"$excerpt\" ${SilenceWatch.SILENCE_MS / 1000} sn'dir okunuyor, hiçbir şey gönderilmedi " +
            "(tutan: $holder); doğrudan çevriliyor")
        val box = raw.lines.firstOrNull { it.text == candidate }?.box?.placedIn(area)?.centeredOnScreen()
        lineLeft()
        return enqueue(candidate, box)
    }

    /** Bekletilen okumayı çeviriye gönderir (lock tutulurken çağrılır). */
    private fun flushHeld(): (() -> Unit)? {
        val waiting = held ?: return null
        held = null
        return enqueue(waiting.source, waiting.box, waiting.capturedAt, waiting.ocrMs, waiting.firstSeenAt)
    }

    private fun findPack(source: String): PackMatch? {
        held?.let { pending ->
            if (isPackedFragment(source, pending.source) && Rereads.allLinesCovered(source, pending.source)
                && Rereads.score(source) <= pending.score) return null
        }
        if (nativeTurkish()) return null
        val lookup = packLookup ?: return null
        return lookup(source) ?: SpeakerPrefix.split(source)?.let { lookup(it.body) }
    }

    /**
     * Bozuk ya da yarım olabilecek okuma hemen çevrilmez, kısa süre bekletilir; aynı satırın daha iyi okuması gelirse o
     * çevrilir. Temiz ve tam cümle ya da pakette bulunan satır beklemeden gider (Windows: TranslateOrHold).
     */
    private fun translateOrHold(source: String, box: TextBox?, rapid: Boolean = false): (() -> Unit)? {
        if (quietDrop(source, box)) return null
        if (restoreQueued(source)) return null
        nameRead(source)?.let { return it }
        // Bozuk okuma beklemeye de alınmaz: önceki altyazı kalır, satır yeniden okunur.
        if (rejectsImplausible(source)) return null
        // Başına çöp ya da bozuk ad okunmuş aynı replik (bekletme kapalıyken de) yeni satır değildir (#1443).
        lastSent?.let { sent ->
            if (sent.at > lastClearAt && now() - sent.at < REREAD_WITHIN_MS && isPrefixedReread(source, sent.source)) {
                lastSent = sent.copy(at = now())
                return null
            }
        }
        // Aynı yerde az önce çevrilen satırın bozuk okunuşu ("Come on, Come on." / "Conmion. Corns on"; GTA 5, CS-5EVH2Y):
        // daha iyi değilse yeni satır değildir, Geçmiş bozuk varyantlarla dolmasın. Mac/iPhone ve Windows aynı.
        lastSent?.let { sent ->
            if (sent.at > lastClearAt && now() - sent.at < MISREAD_VARIANT_MS && Rereads.sameSpot(box, lastSentBox) &&
                Rereads.isMisreadVariant(source, sent.source) && !Rereads.readsBetter(source, sent.source) && findPack(source) == null) {
                lastSent = sent.copy(at = now())
                return null
            }
        }
        // Adlı satırın adı düşmüş ya da sonu kalmış okunuşu ("Karim: Alright, Jason." → "Jason." → "Alright, Jason."), sonundaki
        // "?" "0" okunmuş hali (#1735 g1212): aynı yerde kısa süre içinde gelirse yeni satır değildir. Windows ve Mac/iPhone aynı.
        lastSent?.let { sent ->
            if (sent.at > lastClearAt && now() - sent.at < SHORTENED_REREAD_MS && Rereads.sameSpot(box, lastSentBox) &&
                isShortenedReread(source, sent.source)) {
                lastSent = sent.copy(at = now())
                return null
            }
        }
        if (packOnly() || !holdReadings || rapid) { lineLeft(); return enqueue(source, box) }
        val packed = findPack(source) != null
        // Az önce çevrilen satırın daha iyi olmayan yeniden okuması yeni satır değildir (TV'de üst üste binmesin).
        val time = now()
        lastSent?.let { last ->
            if ((!packed || (last.at > lastClearAt && isPackedFragment(source, last.source)))
                && time - last.at < REREAD_WITHIN_MS && Rereads.allLinesCovered(source, last.source) && Rereads.score(source) <= last.score) {
                lastSent = last.copy(at = time)
                return null
            }
        }
        lineLeft()
        if (packed) return enqueue(source, box)
        val wait = waitFor(source)
        if (wait <= 0) return enqueue(source, box)
        held = Held(source, box, time, wait, Rereads.score(source), frameAt, frameOcrMs, frameFirstSeen)
        return null
    }

    /**
     * Konuşan adı sonradan okundu: ilk karede renkli ad okunamayıp cümle adsız gitmiş, sonraki karede aynı cümle
     * "JASON: …" diye okunmuş. Bu yeni satır değildir; cümle yeniden çevrilmez, ekrandaki (ya da süren) çeviriye ad
     * eklenir ve TV'de aynı satırın yerine geçer. Yoksa her diyalog satırı önce adsız beyaz, sonra adlı renkli iki kez
     * görünüyordu (X: "çift altyazı"). Ad sonradan okunduysa kilit bırakılınca çağrılacak olay (boş da olabilir), yoksa
     * null döner. Mac/iPhone (nameRead) ve Windows (NameRead) aynı kuralı uygular.
     */
    private fun nameRead(source: String): (() -> Unit)? {
        val prefix = SpeakerPrefix.split(source) ?: return null
        requests().lastOrNull {
            it.session == session && !it.superseded && !it.abandoned && it.prefix == null && sameSentence(prefix.body, it.source)
        }?.let { request ->
            request.source = source
            request.prefix = prefix
            request.leftAt = null
            lineOnScreen = request.number
            lastSent = Sent(source, Rereads.score(source), now())
            return {}
        }
        val shown = lineOnScreen ?: return null
        val lastSource = lastShownSource ?: return null
        // Önceki satır dil notuyla başlıyorsa ("In Italian: Enough! Fuck!") konuşan adı onun önüne okunur ("Giorgio: In Italian:
        // Enough! Fuck!"; #1735 g1245): aynı nottan sonra aynı cümleyse yine adın sonradan okunmasıdır, yeniden gösterilmez.
        val before = SpeakerPrefix.split(lastSource)
        if (shown != lastShown || (before != null && before.name != SpeakerPrefix.split(prefix.body)?.name) ||
            !sameSentence(prefix.body, lastSource)
        ) return null
        val previous = pairs.lastOrNull { it.number == shown && it.source == lastSource }?.translation ?: return null
        val translated = SpeakerPrefix.present(previous, source, showSpeakerNames())
        remember(shown, source, translated)
        lastSent = Sent(source, Rereads.score(source), now())
        lastShownSource = source
        if (translated == previous) return {}
        send(translated, source, 15000, lastSentBox, true)
        val pairShown = onPairShown
        return { pairShown?.invoke(ShownPair(source, translated, "motor", displayOnly = true)) }
    }

    // Paket eşleşmesi tek başına eksik parçayı yeni replik yapmaz. Tam kısa cümleler korunur.
    private fun isPackedFragment(source: String, previous: String): Boolean {
        if (Rereads.looksComplete(source)) return false
        val fragment = TextMatch.normalize(source)
        val full = TextMatch.normalize(previous)
        return fragment.isNotEmpty() && fragment.length < full.length && (" $full ").contains(" $fragment ")
    }

    /** Bozuksa [packWait], temiz ama yarım olabilecekse [cleanWait], temiz ve tam cümleyse 0. */
    private fun waitFor(source: String): Int = when {
        !holdReadings -> 0
        Rereads.looksMisread(source) -> maxOf(0, packWait)
        Rereads.looksComplete(source) -> 0
        else -> maxOf(0, cleanWait)
    }

    /**
     * Süren çeviri artık gösterilemeyecekse üretimi iptal eder (çeviri iş parçacığı kesilir), böylece sıradaki satır onu
     * beklemez. Yalnız iki durumda: daha yeni bir satır ekranda gösterilmişse, ya da satırın çevirisi artık geç ([isLate]),
     * satır ekranda değil ve sırada gösterilebilir yeni bir satır bekliyorsa. Ekranda duran satır üretimi ne kadar
     * uzarsa uzasın iptal edilmez. İptal edilen satır ekrana geri gelirse ([restore]) yeniden çevrilir. Kesmeyi
     * dinlemeyen motorun sonucu da gösterilmez ve eşzamanlı ikinci üretim başlamaz. Windows ve Mac/iPhone aynı kuralları uygular.
     */
    private fun abandonUndisplayableTranslation() {
        val current = inFlight ?: return
        if (translating !== current || current.session != session || current.superseded || current.abandoned) return
        val time = now()
        fun late(request: Request) = isLate(request, time)
        val replaced = !current.liveSpeech && current.number < lastShown
        val expired = if (current.liveSpeech) speechExpired(current, time)
            else current.number > lastShown && current.number != lineOnScreen && late(current)
        if (!replaced && !expired) return
        val hasWaiting = waiting.any { it.session == session && !it.superseded && !it.abandoned && !late(it) }
        if (!replaced && !hasWaiting) return
        current.abandoned = true
        if (current.liveSpeech || rapidDubbingQueue()) speechDrop("Ekran için geç kalan çeviri")
        worker?.interrupt()
    }

    /**
     * Satırın çevirisi artık gösterilemeyecek kadar geç mi (kilit tutulurken çağrılır). Ekrandaki satır hiçbir zaman geç
     * değildir. Süre satırın kalktığı andan, sırada beklediyse çevirisinin başladığı andan sayılır ([LATE_RESULT_MS]);
     * arkasından yeni satır gelmişse yeni satır onu beklediği için [QUEUED_LATE_RESULT_MS]'e kadar gösterilir
     * (GitHub #893). Windows ve Mac/iPhone aynı.
     */
    private fun speechExpired(request: Request, time: Long): Boolean =
        LiveDubbingPolicy.expired(time - speechTime(request))

    private fun speechTime(request: Request): Long =
        request.firstSeenAt ?: request.capturedAt ?: request.enqueuedAt

    private fun isLate(request: Request, time: Long): Boolean {
        val left = request.leftAt ?: return false
        if (time - left > QUEUED_LATE_RESULT_MS) return true
        if (request.number < lastRequested) return false
        return time - maxOf(left, request.startedAt ?: time) > LATE_RESULT_MS
    }

    private fun lineLeft() {
        val number = lineOnScreen ?: return
        val time = now()
        for (request in requests()) if (request.number == number && request.leftAt == null) request.leftAt = time
        lineOnScreen = null
    }

    /**
     * Kararlı satır altyazı adayı değil ([SettledText]): karara bağlanmış ve hâlâ ekranda duruyor (sessizce geçilir),
     * Türkçe (harfleri bozulmuş da olsa; bekletilmeden atılır), zaten hedef dilde olan aynı yerdeki bloğun bozuk okunmuş
     * parçası, ya da kapanmayan parantezle bölünmüş çöp okuma ([OcrNoise.looksBracketGarbled]). Atılan satır günlüğe bir
     * kez yazılır. Mac/iPhone (quietDrop) ve Windows (QuietDrop) aynı kuralları uygular.
     */
    private fun quietDrop(source: String, box: TextBox?): Boolean {
        if (settled.isSettled(source)) {
            settled.noteSkip(source)?.let { drops.note("SettledText", "karara bağlanmış satırla $it, yeniden işlenmedi", source, onLog) }
            return true
        }
        val excerpt = if (source.length > 120) source.take(120) + "…" else source
        val target = !publishesTurkishSource && !nativeTurkish() && skipsTurkish && TurkishText.looksTurkish(source)
        val note = when {
            target -> "\"$excerpt\" → zaten Türkçe, çevrilmedi"
            settled.isTargetFragment(source, box) ->
                "altyazı sayılmadı: \"$excerpt\" zaten hedef dilde olan satırın bozuk okunmuş parçası, çevrilmedi"
            OcrNoise.looksBracketGarbled(source) ->
                "altyazı sayılmadı: \"$excerpt\" çöp okuma (kapanmayan parantezle bölünmüş sözcük), çevrilmedi"
            else -> return false
        }
        // Ekrandaki satırın yerine altyazı olmayan yazı geldi: önceki satır kalkmış sayılır.
        lineLeft()
        settled.settle(source, box, target, shown = false, time = now(), loose = true)
        onLog?.invoke(note)
        return true
    }

    /**
     * Okuma, son istenen ya da ekranda duran uzun satırın yalnız yazı tanıma farkıyla başka okunmuş hali mi
     * ([TextMatch.isJitterOf]): öyleyse motora yeniden gitmez. Çevirisi bekleniyorsa o istek ekrandaki satır sayılır;
     * gösterildiyse aynı çeviri yerine konur (temizlendiyse yeniden görünür). Uzun satırda bir harfi başka okunan her okuma
     * ayrı çevrilip TV'de aynı cümlenin çevirileri art arda geliyordu (beta-104, Mafia: The Old Country). Mac/iPhone
     * (keepsJittered) ve Windows (KeepsJittered) aynı. lock tutulurken çağrılır.
     */
    private fun keepsJittered(source: String, box: TextBox?): Boolean {
        val newest = requests().lastOrNull { it.session == session && !it.superseded && !it.abandoned }
        if (newest != null) {
            if (!TextMatch.isJitterOf(source, newest.source)) return false
            newest.leftAt = null
            lineOnScreen = newest.number
            lastSent = Sent(newest.source, Rereads.score(newest.source), now())
            onLog?.invoke("#${newest.number} yazı tanıma farkıyla yeniden okundu: \"${excerpt(source)}\" çevirisi bekleniyor, motora gitmedi")
            return true
        }
        val shownSource = lastShownSource ?: return false
        if (lastShown == 0 || !TextMatch.isJitterOf(source, shownSource)) return false
        val translation = pairs.lastOrNull { it.number == lastShown && it.source == shownSource }?.translation ?: return false
        lineOnScreen = lastShown
        lastSent = Sent(shownSource, Rereads.score(shownSource), now())
        onLog?.invoke("#$lastShown yazı tanıma farkıyla yeniden okundu: \"${excerpt(source)}\" ekrandaki çeviri kaldı, motora gitmedi")
        send(translation, shownSource, 15000, box ?: lastSentBox, true)
        return true
    }

    private fun excerpt(text: String) = text.replace('\n', ' ').let { if (it.length > 120) it.take(120) + "…" else it }

    /**
     * lock tutulurken çağrılır. Pakette olmayan, yazı tanımanın bozduğu satır ([ReadPlausibility]) çeviri motoruna gitmez
     * (GitHub #1293): Windows'un yazı tanıması güven değeri vermediği için düşük güven süzgeci orada çalışmıyor, bozuk
     * okumalar Gemini'ye gidip TV'de anlamsız çeviriler beliriyordu. Önceki altyazı ekranda kalır; kararlayıcı satırı
     * gönderilmemiş sayar, sonraki karelerde yeniden okunur (düzgün okunursa çevrilir). Günlüğe seyreltilmiş tek satır
     * yazılır. Türkçe satır ve pakette bulunan satır dokunulmaz. Mac/iPhone ve Windows (RejectsImplausible) aynı.
     */
    private fun rejectsImplausible(source: String): Boolean {
        if (skipsTurkish && TurkishText.looksTurkish(source)) return false
        if (source != lastImplausible) {
            if (ReadPlausibility.reason(source) == null) return false
            val lookup = packLookup
            if (lookup != null && (lookup(source) != null || SpeakerPrefix.split(source)?.let { lookup(it.body) } != null)) return false
        }
        lastImplausible = source
        if (source == stabilizerSource) stabilizer.withdrawSent()
        implausibleLog.line(source, ReadPlausibility.reason(source) ?: "")?.let { onLog?.invoke(it) }
        return true
    }

    /**
     * Bozuk okunan konuşan etiketi bilinen ada düzeltilir ya da atılır, iki noktasız ad etikete döner ([SpeakerLabels],
     * #1735, #1835). Mac/iPhone
     * (repairingSpeakerLabels) ve Windows (RepairingSpeakerLabels) aynı.
     */
    private fun repairingSpeakerLabels(reading: Reading): Reading = Reading(reading.lines.map { line ->
        val (text, fix) = speakerLabels.repair(line.text)
        if (fix == null) return@map line
        val note = if (fix.name == fix.label) "konuşan adı: \"${fix.label}\" iki noktasız okundu, konuşan etiketi sayıldı"
        else fix.name?.let { "konuşan adı: \"${fix.label}:\" bilinen \"$it:\" adının bozuk okunuşu, düzeltildi" }
            ?: "konuşan adı: \"${fix.label}:\" bozuk okunmuş, bilinen bir ada benzemiyor, atıldı (cümle kaldı)"
        val fresh = synchronized(lock) { (note != loggedLabelFix).also { loggedLabelFix = note } }
        if (fresh) onLog?.invoke(note)
        line.copy(text = text)
    })

    private fun enqueue(source: String, box: TextBox?, capturedAt: Long? = frameAt, ocrMs: Int? = frameOcrMs,
                        firstSeenAt: Long? = frameFirstSeen): (() -> Unit)? {
        if (keepsJittered(source, box)) return null
        if (rejectsImplausible(source)) return null
        speakerLabels.learn(source)
        val request = Request(source, ++lastRequested, box, session, capturedAt, ocrMs, firstSeenAt, now(), liveSpeechEnabled())
        if (request.liveSpeech) {
            dubbingLatency?.invoke()?.add("ilk görünümden metin onayına",
                (request.enqueuedAt - speechTime(request)).coerceAtLeast(0) * 1_000_000)
        }
        lineOnScreen = request.number
        val shown = lastSent
        if (shown != null && shown.at > lastClearAt && now() - shown.at < LateReply.WITHIN_MS) {
            LateReply.headLines(source, shown.source)?.let { head ->
                request.replyAt = head
                onLog?.invoke("#${request.number} alttaki satır başka konuşanın sözü (üstteki az önce tek başına gösterildi): ayrı çevrilir")
            }
        }
        val card = lastCard
        if (request.replyAt == null && card != null && now() - card.second < CardContinuation.WITHIN_MS) {
            CardContinuation.leadIn(source, card.first)?.let { lead ->
                request.leadIn = lead
                onLog?.invoke("#${request.number} önceki kartın süren cümlesi: iki kart birlikte çevrilir")
            }
        }
        lastCard = kotlin.Pair(CardContinuation.cardText(source, request.leadIn), now())
        lastSent = Sent(source, Rereads.score(source), now())
        // Türkçe satır (harfleri bozulmuş da olsa) pakette aranmaz: paket anahtarları İngilizcedir; PS5'in Türkçe menü
        // satırı ("Yakin zamanda olu...") paketteki bozuk bir parçayla eşleşip "Yakın zamanda öldü." gösteriliyordu.
        if (nativeTurkish() || (publishesTurkishSource && skipsTurkish && TurkishText.looksTurkish(source))) {
            return showOriginal(request, NATIVE_TURKISH)
        }
        if (skipsTurkish && TurkishText.looksTurkish(source)) {
            remember(request.number, source, null)
            settled.settle(source, box, target = true, shown = false, time = now(), loose = true)
            return null
        }
        // Yalnız ünlemden oluşan satır ("Hey!", "Oh.", "Lucia: Uh...") motora ve pakete gitmez: aslı gösterilir (#1576).
        if (Interjection.isOnly(source)) return showOriginal(request)
        val packStarted = System.nanoTime()
        val packed = packMatch(request)
        if (request.liveSpeech && packLookup != null) dubbingLatency?.invoke()?.add("dil paketi eşleşmesi", System.nanoTime() - packStarted)
        packed?.let { return showPacked(request, it) }
        val missed = onPackMissed
        if (packOnly()) {
            lineOnScreen = null
            remember(request.number, source, null)
            if (lastShownSource != null) {
                clearScreen()
                lastShownSource = null
            }
            onLog?.invoke("#${request.number} \"${excerpt(source)}\" → pakette yok, atlandı")
            return missed?.let { callback -> { callback(source) } }
        }
        // Çeviri sürerken TV'deki örtü yeni İngilizce satırı da kaplasın.
        announceBox(box, source)
        queueRequest(request)
        return missed?.let { callback -> { callback(source) } }
    }

    private fun queuePrepared(request: Request, lines: List<SpokenLine>) {
        request.preparedSpeech = lines
        onPrepareSpeech?.invoke(lines)
        if (inFlight == null) emitSpeech(request, lines) else queueRequest(request)
    }

    private fun speechDrop(reason: String, count: Int = 1) {
        if (count <= 0) return
        onSpeechDrop?.invoke(reason, count)
        onDubbingTranslationDrop?.invoke(count)
    }

    private fun queueRequest(request: Request) {
        val source = request.source
        val current = inFlight
        if (current == null) {
            inFlight = request
            executor.execute { pump(request) }
        } else {
            // Aynı cümlenin eski okuması sırada bekliyorsa çıkar; sıra dolduysa en eski bekleyen atlanır.
            val before = waiting.size
            waiting.removeAll {
                if (request.liveSpeech) TextMatch.isLooseGrowth(source, it.source) &&
                    SpokenLine.turns(source).size == SpokenLine.turns(it.source).size
                else TextMatch.isRevision(source, it.source) && !TextMatch.isLooseGrowth(it.source, source)
            }
            if (request.liveSpeech) speechDrop("Kaynak okuma tamamlandı", before - waiting.size)
            val capacity = if (request.liveSpeech) LiveDubbingPolicy.PREPARATION_CAPACITY else if (rapidDubbingQueue()) 12 else MAX_WAITING
            if (request.liveSpeech && waiting.size >= capacity) {
                speechDrop("Çeviri kuyruğu dolu")
                return
            }
            waiting.add(request)
            while (waiting.size > capacity) {
                val removed = waiting.removeAt(0)
                if (removed.liveSpeech || rapidDubbingQueue()) speechDrop("Çeviri kuyruğu dolu")
            }
            // Süren çeviri bu cümlenin yarım okumasınınsa (daktilo efekti) sonucu gösterilmez; tamamı sıradan çevrilir.
            if (!current.superseded && !current.abandoned && current.session == session &&
                TextMatch.isLooseGrowth(source, current.source) &&
                (!request.liveSpeech || SpokenLine.turns(source).size == SpokenLine.turns(current.source).size)) {
                current.superseded = true
                if (current.liveSpeech) speechDrop("Kaynak okuma tamamlandı")
            }
        }
    }

    /** TV'ye son giden altyazı kutusu (altyazıyla ya da [announceBox] ile); aynı kutu yeniden gönderilmez. */
    private var announcedBox: TextBox? = null

    /**
     * Çeviriye giden yeni satırın kutusu çeviri beklenmeden TV'ye gider (`subtitle-box` olayı). TV örtüyü ekrandaki eski
     * Türkçeyle birlikte yeni İngilizce satıra büyütür. Eskiden örtü çeviri gelene kadar önceki satırın kutusunda kalıyor,
     * daha geniş yeni satır yanlardan görünüyordu: TCL Android TV katmanı, GTA 6, iki kayıtta 420 yeni satırın 171'i eski
     * örtünün dışındaydı, taşma çoğunlukla yan başına 40-160 piksel (1920 genişlikte). Ekrandaki satırın uzamış ya da yeniden
     * okunmuş hali ([revisesShown]) gönderilmez: yanındaki satırdan kırıntı karışan okumanın kutusu 3-4 satır boyunda
     * olabiliyor; TV aynı çeviriyle gelen böyle okumada örtüyü büyütmüyor. Kilit içinde çağrılır ve kutuyu hemen
     * gönderir (yayın beklemez): çeviri başka iş parçacığında başlıyor; önbellekten hemen dönerse altyazı, kilitten sonra
     * gönderilecek kutunun önüne geçebiliyordu. Mac/iPhone (announceBox) ve Windows (AnnounceBox) aynı.
     */
    private fun announceBox(box: TextBox?, source: String) {
        if (box == null || box == announcedBox || revisesShown(source)) return
        announcedBox = box
        sender.sendSubtitleBox(box)
    }

    // Tam okuma geri gelirse aradaki kısalmış kayıtları birleştir; sıra ve okuma zamanı korunur.
    // Doğrulanmış boş bölgeyi aşma: kısa metin ayrı bir replik olabilir.
    private fun restoreQueued(source: String): Boolean {
        val full = waiting.lastOrNull { it.source == source } ?: return false
        val left = full.leftAt ?: return false
        if (left <= lastClearAt) return false
        val fragment: (Request) -> Boolean = { it.number > full.number && TextMatch.isLooseGrowth(source, it.source) }
        if (!waiting.any(fragment)) return false
        waiting.removeAll(fragment)
        lineLeft()
        full.leftAt = null
        lineOnScreen = full.number
        lastSent = Sent(source, Rereads.score(source), now())
        return true
    }

    /** Süren ve sırada bekleyen istekler. */
    private fun requests(): List<Request> = listOfNotNull(inFlight) + waiting

    /** Satır az önce gösterilenin uzamış ya da düzelmiş okuması mı (TV yerine koyar, üstüne yığmaz). */
    private fun revisesShown(source: String) =
        lastShownSource?.let { TextMatch.isRevision(source, it) || Rereads.isMisreadVariant(source, it) } ?: false

    /** Paket önce adlı satırla, bulunmazsa adsız cümleyle aranır (paket anahtarları çoğu zaman adsızdır). */
    private fun packMatch(request: Request): PackMatch? {
        val lookup = packLookup ?: return null
        return lookup(request.source) ?: request.prefix?.let { lookup(it.body) }
    }

    /** Gösterilecek çeviri: konuşan adı ayara göre başa eklenir ya da atılır. */
    private fun present(translation: String, request: Request) =
        SpeakerPrefix.present(translation, request.source, showSpeakerNames())

    /** Bu karede okunan satırlar ve ekrandaki yerleri ([keptBox]). */
    private var frameLines: List<Pair<String, TextBox?>> = emptyList()

    /**
     * Paket köşe yazısını, plakayı ya da tabelayı atladıysa ([PackMatch.skipped]) TV'ye giden kutu yalnız kalan satırları
     * kaplar. GTA 6'da altyazının üstündeki plaka ve tabela aynı bloğa düşüyor, "Üstünü örtsün" örtüsü iki satır yukarı
     * uzanıyordu. Satırlar bu karede bulunamazsa bütün bloğun kutusu kalır (Mac keptBox, Windows KeptBox aynı).
     */
    private fun keptBox(request: Request, packed: PackMatch): TextBox? {
        if (packed.skipped.isEmpty()) return request.box
        val lines = request.source.replace("\r\n", "\n").split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        var kept: TextBox? = null
        for ((index, line) in lines.withIndex()) {
            if (index in packed.skipped) continue
            val box = frameLines.firstOrNull { it.first == line }?.second ?: return request.box
            kept = kept?.union(box) ?: box
        }
        return kept ?: request.box
    }

    private fun showPacked(request: Request, packed: PackMatch): (() -> Unit)? {
        if (!request.liveSpeech) waiting.clear()
        packHits++
        val source = request.source
        val translated = present(packed.text, request)
        val shouldSend = stabilizer.shouldSend(source, translated)
        remember(request.number, source, if (shouldSend) translated else null)
        settled.settle(source, request.box, target = !shouldSend, shown = shouldSend, time = now())
        if (!shouldSend) return null
        if (request.liveSpeech) {
            queuePrepared(request, SpokenLine.of(source, packed.text))
        }
        lastShown = request.number
        send(translated, source, 15000, keptBox(request, packed), revisesShown(source))
        lastShownSource = source
        val shown = onPairShown
        val total = totalMs(request)
        measureStages(request, null, null)
        countSource(TranslationSources.PACK, null, source)
        return { shown?.invoke(ShownPair(source, translated, "paket", packed.packId, request.ocrMs, null, total, displayOnly = request.liveSpeech)) }
    }

    /**
     * Yalnız ünlemden oluşan satır ([Interjection]): çeviri motoruna gitmeden, pakete bakılmadan aslı gösterilir (konuşan adı
     * ayara göre); motor "Hey!"i her seferinde başka çeviriyordu (#1576). Seslendirilmez (köken [ORIGINAL]). Mac/iPhone ve
     * Windows (showOriginal / ShowOriginal) aynı.
     */
    private fun showOriginal(request: Request, origin: String = ORIGINAL): (() -> Unit)? {
        if (!request.liveSpeech) waiting.clear()
        val source = request.source
        if (request.liveSpeech && origin == NATIVE_TURKISH) {
            queuePrepared(request, SpokenLine.nativeTurkish(source))
        }
        val shownText = present(SpeakerPrefix.split(source)?.body ?: source, request)
        remember(request.number, source, shownText)
        settled.settle(source, request.box, target = false, shown = true, time = now())
        val description = if (origin == ORIGINAL) "ünlem" else origin
        onLog?.invoke("#${request.number} \"${excerpt(source)}\" → $description, aslı gösterildi")
        lastShown = request.number
        send(shownText, source, 15000, request.box, revisesShown(source))
        lastShownSource = source
        val shown = onPairShown
        val total = totalMs(request)
        measureStages(request, null, null)
        countSource(TranslationSources.ORIGINAL, null, source)
        return { shown?.invoke(ShownPair(source, shownText, origin, null, request.ocrMs, null, total, displayOnly = request.liveSpeech)) }
    }

    private fun restore(source: String, box: TextBox?): (() -> Unit)? {
        if (restoreQueued(source)) return null
        val index = pairs.indexOfLast { it.source == source }
        if (index >= 0) {
            val pair = pairs[index]
            lineOnScreen = pair.number
            pair.translation?.let {
                send(it, source, 15000, box, revisesShown(source))
                lastShownSource = source
            }
            return null
        }
        // Çevirisi henüz gelmediyse istek sürüyordur; satır yeniden ekranda sayılır.
        for (request in requests()) {
            if (request.source != source || request.session != session || request.superseded || request.abandoned) continue
            request.leftAt = null
            lineOnScreen = request.number
            return null
        }
        // Çevirisi hiç yoksa normal yoldan çevrilir; altyazı adayı olmayan satır (Türkçe, Türkçe bloğun parçası, çöp ya
        // da ekranda duran atılmış satır) yine atılır.
        if (quietDrop(source, box)) return null
        return enqueue(source, box)
    }

    private fun pump(first: Request) {
        var request = first
        while (true) {
            synchronized(lock) {
                translating = request
                worker = Thread.currentThread()
            }
            try {
                val prepared = request.preparedSpeech
                if (prepared == null) {
                    val allowed = synchronized(lock) { request.session == session &&
                        (!request.liveSpeech || !speechExpired(request, now())) }
                    if (allowed) translate(request)
                    else if (request.liveSpeech) speechDrop("Çeviri başlamadan süre doldu veya oturum değişti")
                } else synchronized(lock) {
                    emitSpeech(request, prepared)
                }
            } catch (error: RuntimeException) {
                // Olay işleyicilerinden biri hata verse de sıra takılı kalmasın.
            }
            synchronized(lock) {
                // İptal kesmesi bu istekten sonraki çeviriye sızmasın: kesme yalnız kilit altında ve translating doluyken gelir.
                translating = null
                worker = null
                Thread.interrupted()
                // Ekrandan çoktan kalkmış satır çevrilmez; çevirisi zaten gösterilmeyecekti.
                val time = now()
                var dropped = 0
                waiting.removeAll {
                    val remove = it.session != session || if (it.liveSpeech) speechExpired(it, time) else isLate(it, time)
                    if (remove && (it.liveSpeech || rapidDubbingQueue())) dropped++
                    remove
                }
                speechDrop("Çeviri beklerken süre doldu veya oturum değişti", dropped)
                val next = if (waiting.isEmpty()) null else waiting.removeAt(0)
                inFlight = next
                if (next == null) return
                request = next
            }
        }
    }

    private fun emitSpeech(request: Request, lines: List<SpokenLine>) {
        if (request.session != session || request.superseded || request.abandoned || !liveSpeechEnabled()) return
        if (speechExpired(request, now())) {
            speechDrop("Seslendirmeye verilmeden süre doldu")
            return
        }
        val previous = lastSpoken
        val previousTurns = previous?.let { SpokenLine.turns(it.source) }.orEmpty()
        val turns = SpokenLine.turns(request.source)
        val sameAppearance = previous != null && previous.enqueuedAt >= lastClearAt &&
            request.enqueuedAt - previous.enqueuedAt in 0 until LateReply.WITHIN_MS
        val replyAt = request.replyAt
        val repeatedHead = if (sameAppearance && previousTurns.size < turns.size &&
            turns.take(previousTurns.size).map { it.copy(english = "") } ==
                previousTurns.map { it.copy(english = "") } && lines.size == turns.size) previousTurns.size
        else if (sameAppearance && replyAt != null && lines.size == 2 &&
            LateReply.parts(request.source, replyAt)?.first == previous?.source) 1
        else 0
        val previousTurn = previousTurns.singleOrNull()
        val turn = turns.singleOrNull()
        if (sameAppearance && previousTurn != null && turn != null && previousTurn.speaker == turn.speaker &&
            (TextMatch.normalize(turn.turkish) == TextMatch.normalize(previousTurn.turkish) ||
                TextMatch.isLooseGrowth(turn.turkish, previousTurn.turkish))) return
        val speech = lines.drop(repeatedHead).let {
            // A name can become legible while a prepared single turn waits behind translation.
            val name = request.prefix?.name
            if (name != null && it.size == 1 && it[0].speaker == null && turns.size == 1)
                listOf(it[0].copy(speaker = name))
            else it
        }
        if (speech.isEmpty()) return
        val traced = speech.mapIndexed { index, line ->
            val id = if (index == 0) request.traceId else DubEvents.next()
            DubEvents.log("live_verified", id, ms = now() - request.enqueuedAt)
            line.copy().also { it.appearanceId = id }
        }
        onLiveSpeech?.invoke(traced, speechTime(request))
        lastSpoken = request
    }

    private fun translate(request: Request) {
        var source = request.source
        val body = request.prefix?.body ?: source
        val input = request.leadIn?.let { "$it ${CardContinuation.flat(body)}" } ?: body
        // Ayrılan ad çevirmene gitmez; cümle içinde geçtiğinde korunsun diye ayrıca bildirilir (#287).
        request.prefix?.let { translator.noteSpeaker(it.name) }
        val started = now()
        request.startedAt = started
        if (request.liveSpeech) dubbingLatency?.invoke()?.add("çeviri kuyruğu", (started - request.enqueuedAt) * 1_000_000)
        // Önbellekten mi, sözlükten mi geldi, hangi motor çevirdi: yalnız kaynak özeti için ([TranslationProbe]).
        val probe = TranslationProbe()
        TranslationProbe.current = probe
        val turns = if (request.liveSpeech) SpokenLine.turns(source) else emptyList()
        var voices: List<SpokenLine>? = null
        val sentence = try {
            if (turns.size > 1) {
                voices = turns.map { turn ->
                    turn.speaker?.let(translator::noteSpeaker)
                    turn.copy(turkish = DubPolicy.dialogue(turn.speaker) { translator.translate(turn.turkish) })
                }
                voices.joinToString("\n") { turn ->
                    if (turn.speaker != null) "${turn.speaker}: ${turn.turkish}"
                    else if (turn.newTurn) "- ${turn.turkish}" else turn.turkish
                }
            } else LateReply.translate(input, request.replyAt) { text ->
                if (request.liveSpeech) DubPolicy.dialogue(request.prefix?.name ?: turns.singleOrNull()?.speaker) {
                    translator.translate(text)
                } else translator.translate(text)
            }
        } catch (error: Exception) {
            TranslationProbe.current = null
            synchronized(lock) {
                // Yerine uzamış okuması gelen ya da bırakılan satırın çevirisi hata sayılmaz.
                if (request.session != session || request.superseded || request.abandoned) return
                // Model eksikse ya da geçici hata olduysa satır ekranda kaldıkça (saniyede en çok bir kez) yeniden denenir.
                if (request.number == lineOnScreen) {
                    stabilizer.forgetSent()
                    // Çevrilemeyen satırın yeniden okuması "az önce çevrilen" sayılıp atlanmasın; yeniden denensin.
                    if (lastSent?.source == request.source) lastSent = null
                }
            }
            if (request.liveSpeech) speechDrop("Canlı çeviri başarısız")
            onTranslationResult?.invoke(error)
            return
        }
        TranslationProbe.current = null
        if (request.abandoned) return
        onTranslationResult?.invoke(null)
        var translated: String
        val translationMs = maxOf(0, (now() - started).toInt())
        if (request.liveSpeech) DubEvents.log("live_translation", request.traceId, ms = translationMs.toLong())
        if (request.liveSpeech) dubbingLatency?.invoke()?.add("çeviri başlangıcı → bitişi", translationMs * 1_000_000L)
        var total: Int? = null
        synchronized(lock) {
            if (request.session != session || request.abandoned) return
            // Çeviri sürerken konuşan adı okunduysa ([nameRead]) çeviri adlı okumayla gösterilir.
            source = request.source
            translated = present(sentence, request)
            val shouldSend = stabilizer.shouldSend(input, sentence)
            if (request.liveSpeech && shouldSend) emitSpeech(request, voices ?: SpokenLine.of(source, translated))
            remember(request.number, source, if (shouldSend) translated else null)
            if (!shouldSend) settled.settle(source, request.box, target = true, shown = false, time = now())
            if (request.number <= lastShown || !shouldSend || request.superseded) return
            val onScreen = request.number == lineOnScreen
            // Ekranda daha eski bir satır geri gelip eski çevirisiyle gösterildi: bu geç sonuç onun üstüne yazmaz.
            val current = lineOnScreen
            if (!onScreen && current != null && current < request.number) return
            val left = request.leftAt
            // Satır ekrandan çoktan kalktıysa çevirisi sonraki sahnenin üstüne düşmesin.
            if (!onScreen && left != null && isLate(request, now())) return
            settled.settle(source, request.box, target = false, shown = true, time = now())
            lastShown = request.number
            send(translated, source, if (onScreen) 15000 else readingTime(translated), request.box, revisesShown(source))
            lastShownSource = source
            total = totalMs(request)
            measureStages(request, started, started + translationMs)
        }
        val (origin, engine) = probe.origin()
        countSource(origin, engine, source)
        onPairShown?.invoke(ShownPair(source, translated, "motor", null, request.ocrMs, translationMs, total, displayOnly = request.liveSpeech))
    }

    private fun remember(number: Int, source: String, translation: String?) {
        pairs.removeAll { it.source == source }
        pairs.add(Pair3(number, source, translation))
        if (pairs.size > REMEMBERED_PAIRS) pairs.removeAt(0)
    }

    /** Hafızalarının eleman sayıları (bellek dökümü, CS-ESXRNP; iPhone aynı adlar). */
    val memoryCounts: List<Pair<String, Int>>
        get() = synchronized(lock) {
            listOf("sahne yazısı" to sceneMemory.size, "çeviri kuyruğu" to waiting.size, "satır çifti" to pairs.size)
        }

    /** Okuma durunca TV'deki son altyazıyı kaldırır. */
    fun reset() = synchronized(lock) {
        stabilizerSource = ""
        lastImplausible = ""
        quiet = QuietReads(now())
        silence = SilenceWatch()
        session++
        lineOnScreen = null
        held = null
        stabilizerSince = Long.MIN_VALUE
        lastCapturedAt = null
        lastSent = null
        lastCard = null
        lastSpoken = null
        lastClearAt = Long.MIN_VALUE
        speechDrop("Oturum sıfırlandı", waiting.count { it.liveSpeech })
        waiting.clear()
        lastShownSource = null
        pairs.clear()
        stickyRows.reset()
        sceneMotion.reset()
        sceneMemory.reset()
        subtitleBand.reset()
        darkInkStyle.reset()
        loggedSceneText.clear()
        rejects.reset()
        settled.reset()
        loggedStale = ""
        mission.reset()
        missionClaimLogged = false
        if (sentClearance != null) {
            sentClearance = null
            sender.sendObjective(null)
        }
        notices.reset()
        loggedCard = ""
        echo?.reset()
        loggedOwn = null
        loggedPhone = null
        if (stabilizer.reset() == StabilizerAction.Clear) clearScreen()
        own.reset()
        lastSentBox = null
        announcedBox = null
    }

    /** Çeviri ekrana gider; kendi altyazısı süzgeci onu hatırlar. */
    private fun send(translation: String, source: String, durationMs: Int, box: TextBox?, replaces: Boolean) {
        synchronized(lock) {
            silence.sent()
            announcedBox = box
        }
        own.record(translation, source, durationMs)
        lastSentBox = box
        // Altyazı alanından okunup çevrilen konuşma satırı (adı olmasa da) ekranda menü olmadığını gösterir: ara sahnede
        // ekran yazıları bir an menü sanılınca satır bekletilmesin (#1240). Menü etiketi konuşma satırı sayılmaz.
        if (SilenceWatch.isSpokenLine(source)) onDialogue?.invoke()
        sender.sendSubtitle(translation, durationMs, box, replaces)
    }

    private fun clearScreen() {
        own.cleared()
        sender.clear()
    }

    fun shutdown() {
        executor.shutdownNow()
    }
}

/**
 * [source], az önce çevrilen [previous] cümlesinin başına bir iki parça çöp ya da bozuk okunmuş konuşan adı eklenmiş hali
 * mi (".1- Text from Raul…", "Kat fill: And we got…", "Jason- That sounds nice.", "Strat-Iger: Ha! Never!" / "Stranger:
 * Ha! Never!!"). GitHub #1443 (beta.113, GTA 6): konuşma işareti ve renkli ad her karede başka okunuyor, aynı replik yeni
 * satır sayılıp ikinci, üçüncü kez çevriliyor ve TV'de yeniden çiziliyordu. Ek parça en çok iki sözcük ve iki nokta, tire,
 * tırnak, madde imi ya da alt çizgiyle biter (ya da hiç harf taşımaz); cümle en az iki sözcük. "Okay. Let's go." gibi
 * başına gerçek cümle eklenen satır yenidir. İkisi de geçerli konuşan adı taşıyorsa adlar birbirine benzemeli (aynı
 * cümleyi söyleyen iki kişi ayrı satırdır). Windows (IsPrefixedReread) ve Mac/iPhone (isPrefixedReread) aynı.
 */
internal fun isPrefixedReread(source: String, previous: String): Boolean {
    val before = SpeakerPrefix.split(previous)
    val body = before?.body ?: previous
    if (TextMatch.normalize(body).split(' ').count { it.isNotEmpty() } < 2) return false
    val tokens = source.split(Regex("\\s+")).filter { it.isNotEmpty() }
    var count = 1
    while (count <= 2 && count < tokens.size) {
        val extra = tokens.take(count).joinToString(" ")
        val matches = extra.length <= PREFIXED_REREAD_CHARS && sameSentence(tokens.drop(count).joinToString(" "), body)
        if (matches && (extra.none { it.isLetter() } || extra.last() in PREFIXED_REREAD_ENDS || isLowercaseCrumb(extra, tokens[count]))) {
            val after = SpeakerPrefix.split(source)
            if (before != null && after != null
                && !TextMatch.isSimilar(TextMatch.normalize(after.name), TextMatch.normalize(before.name), 0.6)) return false
            return true
        }
        count++
    }
    // İki noktası okunmamış konuşan adı ("Andre, Hey easy, tiger." / "Hey easy, tiger. Easy, tiger."; GitHub #1735
    // beta.124, GTA 6): tek, büyük harfli, sık sözcük olmayan ad parçası ve ardından büyük harfle süren aynı cümle.
    if (tokens.size > 2 && isBareName(tokens[0]) &&
        tokens[1].trimStart('"', '\'', '“', '‘').firstOrNull()?.isUpperCase() == true &&
        sameSentence(tokens.drop(1).joinToString(" "), body) &&
        (before == null || TextMatch.isSimilar(TextMatch.normalize(tokens[0]), TextMatch.normalize(before.name), 0.6))) return true
    // Konuşan adıyla okunan tek satır, az önce adsız çevrilen iki satırlık altyazının bir satırı (Hogwarts Legacy, #1443
    // beta.114: "Yes. A powerful magic … that seems / to have been lost to time." ardından "Professor Fig: Yes. A
    // powerful-magic … that seems"): ad sonradan okunmuş, satırın biri kaçmış; yeni replik değildir.
    return isNamedRow(source, before, body)
}

/**
 * [source], az önce çevrilen [previous] satırının kısalmış okunuşu mu (GitHub #1735 g1212, Windows beta.126 GTA 6): (1) adlı
 * satırın adı düşmüş cümlesi ya da cümlenin sözcük sınırından başlayan sonu ("Karim: Alright, Jason." ardından "Jason." ve
 * "Alright, Jason."; "Omar: Man, I'm sorry." ardından "I'm sorry."); renkli ad ve satırın solu bir iki karede okunmuyor, her
 * parça yeni satır sayılıp yeniden çevriliyor, TV'de replik üç kez değişiyordu. Okuma ad taşımamalı (başka konuşanın
 * "Lucia: Jason." yanıtı yenidir), en az üç harf olmalı, olumsuzluk ya da sayı eklememeli; önceki satır ad taşımıyorsa kural
 * uygulanmaz ("I swear to God, you kill me!" / "You kill me!" ayrı satırdır). (2) Cümle sonundaki "?" ya da "." tek
 * "0"/"O"/"o" okunmuş aynı cümle ("These guys didn't think of that 0"). Süre ve yer şartını hat koyar
 * ([SubtitlePipeline.SHORTENED_REREAD_MS]). Windows (IsShortenedReread) ve Mac/iPhone (isShortenedReread) aynı.
 */
internal fun isShortenedReread(source: String, previous: String): Boolean {
    if ('\n' in source) return false
    val trimmed = source.trim()
    val before = previous.trimEnd()
    if (trimmed.length > 2 && trimmed.last() in "0Oo" && trimmed[trimmed.length - 2].isWhitespace() &&
        before.isNotEmpty() && before.last() in "?.!") {
        val stem = TextMatch.normalize(trimmed.dropLast(1))
        if (stem.isNotEmpty() && stem == TextMatch.normalize(before)) return true
    }
    val named = SpeakerPrefix.split(previous) ?: return false
    // Adı düşen cümle kendisi dil notuyla başlıyorsa ("Giorgio: In Italian: Fine!…" ardından "In Italian: Fine!…"; #1735
    // g1446) okuma ad taşıyor sayılır; cümlenin aynısıysa yeni satır değildir.
    if (SpeakerPrefix.split(named.body) != null && TextMatch.normalize(trimmed) == TextMatch.normalize(named.body)) return true
    if (SpeakerPrefix.split(source) != null) return false
    val line = TextMatch.normalize(trimmed)
    val body = TextMatch.normalize(named.body)
    if (line.count { it.isLetter() } < 3 || body.isEmpty() || TextMatch.addsMeaning(source, named.body)) return false
    return line == body || body.endsWith(" $line")
}

/**
 * İki noktası okunmamış (virgül ya da ünlem okunan) konuşan adı olabilecek tek parça ("Andres", "Andre,", "Raul!"; #1735
 * g1212 "Raul! Money bags coming through."): 3-14 harf, büyük harfle başlar, küçük harf
 * taşır, yalnız harf, tire ve kesme; sık sözcük ([OcrNoise.commonWords]) ve ad olmayan başlık ("Okay", "Look", "Wait";
 * SpeakerPrefix) değil ([isPrefixedReread]). Windows (IsBareName) ve Mac/iPhone (isBareName) aynı.
 */
private fun isBareName(token: String): Boolean {
    val core = token.trimEnd(',', '!')
    return core.length in 3..PREFIXED_REREAD_CHARS && core.first().isUpperCase() && core.any { it.isLowerCase() } &&
        core.all { it.isLetter() || it == '-' || it == '\'' || it == '’' } &&
        core.lowercase(java.util.Locale.ROOT) !in OcrNoise.commonWords && SpeakerPrefix.nameOnly("$core:") != null
}

private fun isNamedRow(source: String, before: SpeakerPrefix.Split?, body: String): Boolean {
    if ('\n' in source) return false
    val after = SpeakerPrefix.split(source) ?: return false
    if (TextMatch.normalize(after.body).split(' ').count { it.isNotEmpty() } < 3) return false
    val rows = body.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
    if (rows.size < 2 || rows.none { sameSentence(after.body, it) }) return false
    return before == null || TextMatch.isSimilar(TextMatch.normalize(after.name), TextMatch.normalize(before.name), 0.6)
}

/**
 * Büyük harfle başlayan cümlenin önüne okunmuş küçük harfli çöp ("g icy You'll see…", "a I-ft Well, your pal…"; #1735 g1446):
 * küçük harf ya da rakamla başlar, noktalama taşımaz. "Okay. Let's go." gibi başına gerçek cümle eklenen satır yenidir.
 * Windows (IsLowercaseCrumb) ve Mac/iPhone (isLowercaseCrumb) aynı.
 */
private fun isLowercaseCrumb(extra: String, next: String): Boolean {
    val first = extra.firstOrNull() ?: return false
    if (!((first.isLetter() && first.isLowerCase()) || first.isDigit()) || extra.any { it in ".,!?;…" }) return false
    return next.trimStart('"', '\'', '“', '‘').firstOrNull()?.isUpperCase() == true
}

/** Başa eklenen parçanın en çok uzunluğu ([isPrefixedReread]). */
private const val PREFIXED_REREAD_CHARS = 14
/** Başa eklenen parçanın bitebileceği imler: ad ayracı ya da işaret çöpü ([isPrefixedReread]). */
private const val PREFIXED_REREAD_ENDS = ":：-–—\"“”•_|/)"

/** Adın ayrıldığı cümle, adsız okunan cümleyle aynı mı (yazı tanıma farkı kadar; olumsuzluk ya da sayı eklenmemiş). */
internal fun sameSentence(body: String, unnamed: String): Boolean {
    val a = TextMatch.normalize(body)
    val b = TextMatch.normalize(unnamed)
    if (a.isEmpty() || b.isEmpty()) return false
    return a == b || (TextMatch.isSimilar(a, b, 0.9) && !TextMatch.addsMeaning(body, unnamed) && !TextMatch.addsMeaning(unnamed, body))
}

/**
 * Altyazı alanında yazı çıkmayan pencerenin sayaçları (tanı): kaç kare geldi, kaçı okundu, okumalar boş mu döndü, satırlar
 * hangi süzgeçte kaldı, okuma hata mı verdi, menü yüzünden mi okunmadı (Mac/iPhone ve Windows: QuietReads).
 */
internal class QuietReads(val since: Long) {
    companion object {
        /** Bu kadar süre altyazı alanından yazı çıkmazsa günlüğe özet yazılır (sessizlik boyunca bu aralıkla bir satır). */
        const val REPORT_AFTER_MS = 60_000
    }

    var frames = 0
    var menu = 0
    var reads = 0
    /** Yazı tanıma alanda hiç satır bulmadı. */
    var empty = 0
    /** Satırlar kendi altyazısı, telefon yazısı, kumanda ipucu, gürültü ya da sabit satır olarak ayıklandı. */
    var filtered = 0
    /** Satırlar kaldı ama altyazı bloğu seçilmedi (sahne yazısı, kenar bildirimi). */
    var dropped = 0
    var failures = 0
    var lastError: String? = null

    fun summary(time: Long): String {
        var text = "altyazı alanında ${(time - since) / 1000} sn'dir yazı yok: $frames kare, $menu kare menü yüzünden okunmadı, " +
            "$reads okuma ($empty boş, $filtered ayıklandı, $dropped altyazı sayılmadı, $failures hata)"
        lastError?.let { text += "; son hata: $it" }
        return text
    }
}
