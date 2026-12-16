// SPDX-License-Identifier: AGPL-3.0-only
// Ayarlar'ın sayfaları (sadeleştirilmiş, 30 Kas 2026): Çeviri · Altyazı · Okuma · Cihazlar · Uygulama, Uygulama içinden Gelişmiş
// (core SettingsGroup; Mac, Windows ve iPhone ile aynı ad, sıra ve metinler). Her seçimin altında ne yaptığını söyleyen bir satır
// var. Klavye Kısayolları telefonda yok. Kurulumdaki TV girişi (HDMI) adımı da burada.
package com.couchsubs.mobile.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.couchsubs.mobile.R
import com.couchsubs.mobile.BuildConfig
import com.couchsubs.mobile.core.GamePacksChoice
import com.couchsubs.mobile.core.GamePhoneChoice
import com.couchsubs.mobile.core.ScreenTextChoice
import com.couchsubs.mobile.core.SettingsGroup
import com.couchsubs.mobile.tv.TvBrand
import com.couchsubs.mobile.Services
import com.couchsubs.mobile.account.Backend
import com.couchsubs.mobile.core.NameColorMode
import com.couchsubs.mobile.core.OverlayCover
import com.couchsubs.mobile.core.SpeakerColors
import com.couchsubs.mobile.core.SubtitleBackgroundShape
import com.couchsubs.mobile.core.SubtitleCorners
import com.couchsubs.mobile.core.SubtitlePalette
import com.couchsubs.mobile.core.SubtitlePipeline
import com.couchsubs.mobile.core.SubtitlePlacement
import com.couchsubs.mobile.core.SubtitleTextColor
import com.couchsubs.mobile.core.TranslationPace
import com.couchsubs.mobile.core.TvDisplayMode
import com.couchsubs.mobile.core.TvOverlayZoom
import com.couchsubs.mobile.remoteplay.ConsoleIpEntry
import com.couchsubs.mobile.remoteplay.LoginPasscode
import com.couchsubs.mobile.service.LiveState
import com.couchsubs.mobile.service.TranslationService
import com.couchsubs.mobile.settings.AppAppearance
import com.couchsubs.mobile.settings.AppSettings
import com.couchsubs.mobile.settings.EngineChoice
import com.couchsubs.mobile.settings.SubtitleTarget
import com.couchsubs.mobile.translation.AiModel
import com.couchsubs.mobile.translation.AiProvider
import com.couchsubs.mobile.translation.DeepLKey
import com.couchsubs.mobile.translation.KeyCheck
import com.couchsubs.mobile.translation.OnlineKeyState
import com.couchsubs.mobile.translation.aiProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Ayarlar'ın sayfaları (sadeleştirilmiş, 30 Kas 2026): beş ana bölüm (Çeviri · Altyazı · Okuma · Cihazlar · Uygulama; core
 * [SettingsGroup.MAIN] sırası), Uygulama içinden Gelişmiş ve alt sayfalar (Türkçe Seslendirme, Ek Alanlar, Oyun Profilleri).
 * iPhone PhoneSettingsSection ile aynı ad, alt yazı ve sıra.
 */
enum class SettingsPageId(val title: Int, val hint: Int, val parent: SettingsPageId? = null) {
    TRANSLATION(R.string.ss_translation, R.string.ss_translation_hint),
    SUBTITLES(R.string.ss_subtitles, R.string.ss_subtitles_hint),
    READING(R.string.ss_reading, R.string.ss_reading_hint),
    DEVICES(R.string.ss_devices, R.string.ss_devices_hint),
    APP(R.string.ss_app, R.string.ss_app_hint),
    ADVANCED(R.string.set_advanced, R.string.ss_technical, APP),
    DUBBING(R.string.set_dubbing, R.string.ss_dubbing_note, TRANSLATION),
    EXTRA_AREAS(R.string.ss_extra_areas, R.string.ss_extra_areas_note, READING),
    GAME_PROFILES(R.string.ss_game_profiles, R.string.ss_game_profiles_note, READING);

    /** Sayfanın ait olduğu bölüm (alt sayfalar üst bölümünkü; Gelişmiş kendisi). */
    val group: SettingsGroup
        get() = when (this) {
            TRANSLATION, DUBBING -> SettingsGroup.TRANSLATION
            SUBTITLES -> SettingsGroup.SUBTITLES
            READING, EXTRA_AREAS, GAME_PROFILES -> SettingsGroup.READING
            DEVICES -> SettingsGroup.DEVICES
            APP -> SettingsGroup.APP
            ADVANCED -> SettingsGroup.ADVANCED
        }

    companion object {
        /** Ayarlar kökündeki beş bölüm (dört platformda aynı sıra). */
        val MAIN: List<SettingsPageId> get() = SettingsGroup.MAIN.map(::of)

        fun of(group: SettingsGroup): SettingsPageId = when (group) {
            SettingsGroup.TRANSLATION -> TRANSLATION
            SettingsGroup.SUBTITLES -> SUBTITLES
            SettingsGroup.READING -> READING
            SettingsGroup.DEVICES -> DEVICES
            SettingsGroup.APP -> APP
            SettingsGroup.ADVANCED -> ADVANCED
        }

        /**
         * Eski bölüm kimliğinin (BASICS, APPEARANCE, ADVANCED, AREA, PACKS, DUBBING, OUTPUTS, CONSOLE; eski bağlantılar)
         * yeni sayfası. Kendi sayfası olan Türkçe Seslendirme o sayfayı açar; ötekiler [SettingsGroup.ofLegacySection] ile yeni
         * bölümü (Oyun Paketleri → Çeviri: paket seçimi orada, paket listesi Çeviri › Paketler). iPhone route(legacy:) ile aynı.
         */
        fun ofLegacySection(id: String): SettingsPageId? =
            if (id.equals("dubbing", ignoreCase = true)) DUBBING else SettingsGroup.ofLegacySection(id)?.let(::of)

        /** Kayıtlı ad (yeni sayfa adı, bölüm adı ya da eski bölüm adı) → sayfa. */
        fun named(name: String?): SettingsPageId? = name?.let { value ->
            entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: ofLegacySection(value)
        }
    }
}

/** Ayarlar'dan açılan uygulama sayfaları (gezinme MainActivity'de). */
class SettingsActions(
    val onPacks: () -> Unit = {}, val onTarget: () -> Unit = {}, val onPairing: () -> Unit = {}, val onTvInstall: () -> Unit = {},
    val onPlatform: () -> Unit = {}, val onDemo: () -> Unit = {}, val onPsn: () -> Unit = {}, val onSetupAgain: () -> Unit = {},
)

/** Bir sayfanın içeriği: başlıkta sayfanın adı, geri üst sayfaya (bölüm listesine) döner. */
@Composable
fun SettingsPage(page: SettingsPageId, onBack: () -> Unit, onOpen: (SettingsPageId) -> Unit, actions: SettingsActions) {
    ScreenScaffold(top = { TopBar(stringResource(page.title), onBack = onBack) }) {
        when (page) {
            SettingsPageId.TRANSLATION -> TranslationPage(onOpen, actions)
            SettingsPageId.SUBTITLES -> SubtitlesPage(onOpen)
            SettingsPageId.READING -> ReadingPage(onOpen)
            SettingsPageId.DEVICES -> DevicesPage(actions)
            SettingsPageId.APP -> AppPage(onOpen, actions)
            SettingsPageId.ADVANCED -> AdvancedPage()
            SettingsPageId.DUBBING -> DubbingTile()
            SettingsPageId.EXTRA_AREAS -> ExtraAreasTile()
            SettingsPageId.GAME_PROFILES -> {
                AreaProfileTile()
                GameProfilesTile()
            }
        }
    }
}

/** Ayar birimi: başlık, altında denetim, en altta isteğe bağlı açıklama (Mac DSUnit gibi). */
@Composable
private fun SettingUnit(title: String?, note: String? = null, extraNote: String? = null, control: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Tokens.Space.inline)) {
        title?.let { Text(it, style = Tokens.Type.headline, color = Tokens.Color.text) }
        control()
        note?.let { Caption(it) }
        extraNote?.let { Caption(it) }
    }
}

@Composable
private fun Caption(text: String, color: Color = Tokens.Color.secondary) = Text(text, style = Tokens.Type.caption, color = color)

/** Seçimin hazır değerlere uymadığı ("Özel (Eski Ayarınız)"): seçilemez, yalnız gösterilir; altında ne olduğu (iPhone ile aynı). */
@Composable
private fun CustomChoiceNote(note: String) {
    Column(verticalArrangement = Arrangement.spacedBy(Tokens.Space.hair)) {
        Text(stringResource(R.string.ss_pace_custom), style = Tokens.Type.headline, color = Tokens.Color.accentText)
        Caption(note)
    }
}

/** Başka sayfaya giden satır: başlık, altında bir satır açıklama, sağda ok (Paketler ›, Ek Alanlar › …; iPhone SettingsLinkRow). */
@Composable
internal fun SettingsLinkRow(title: String, note: String, detail: String? = null, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = Tokens.Control.row).clickable(role = Role.Button, onClick = onClick)
        .padding(vertical = Tokens.Space.inline),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Tokens.Space.gap)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Tokens.Space.hair)) {
            Text(title, style = Tokens.Type.headline, color = Tokens.Color.text)
            Caption(note)
        }
        detail?.let { Text(it, style = Tokens.Type.caption, color = Tokens.Color.secondary, maxLines = 1) }
        Chevron()
    }
}

// MARK: Çeviri

@Composable
private fun TranslationPage(onOpen: (SettingsPageId) -> Unit, actions: SettingsActions) {
    val settings = Services.settings
    var engine by remember { mutableStateOf(settings.engine) }
    EngineTile(settings) { engine = it }
    var pace by remember { mutableStateOf(settings.translationPace) }
    var language by remember { mutableStateOf(settings.sourceLanguage) }
    Tile(Modifier.fillMaxWidth(), spacing = Tokens.Space.unit) {
        SettingUnit(stringResource(R.string.set_speed)) {
            val paces = TranslationPace.entries
            Segmented(listOf(stringResource(R.string.set_speed_fast), stringResource(R.string.set_speed_balanced), stringResource(R.string.set_speed_accurate)),
                pace?.let { paces.indexOf(it) } ?: -1) { index ->
                settings.setTranslationPace(paces[index])
                pace = settings.translationPace
            }
            when (pace) {
                TranslationPace.FAST -> Caption(stringResource(R.string.set_speed_fast_note))
                TranslationPace.BALANCED -> Caption(stringResource(R.string.set_speed_balanced_note))
                TranslationPace.ACCURATE -> Caption(stringResource(R.string.set_speed_accurate_note))
                null -> CustomChoiceNote(stringResource(R.string.ss_pace_custom_note))
            }
        }
        // Oyunun dili; çeviri her zaman Türkçeye (çevrimiçi motorlar yalnız İngilizce oyunları çevirir; iPhone ile aynı not).
        // Oyun dili İngilizce değilken paketler hiç kullanılmaz (CS-23K2TN); Mac, iPhone ve Windows'ta aynı not.
        SettingUnit(stringResource(R.string.ss_game_language),
            stringResource(if (engine != EngineChoice.FREE) R.string.set_language_note else R.string.ss_translated_into),
            extraNote = if (language != "en") stringResource(R.string.ss_packs_english_only) else null) {
            val languages = AppSettings.GAME_LANGUAGES
            Segmented(languages.map { code -> stringResource(when (code) {
                "ja" -> R.string.set_lang_ja
                "de" -> R.string.set_lang_de
                "fr" -> R.string.set_lang_fr
                "es" -> R.string.set_lang_es
                else -> R.string.set_lang_en
            }) }, languages.indexOf(language)) { index ->
                language = languages[index]; settings.sourceLanguage = language
            }
        }
    }
    var packs by remember { mutableStateOf(settings.gamePacksChoice) }
    var askGame by remember { mutableStateOf(settings.askGame) }
    Tile(Modifier.fillMaxWidth(), spacing = Tokens.Space.unit) {
        SettingUnit(stringResource(R.string.set_packs), stringResource(when (packs) {
            GamePacksChoice.OFF -> R.string.ss_packs_off_note
            GamePacksChoice.ON -> R.string.ss_packs_on_note
            GamePacksChoice.PACK_ONLY -> R.string.set_pack_only_note
        })) {
            val choices = GamePacksChoice.entries
            Segmented(listOf(stringResource(R.string.ss_off), stringResource(R.string.ss_on), stringResource(R.string.ss_pack_only)),
                choices.indexOf(packs)) { index ->
                settings.setGamePacksChoice(choices[index])
                packs = settings.gamePacksChoice
            }
        }
        SwitchRow(stringResource(R.string.set_ask_game), stringResource(R.string.settings_ask_game_short), askGame) { askGame = it; settings.askGame = it }
    }
    Tile(Modifier.fillMaxWidth(), spacing = 0.dp) {
        SettingsLinkRow(stringResource(R.string.ss_packs), stringResource(R.string.ss_packs_note), onClick = actions.onPacks)
        SettingsLinkRow(stringResource(R.string.set_dubbing), stringResource(R.string.ss_dubbing_note)) { onOpen(SettingsPageId.DUBBING) }
    }
}

// MARK: Altyazı

@Composable
private fun SubtitlesPage(onOpen: (SettingsPageId) -> Unit) {
    val context = LocalContext.current
    val settings = Services.settings
    var target by remember { mutableStateOf(settings.target) }
    // Altyazının nerede gösterileceği tek yerde (eski Çıkış Ekranları sekmesi, Profil › Altyazı hedefi; iPhone ile aynı).
    Tile(Modifier.fillMaxWidth()) {
        SectionTitle(stringResource(R.string.ss_show_on))
        listOf(SubtitleTarget.TV, SubtitleTarget.PHONE, SubtitleTarget.BOTH, SubtitleTarget.OBS).forEach { option ->
            Tile(Modifier.fillMaxWidth(), style = if (option == target) TileStyle.ACTIVE else TileStyle.NORMAL,
                onClick = { target = option; settings.target = option }) {
                Text(stringResource(when (option) {
                    SubtitleTarget.TV -> R.string.set_out_tv
                    SubtitleTarget.PHONE -> R.string.ss_this_phone
                    SubtitleTarget.BOTH -> R.string.set_out_both
                    SubtitleTarget.OBS -> R.string.ss_stream_only
                }), style = Tokens.Type.headline, color = Tokens.Color.text)
                Caption(stringResource(when (option) {
                    SubtitleTarget.TV -> R.string.set_out_tv_note
                    SubtitleTarget.PHONE -> R.string.set_out_phone_note
                    SubtitleTarget.BOTH -> R.string.set_out_both_note
                    SubtitleTarget.OBS -> R.string.set_out_obs_note
                }))
            }
        }
        // OBS adresi Cihazlar › Yayın (OBS)'ta; seçilince oraya giden satır.
        if (target == SubtitleTarget.OBS) SettingsLinkRow(stringResource(R.string.ss_obs), stringResource(R.string.ss_obs_note)) {
            onOpen(SettingsPageId.DEVICES)
        }
    }
    LookTiles()
    if (target.usesPlacement) PlacementTile()
    Tile(Modifier.fillMaxWidth()) {
        var sent by remember { mutableStateOf(false) }
        var testNote by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(sent) { if (sent) { kotlinx.coroutines.delay(1500); sent = false } }
        if (sent) Box(Modifier.fillMaxWidth().heightIn(min = Tokens.Control.button), contentAlignment = Alignment.Center) {
            StatusLabel(stringResource(R.string.set_sent))
        } else SecondaryButton(stringResource(R.string.set_send_test), Modifier.fillMaxWidth()) {
            val waiting = target.showsOnTv && TranslationService.connectedTvs() == 0
            testNote = if (!TranslationService.testSubtitle(context, context.getString(R.string.test_subtitle_text)))
                context.getString(R.string.settings_test_needs_start)
            else if (waiting) context.getString(R.string.settings_test_tv_not_connected)
            else null
            sent = testNote == null
        }
        Caption(stringResource(R.string.ss_send_test_note))
        AnimatedNote(testNote, Tokens.Color.secondary)
    }
}

/**
 * Görünüm ve Karakter Adı (iPhone SubtitleLookTiles): önizleme, yazı boyutu, zemin rengi, zemin koyuluğu, yazı rengi, kalın yazı;
 * adı göster ve ad rengi. Her değişiklik kaydedilir ve TV'ye gider.
 */
@Composable
private fun LookTiles() {
    val context = LocalContext.current
    val settings = Services.settings
    val look = remember { LookState(settings) }
    val version = look.version
    val style = remember(version) { settings.style }
    fun test() { TranslationService.testSubtitle(context, context.getString(R.string.test_subtitle_text)) }
    Tile(Modifier.fillMaxWidth(), spacing = Tokens.Space.unit) {
        Column(verticalArrangement = Arrangement.spacedBy(Tokens.Space.gap)) {
            SectionTitle(stringResource(R.string.ss_look))
            SubtitlePreview(lines = 3, version = version)
            AnimatedVisibility(SubtitlePalette.lowContrast(style), enter = fadeIn(), exit = fadeOut()) {
                Caption(stringResource(R.string.set_low_contrast), Tokens.Color.danger)
            }
        }
        // Yazı Boyutu: 16–50 px (TV'deki boy SubtitlePalette ile eşlenir); bırakınca TV'de deneme altyazısı.
        var size by remember { mutableStateOf(SubtitlePalette.display(settings.fontSize).toFloat()) }
        SliderRow(stringResource(R.string.set_text_size), stringResource(R.string.set_px, size.toInt()), size, { value ->
            size = value
            look.change { fontSize = SubtitlePalette.fontSize(value.toInt()) }
        }, valueRange = 16f..50f, steps = 33, ends = "16" to "50", note = stringResource(R.string.ss_text_size_note),
            onValueChangeFinished = { test() })
        // Zemin Rengi: zeminsiz seçilince koyuluk 0; renk seçilince zemin yoksa Orta.
        val backgroundSelected = if (style.background == 0) null else style.backgroundColor
        val backgroundSwatch = SubtitlePalette.backgrounds.firstOrNull { it.hex == backgroundSelected }
        SettingUnit(stringResource(R.string.set_background_color),
            backgroundSwatch?.let { stringResource(R.string.set_selected, swatchName(it.name)) } ?: stringResource(R.string.ss_background_color_note)) {
            SwatchRow(SubtitlePalette.backgrounds, backgroundSelected) { swatch ->
                look.change {
                    val hex = swatch.hex
                    if (hex != null) {
                        backgroundColor = hex
                        if (tvBackground == 0) tvBackground = SubtitlePalette.darkness[1]
                    } else tvBackground = 0
                }
                test()
            }
        }
        // "Örtsün"de en yeni satır her koyulukta tam opak; ayar bunu söylemeyince "koyuluk ayarlanamıyor" sanılıyordu
        // (X ve Google Play, beta.107). Mac ve iPhone aynı not.
        val darknessNote = if (OverlayCover.darknessFixedByCover(style.placement, style.background)) stringResource(R.string.set_darkness_cover_note)
            else stringResource(R.string.ss_darkness_note)
        SettingUnit(stringResource(R.string.ss_darkness), darknessNote) {
            val level = SubtitlePalette.darknessLevel(style.background)
            Segmented(listOf(stringResource(R.string.ss_low), stringResource(R.string.set_darkness_medium), stringResource(R.string.ss_full)),
                level?.let { SubtitlePalette.darkness.indexOf(it) } ?: -1) { index ->
                if (style.background == 0) return@Segmented
                look.change { tvBackground = SubtitlePalette.darkness[index] }
                test()
            }
        }
        // Köşe (#1613): Yuvarlak ya da oyunun kendi altyazı zemini gibi Köşeli; önizleme, telefon, TV ve OBS aynı köşeyi çizer.
        SettingUnit(stringResource(R.string.settings_corners), stringResource(R.string.settings_corners_note)) {
            val corners = SubtitleCorners.entries
            Segmented(listOf(stringResource(R.string.settings_corners_round), stringResource(R.string.settings_corners_square)),
                corners.indexOf(style.corners)) { index ->
                look.change { this.corners = corners[index] }
                test()
            }
        }
        val textSelected = SubtitlePalette.textHex(style)
        val textSwatch = SubtitlePalette.texts.firstOrNull { it.hex == textSelected }
        SettingUnit(stringResource(R.string.set_text_color),
            textSwatch?.let { stringResource(R.string.set_selected, swatchName(it.name)) } ?: stringResource(R.string.ss_text_color_note)) {
            SwatchRow(SubtitlePalette.texts, textSelected) { swatch ->
                look.change {
                    textHex = swatch.hex
                    textColor = if (swatch.hex == "#FFE066") SubtitleTextColor.YELLOW else SubtitleTextColor.WHITE
                }
                test()
            }
        }
        var bold by remember { mutableStateOf(settings.bold) }
        SwitchRow(stringResource(R.string.ss_bold), stringResource(R.string.ss_bold_note), bold) { bold = it; look.change { this.bold = it } }
    }
    Tile(Modifier.fillMaxWidth(), spacing = Tokens.Space.unit) {
        SectionTitle(stringResource(R.string.set_character_name))
        var names by remember { mutableStateOf(settings.showSpeakerNames) }
        SwitchRow(stringResource(R.string.ss_show_name), stringResource(R.string.ss_show_name_note), names) {
            names = it; look.change { showSpeakerNames = it }
        }
        // Ad Rengi: Yazıyla Aynı (konuşan rengi kapalı), Tek Renk, Karaktere Göre ya da Tüm Satır (Mac ve iPhone ile aynı).
        val mode = remember(version) { settings.nameColorChoice }
        SettingUnit(stringResource(R.string.ss_name_color), if (mode == NameColorMode.TEXT) stringResource(R.string.set_name_same_note) else null) {
            val modes = listOf(NameColorMode.TEXT, NameColorMode.SINGLE, NameColorMode.SPEAKER, NameColorMode.LINE)
            Segmented(listOf(stringResource(R.string.set_name_same), stringResource(R.string.set_name_single), stringResource(R.string.set_name_speaker),
                stringResource(R.string.set_name_line)), modes.indexOf(mode)) { index ->
                val chosen = modes[index]
                look.change { setNameColorChoice(chosen) }
                TranslationService.setSpeakerColors(chosen != NameColorMode.TEXT)
                test()
            }
            when (mode) {
                NameColorMode.TEXT -> {}
                NameColorMode.SINGLE -> SwatchRow(SubtitlePalette.names, style.nameHex ?: SubtitlePalette.names[0].hex) { swatch ->
                    look.change { nameHex = swatch.hex }
                    test()
                }
                NameColorMode.SPEAKER, NameColorMode.LINE -> CharacterColors(style.characterColors) { key, hex ->
                    look.change { characterColors = characterColors + (key to hex) }
                    test()
                }
            }
        }
    }
}

/** Türkçenin Yeri (yalnız TV ve OBS): Örtsün, Üstünde, Altında, Sabit; Sabit'te ekrandaki yükseklik (iPhone ile aynı). */
@Composable
private fun PlacementTile() {
    val context = LocalContext.current
    val settings = Services.settings
    var placement by remember { mutableStateOf(settings.tvPlacement) }
    var bottomPercent by remember { mutableStateOf(settings.tvBottomPercent.toFloat()) }
    Tile(Modifier.fillMaxWidth(), spacing = Tokens.Space.unit) {
        val placements = listOf(SubtitlePlacement.COVER, SubtitlePlacement.ABOVE, SubtitlePlacement.BELOW, SubtitlePlacement.FIXED)
        SettingUnit(stringResource(R.string.ss_placement), stringResource(when (placement) {
            SubtitlePlacement.COVER -> R.string.ss_placement_cover_note
            SubtitlePlacement.ABOVE -> R.string.ss_placement_above_note
            SubtitlePlacement.BELOW -> R.string.ss_placement_below_note
            SubtitlePlacement.FIXED -> R.string.ss_placement_fixed_note
        })) {
            Caption(stringResource(R.string.ss_placement_note))
            Segmented(listOf(stringResource(R.string.settings_placement_cover), stringResource(R.string.settings_placement_above),
                stringResource(R.string.settings_placement_below), stringResource(R.string.settings_placement_fixed)),
                placements.indexOf(placement).coerceAtLeast(0)) {
                placement = placements[it]
                settings.tvPlacement = placement
            }
        }
        if (placement == SubtitlePlacement.FIXED) {
            SliderRow(stringResource(R.string.settings_position_height), "%${bottomPercent.toInt()}", bottomPercent,
                { bottomPercent = it; settings.tvBottomPercent = it.toInt() }, valueRange = 0f..85f,
                note = stringResource(R.string.settings_placement_fixed_note),
                onValueChangeFinished = { TranslationService.testSubtitle(context, context.getString(R.string.test_subtitle_text)) })
        }
    }
}

// MARK: Okuma

@Composable
private fun ReadingPage(onOpen: (SettingsPageId) -> Unit) {
    val settings = Services.settings
    var resets by remember { mutableStateOf(0) }
    androidx.compose.runtime.key(resets) { AreaTile() }
    // Alanları Sıfırla: okuma alanı Alt hazır seçimine döner (Mac ve iPhone ile aynı).
    SecondaryButton(stringResource(R.string.set_reset_areas)) {
        settings.selectAreaPreset(com.couchsubs.mobile.core.AreaPreset.BOTTOM)
        resets++
    }
    var screenText by remember { mutableStateOf(settings.screenTextChoice) }
    var buttonPrompts by remember { mutableStateOf(settings.translatesButtonPrompts) }
    var phone by remember { mutableStateOf(settings.gamePhoneChoice) }
    val fullScreen = remember(resets) { settings.areaPreset == com.couchsubs.mobile.core.AreaPreset.FULL }
    Tile(Modifier.fillMaxWidth(), spacing = Tokens.Space.unit) {
        // Ekran yazıları: yedi eski anahtarın yerine tek seçim. Eski değerler uymuyorsa Özel görünür, seçilemez, dokunulmaz.
        SettingUnit(stringResource(R.string.ss_screen_text)) {
            val choices = ScreenTextChoice.SELECTABLE
            Segmented(listOf(stringResource(R.string.ss_off), stringResource(R.string.ss_objectives), stringResource(R.string.ss_all)),
                choices.indexOf(screenText)) { index ->
                settings.setScreenTextChoice(choices[index])
                screenText = settings.screenTextChoice
                buttonPrompts = settings.translatesButtonPrompts
            }
            when (screenText) {
                ScreenTextChoice.OFF -> Caption(stringResource(R.string.ss_st_off_note))
                ScreenTextChoice.MISSION_AND_HELP -> Caption(stringResource(R.string.ss_st_mission_note))
                ScreenTextChoice.ALL -> Caption(stringResource(R.string.ss_st_all_note))
                ScreenTextChoice.CUSTOM -> CustomChoiceNote(stringResource(R.string.ss_st_custom_note))
            }
            // Görev ve İpuçları'nın alt anahtarı (#1662; screenTextHelp): kapalıyken tuş çubukları, sekme adları ve yardım
            // kutuları çevrilmez, görev kartı çevrilir. Mac, Windows ve iPhone'da aynı yerde.
            if (screenText == ScreenTextChoice.MISSION_AND_HELP) {
                SwitchRow(stringResource(R.string.ss_st_button_prompts), stringResource(R.string.ss_st_button_prompts_note), buttonPrompts) {
                    settings.setTranslatesButtonPrompts(it)
                    buttonPrompts = settings.translatesButtonPrompts
                }
            }
            // Okuma alanı Tam ekranken otomatik ekran yazısı çalışmaz (TranslationService.offerScreenText; #1385).
            if (screenText != ScreenTextChoice.OFF && fullScreen) Caption(stringResource(R.string.ss_st_full_note), Tokens.Color.accentText)
        }
        // Otomatik telefon okumasına ve "Ekranı çevir"e uygulanır; varsayılan Yanda Panel (dört platformda aynı).
        SettingUnit(stringResource(R.string.ss_phone), stringResource(when (phone) {
            GamePhoneChoice.OFF -> R.string.ss_phone_off_note
            GamePhoneChoice.PANEL -> R.string.ss_phone_panel_note
            GamePhoneChoice.BUBBLES -> R.string.ss_phone_bubbles_note
        })) {
            val choices = GamePhoneChoice.entries
            Segmented(listOf(stringResource(R.string.ss_off), stringResource(R.string.settings_phone_messages_panel),
                stringResource(R.string.settings_phone_messages_bubbles)), choices.indexOf(phone)) { index ->
                settings.setGamePhoneChoice(choices[index])
                phone = settings.gamePhoneChoice
            }
        }
    }
    Tile(Modifier.fillMaxWidth(), spacing = 0.dp) {
        val extra = remember { settings.extraAreas.size }
        SettingsLinkRow(stringResource(R.string.ss_extra_areas), stringResource(R.string.ss_extra_areas_note),
            detail = extra.takeIf { it > 0 }?.toString()) { onOpen(SettingsPageId.EXTRA_AREAS) }
        SettingsLinkRow(stringResource(R.string.ss_game_profiles), stringResource(R.string.ss_game_profiles_note)) { onOpen(SettingsPageId.GAME_PROFILES) }
    }
}


// MARK: Altyazı Görünümü

/** Önizlemedeki örnek satırlar (Mac SubtitleSample ile aynı). */
private val sampleLines = listOf("Jason" to "Tamam. Gidelim.", "Lucia" to "Yakınımda kal. Bunu birlikte yapacağız.", "Cal" to "Bir sürü silah sesi duyuyorum!")

private fun color(hex: String?): Color? = SubtitlePalette.rgb(hex)?.let { Color(it.first.toFloat(), it.second.toFloat(), it.third.toFloat()) }

/** Görünüm sayfasının durumu: her değişiklik kaydedilir ve TV'ye gider (style olayı; ayar dinleyicisi gönderir). */
private class LookState(val settings: AppSettings) {
    var version by mutableStateOf(0)
    fun change(action: AppSettings.() -> Unit) {
        settings.action()
        // Konuşan rengi yalnız adı boyar (yeni arayüz; Mac ve iPhone ile aynı).
        settings.nameOnly = true
        version++
    }
}

/** TV önizlemesi: oyun sahnesi üstünde altyazı kutuları, ayarların renk ve boyuyla (Mac SubtitlePreviewBox gibi). */
@Composable
private fun SubtitlePreview(lines: Int, version: Int = 0) {
    val settings = Services.settings
    val style = remember(version) { settings.style }
    val showNames = remember(version) { settings.showSpeakerNames }
    val speakerColors = remember(version) { settings.speakerColors }
    val display = SubtitlePalette.display(style.fontSize)
    val text = color(SubtitlePalette.textHex(style)) ?: Color.White
    val plate = color(style.backgroundColor) ?: Color.Black
    // Perde önizlemesi: sıcak oyun sahnesi, 16:9, 20 köşe, ekran çerçevesi (tasarim.json screenFrame).
    val shape = RoundedCornerShape(Tokens.Radius.preview)
    Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(shape).border(4.dp, Tokens.Color.screenFrame, shape)) {
    PerdeScene()
    Column(
        Modifier.fillMaxSize().padding(Tokens.Space.gap),
        verticalArrangement = Arrangement.spacedBy(Tokens.Space.hair, Alignment.Bottom), horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val shown = sampleLines.take(lines)
        shown.forEachIndexed { index, (who, line) ->
            // Zemin TV'deki gibi (OverlayCover.boxOpacity; Mac ve iPhone önizlemesi aynı): "Örtsün"de en alttaki (en yeni)
            // satır her koyulukta tam opak, önceki satırlar koyuluğun %83'ü. Eskiden hepsi koyulukla çiziliyordu.
            val background = plate.copy(alpha = OverlayCover.boxOpacity(style.background, style.placement == SubtitlePlacement.COVER,
                current = index == shown.size - 1).toFloat())
            val name = when {
                !speakerColors || style.nameColorMode == NameColorMode.TEXT -> text
                style.nameColorMode == NameColorMode.SINGLE -> color(style.nameHex ?: SubtitlePalette.names[0].hex) ?: text
                else -> color(style.characterColors[who.lowercase()] ?: SubtitlePalette.names[(index + 1) % SubtitlePalette.names.size].hex) ?: text
            }
            Text(buildAnnotatedString {
                if (showNames) withStyle(SpanStyle(color = name)) { append("$who: ") }
                withStyle(SpanStyle(color = if (speakerColors && style.nameColorMode == NameColorMode.LINE) name else text)) { append(line) }
            }, style = Tokens.Type.body.copy(fontSize = (display * 0.5f).sp, lineHeight = (display * 0.62f).sp,
                fontWeight = if (style.bold) FontWeight.Bold else FontWeight.SemiBold,
                shadow = if (style.background == 0) Shadow(Color.Black.copy(alpha = 0.85f), blurRadius = 3f) else null),
                textAlign = TextAlign.Center,
                modifier = Modifier.background(background, RoundedCornerShape(style.corners.pick(4.dp, 0.dp))).padding(horizontal = Tokens.Space.inline, vertical = Tokens.Space.hair))
        }
    }
    }
}

/** Renk yuvarlakları: seçiliyken sarı halka; "Zeminsiz" çizgili. Ekran okuyucu rengin adını okur. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SwatchRow(swatches: List<SubtitlePalette.Swatch>, selected: String?, size: Int = 32, pick: (SubtitlePalette.Swatch) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Tokens.Space.hair), verticalArrangement = Arrangement.spacedBy(Tokens.Space.hair)) {
        swatches.forEach { swatch ->
            val on = swatch.hex == selected
            val label = swatchName(swatch.name)
            Box(Modifier.size(Tokens.Control.touch).clip(CircleShape)
                .selectable(selected = on, role = Role.RadioButton) { pick(swatch) }
                .semantics { contentDescription = label },
                contentAlignment = Alignment.Center) {
                if (on) Box(Modifier.size((size + 10).dp).border(2.dp, Tokens.Color.accent, CircleShape))
                val fill = color(swatch.hex)
                Box(Modifier.size(size.dp).clip(CircleShape).background(fill ?: Tokens.Color.surface2)
                    .border(1.dp, Tokens.Color.borderStrong, CircleShape), contentAlignment = Alignment.Center) {
                    if (fill == null) Box(Modifier.size(width = (size * 1.2).dp, height = 2.dp).background(Tokens.Color.danger))
                }
            }
        }
    }
}

/** Renk adının ekrandaki karşılığı (Mac kataloğundaki İngilizce adlar). */
@Composable
private fun swatchName(name: String): String = stringResource(when (name) {
    "Black" -> R.string.set_color_black
    "Navy" -> R.string.set_color_navy
    "Dark Gray" -> R.string.set_color_dark_gray
    "Brown" -> R.string.set_color_brown
    "White" -> R.string.settings_color_white
    "Cream" -> R.string.set_color_cream
    "No Background" -> R.string.set_color_no_background
    "Yellow" -> R.string.settings_color_yellow
    "Light Blue" -> R.string.set_color_light_blue
    "Amber" -> R.string.set_color_amber
    "Turquoise" -> R.string.set_color_turquoise
    "Pink" -> R.string.set_color_pink
    "Purple" -> R.string.set_color_purple
    "Green" -> R.string.set_color_green
    "Orange" -> R.string.set_color_orange
    "Red" -> R.string.set_color_red
    else -> R.string.set_color_blue
})


/** "Karaktere Göre": bu oturumda görülen (ve rengi seçilmiş) karakterler, en çok 12; her birinin rengi seçilir. */
@Composable
private fun CharacterColors(chosen: Map<String, String>, pick: (String, String) -> Unit) {
    val known = SpeakerColors.session.known
    val keys = (known.map { it.first } + chosen.keys.sorted()).distinct().take(12)
    keys.forEach { key ->
        val current = chosen[key] ?: known.firstOrNull { it.first == key }?.second
        Column(verticalArrangement = Arrangement.spacedBy(Tokens.Space.hair)) {
            Text(key.replaceFirstChar { it.titlecase(java.util.Locale.getDefault()) }, style = Tokens.Type.headline,
                color = color(current) ?: Tokens.Color.text)
            SwatchRow(SubtitlePalette.names, current?.uppercase(), size = 24) { swatch -> swatch.hex?.let { pick(key, it) } }
        }
    }
    Text(stringResource(if (keys.isEmpty()) R.string.set_characters_empty else R.string.set_characters_more),
        style = Tokens.Type.caption, color = Tokens.Color.secondary)
}


/** Çeviri motoru: Ücretsiz, DeepL, Gemini, Diğer (OpenAI / Claude / DeepSeek / yerel model); anahtar denenip kaydedilir (iPhone ile aynı). */
@Composable
private fun EngineTile(settings: AppSettings, onEngine: (EngineChoice) -> Unit = {}) {
    val context = LocalContext.current
    var engine by remember { mutableStateOf(settings.engine) }
    // Anahtar kaydedilmeden önce denenir (iPhone gibi): yalnız kabul edilen anahtar gizli depoya yazılır.
    var key by remember(engine) { mutableStateOf("") }
    var saved by remember(engine) { mutableStateOf(!settings.apiKey(engine).isNullOrBlank()) }
    var checking by remember { mutableStateOf(false) }
    var keyRejected by remember(engine) { mutableStateOf(false) }
    var keyNotStored by remember(engine) { mutableStateOf(false) }
    // Reddedilen DeepL anahtarının nedeni (geçersiz karakter, HTTP kodu, ağ yok); Mac ve iPhone ile aynı metinler.
    var deepLRejection by remember(engine) { mutableStateOf<KeyCheck.DeepLUsage?>(null) }
    // Reddedilen yapay zekâ anahtarının nedeni (anahtar geçersiz ya da hizmete ulaşılamadı); Mac, Windows ve iPhone ile aynı metinler.
    var aiRejection by remember(engine) { mutableStateOf<OnlineKeyState?>(null) }
    // Kaydedilen anahtarın denemesi kota, model reddi ya da dakikalık sınırla bittiyse anahtarın altındaki not (X @rithimfall).
    var keyNote by remember(engine) { mutableStateOf<Int?>(null) }
    val scope = rememberCoroutineScope()
    val segment = when (engine) {
        EngineChoice.FREE -> 0
        EngineChoice.DEEPL -> 1
        EngineChoice.GEMINI -> 2
        else -> 3
    }
    fun choose(choice: EngineChoice) {
        engine = choice
        settings.engine = choice
        onEngine(choice)
    }
    Tile(Modifier.fillMaxWidth()) {
        SettingUnit(stringResource(R.string.ss_engine), stringResource(R.string.ss_engine_note)) {}
        var paidTranslation by remember { mutableStateOf(settings.paidTranslationEnabled) }
        SwitchRow("Çevrimiçi çeviriye izin ver", "Seçili sağlayıcı ücret uygulayabilir.", paidTranslation) {
            paidTranslation = it
            settings.paidTranslationEnabled = it
        }
        Segmented(listOf(stringResource(R.string.engine_free_short), "DeepL", "Gemini", stringResource(R.string.engine_other)), segment) { index ->
            choose(when (index) {
                0 -> EngineChoice.FREE
                1 -> EngineChoice.DEEPL
                2 -> EngineChoice.GEMINI
                else -> if (engine == EngineChoice.CLAUDE || engine == EngineChoice.DEEPSEEK || engine == EngineChoice.LOCAL) engine else EngineChoice.OPENAI
            })
        }
        // Diğer: OpenAI, Claude, DeepSeek ya da yerel model (aynı ağdaki bilgisayarda Ollama / LM Studio; iPhone ile aynı).
        if (segment == 3) Text(stringResource(R.string.ss_other_engine), style = Tokens.Type.headline, color = Tokens.Color.text)
        if (segment == 3) Segmented(listOf("OpenAI", "Claude", "DeepSeek", stringResource(R.string.engine_local)),
            when (engine) { EngineChoice.CLAUDE -> 1; EngineChoice.DEEPSEEK -> 2; EngineChoice.LOCAL -> 3; else -> 0 }) {
            choose(when (it) { 1 -> EngineChoice.CLAUDE; 2 -> EngineChoice.DEEPSEEK; 3 -> EngineChoice.LOCAL; else -> EngineChoice.OPENAI })
        }
        if (engine == EngineChoice.OPENAI || engine == EngineChoice.CLAUDE || engine == EngineChoice.DEEPSEEK) Caption(stringResource(R.string.ss_other_engine_note))
        // Ücretsiz çeviri zayıf kalıyor; ücretsiz Gemini anahtarı en kolay iyileştirme (Mac ve iPhone ile aynı öneri).
        if (engine == EngineChoice.FREE) {
            Text(stringResource(R.string.set_free_gemini), style = Tokens.Type.body, color = Tokens.Color.text)
            SecondaryButton(stringResource(R.string.set_free_gemini_button)) {
                choose(EngineChoice.GEMINI)
                open(context, context.getString(R.string.url_gemini_key))
            }
        }
        // Çevrimiçi motorlar yalnız İngilizce oyunları çevirir (Mac ve iPhone ile aynı uyarı).
        if (engine != EngineChoice.FREE && settings.sourceLanguage != "en")
            Text(stringResource(R.string.set_language_note), style = Tokens.Type.caption, color = Tokens.Color.secondary)
        // Model seçimi üç hizmette de var (Mac ve Windows ile aynı liste ve varsayılanlar); yerel modelde ad yazılır.
        engine.aiProvider?.takeIf { it != AiProvider.LOCAL }?.let { provider -> androidx.compose.runtime.key(provider) { AiModelChoice(settings, provider) } }
        if (engine == EngineChoice.LOCAL) LocalAiSection(settings)
        if (engine != EngineChoice.FREE && engine != EngineChoice.LOCAL) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TileLabel(stringResource(R.string.settings_key_for, engineName(context)))
                Spacer(Modifier.weight(1f))
                AnimatedVisibility(saved, enter = fadeIn(), exit = fadeOut()) { StatusLabel(stringResource(R.string.settings_key_saved)) }
            }
            if (saved) {
                GhostButton(stringResource(R.string.settings_key_remove)) {
                    settings.setApiKey(engine, null)
                    saved = false
                    keyNote = null
                }
                AnimatedNote(keyNote?.let { stringResource(it) })
                // Mac ve Windows'taki kullanım satırı (#625): kayıtlı DeepL anahtarının bu ayki karakter kullanımı.
                if (engine == EngineChoice.DEEPL) DeepLUsageNote(settings)
            } else {
                Field(key, { key = it; keyRejected = false; keyNotStored = false; deepLRejection = null; aiRejection = null }, stringResource(R.string.settings_key), secret = true)
                SecondaryButton(stringResource(if (checking) R.string.settings_key_checking else R.string.settings_key_save),
                    enabled = !checking && key.isNotBlank()) {
                    val choice = engine
                    // Anahtardaki görünmez karakterler (araya giren boşluk, satır sonu, bölünmez boşluk…) her yerden silinir.
                    val typed = DeepLKey.clean(key)
                    checking = true
                    keyRejected = false
                    keyNotStored = false
                    deepLRejection = null
                    aiRejection = null
                    keyNote = null
                    scope.launch {
                        if (!settings.paidTranslationEnabled || settings.nativeTurkishDubbing) {
                            val stored = withContext(Dispatchers.IO) { settings.storeApiKey(choice, typed) }
                            checking = false
                            if (engine == choice) {
                                saved = stored
                                keyNotStored = !stored
                                if (stored) key = ""
                            }
                            return@launch
                        }
                        val logName = choice.aiProvider?.id ?: "deepl"
                        Backend.breadcrumb("API anahtarı testi başladı: $logName")
                        var deepL: KeyCheck.DeepLUsage? = null
                        val state = withContext(Dispatchers.IO) {
                            val provider = choice.aiProvider
                            if (provider == null) KeyCheck.deepLUsage(typed).also { deepL = it }.state
                            else {
                                val model = AiModel.selected(AiModel.load(context)[provider.id].orEmpty(), settings.aiModel(provider))
                                if (model == null) OnlineKeyState.UNREACHABLE else KeyCheck.ai(provider, typed, model)
                            }
                        }
                        if (state != OnlineKeyState.VALID) Backend.breadcrumb("API anahtarı testi sonucu: $logName ${deepL?.logDescription ?: state}")
                        if (!KeyCheck.accepted(state)) {
                            deepLRejection = deepL
                            if (choice.aiProvider != null) aiRejection = state
                        }
                        // Hizmet kabul etse de Keystore'a yazılamayan anahtar kayıtlı sayılmaz (Mac ile aynı).
                        val stored = KeyCheck.accepted(state) && withContext(Dispatchers.IO) { settings.storeApiKey(choice, typed) }
                        if (KeyCheck.accepted(state) && !stored) Backend.breadcrumb("API anahtarı gizli depoya kaydedilemedi: $logName")
                        checking = false
                        if (stored) {
                            if (engine == choice) {
                                saved = true
                                key = ""
                                keyNote = keySavedNote(state, choice)
                            }
                        } else if (engine == choice) {
                            if (KeyCheck.accepted(state)) keyNotStored = true else keyRejected = true
                        }
                    }
                }
                AnimatedNote(when {
                    keyNotStored -> stringResource(R.string.settings_key_not_stored)
                    keyRejected -> deepLRejection?.let { deepLUsageText(it) }
                        ?: aiRejection?.let(::onlineIssueReason)?.let { stringResource(it, engineName(context)) }
                        ?: stringResource(R.string.settings_key_rejected)
                    else -> null
                })
            }
        }
        Text(stringResource(R.string.settings_engine_note), style = Tokens.Type.caption, color = Tokens.Color.secondary)
    }
}


/**
 * Kaydedilen yapay zekâ anahtarının denemesi hatayla bittiyse anahtarın altındaki notun metni: anahtar yine kaydedilir
 * (kota geçici olabilir) ama kullanıcı sorunu çeviri başlamadan görür (X @rithimfall: yeni Gemini anahtarı 429 aldı,
 * uyarısız kaydedildi; Gemini hiç çalışmadı). Kota: Gemini'de proje/ücretsiz kullanım, diğerlerinde bakiye; model reddi:
 * diğer model; dakikalık sınır: meşgul. Diğer durumlarda null. Mac/iPhone OnlineIssueText.keySavedNote, Windows
 * Contracts.KeySavedNote ile aynı.
 */
internal fun keySavedNote(state: OnlineKeyState, engine: EngineChoice): Int? {
    if (engine.aiProvider == null || engine == EngineChoice.LOCAL) return null
    return when (state) {
        OnlineKeyState.QUOTA_EXCEEDED -> if (engine == EngineChoice.GEMINI) R.string.settings_key_note_quota_gemini else R.string.settings_key_note_quota
        OnlineKeyState.MODEL_REJECTED -> R.string.settings_key_note_model
        OnlineKeyState.BUSY -> R.string.settings_key_note_busy
        else -> null
    }
}


/** OBS katmanı adresi (Mac ve Windows'taki gibi adres görünür ve kopyalanır; telefonda ayrıca paylaşılır). Erişim anahtarı Gelişmiş'te yenilenir. */
@Composable
private fun ObsAddress() {
    val context = LocalContext.current
    var address by remember { mutableStateOf(TranslationService.viewerAddress()) }
    var addressCopied by remember { mutableStateOf(false) }
    LaunchedEffect(addressCopied) {
        if (addressCopied) {
            kotlinx.coroutines.delay(1500)
            addressCopied = false
        }
    }
    address?.let { shown ->
        androidx.compose.foundation.text.selection.SelectionContainer {
            Text(shown, style = Tokens.Type.caption.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace), color = Tokens.Color.text)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(Tokens.Space.gap)) {
            SecondaryButton(stringResource(if (addressCopied) R.string.history_copied else R.string.history_copy), Modifier.weight(1f)) {
                context.getSystemService(android.content.ClipboardManager::class.java)?.setPrimaryClip(android.content.ClipData.newPlainText("CouchSubs", shown))
                addressCopied = true
            }
            SecondaryButton(stringResource(R.string.share), Modifier.weight(1f)) {
                val send = android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(android.content.Intent.EXTRA_TEXT, shown)
                runCatching { context.startActivity(android.content.Intent.createChooser(send, null)) }
            }
        }
    }
    if (LiveState.status.collectAsState().value.legacyTv) Text(stringResource(R.string.tv_legacy_warning))
}

// MARK: Cihazlar

@Composable
private fun DevicesPage(actions: SettingsActions) {
    val context = LocalContext.current
    val settings = Services.settings
    var xboxAudio by remember { mutableStateOf(settings.xboxAudioOnDevice) }
    Tile(Modifier.fillMaxWidth(), spacing = 0.dp) {
        Column(Modifier.padding(vertical = Tokens.Space.gap), verticalArrangement = Arrangement.spacedBy(Tokens.Space.hair)) {
            SectionTitle(stringResource(R.string.ss_console))
            Caption(stringResource(R.string.ss_console_note))
        }
        RowItem(stringResource(R.string.platform_setting), stringResource(if (settings.xbox) R.string.platform_xbox else R.string.platform_ps),
            onClick = actions.onPlatform) { if (settings.xbox) Pill(stringResource(R.string.beta)) }
        if (settings.xbox) RowItem("Xbox", settings.xboxConsole?.name ?: stringResource(R.string.profile_not_paired), onClick = actions.onPairing)
        else {
            RowItem(stringResource(R.string.settings_ps5), settings.console?.name ?: stringResource(R.string.profile_not_paired), onClick = actions.onPairing)
            RowItem(stringResource(R.string.profile_psn),
                stringResource(if (settings.accountId != null) R.string.profile_psn_linked_short else R.string.profile_psn_missing), onClick = actions.onPsn)
        }
        // Yalnız Xbox: uzaktan oynatmada Xbox sesi istemciye verip TV'yi susturabilir (PS5'te ses TV'de kalır).
        if (settings.xbox) Box(Modifier.padding(vertical = Tokens.Space.gap)) {
            SwitchRow(stringResource(R.string.settings_xbox_audio), stringResource(R.string.settings_xbox_audio_short), xboxAudio) {
                xboxAudio = it; settings.xboxAudioOnDevice = it
            }
        }
    }
    XboxSignOutRow()
    PsnSignOutRow()
    // "IP Adresi Gir": PS5'in ağdaki adresi değişince (modem yeni adres verdi) kayıtlı PS5 yazılan adrese taşınır; çeviri
    // sürüyorsa yeni adresle yeniden bağlanılır (Mac, iPhone, Windows ile aynı).
    val savedConsole = settings.console
    if (!settings.xbox && savedConsole != null) {
        var host by remember { mutableStateOf(savedConsole.host) }
        var entering by remember { mutableStateOf(false) }
        var typed by remember { mutableStateOf("") }
        var invalid by remember { mutableStateOf(false) }
        Tile(Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TileLabel(stringResource(R.string.settings_ps5))
                Spacer(Modifier.weight(1f))
                Text(host, style = Tokens.Type.caption, color = Tokens.Color.secondary)
            }
            SecondaryButton(stringResource(R.string.tv_enter_ip)) { entering = !entering; invalid = false }
            if (entering) {
                Field(typed, { typed = it; invalid = false }, stringResource(R.string.tv_enter_ip),
                    keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri), placeholder = stringResource(R.string.target_ip_hint))
                if (invalid) Caption(stringResource(R.string.address_invalid))
                PrimaryButton(stringResource(R.string.save), enabled = typed.isNotBlank()) {
                    val current = settings.console
                    val moved = current?.let { ConsoleIpEntry.apply(it, typed) }
                    if (moved == null) { invalid = true; return@PrimaryButton }
                    settings.console = moved
                    host = moved.host
                    typed = ""
                    entering = false
                    TranslationService.reconnect()
                }
            }
        }
    }
    // İkinci hesabın PS5 giriş şifresi: yalnız 4 hane gizli depoya (Keystore) yazılır; silinince kaldırılır.
    if (!settings.xbox) {
        var passcode by remember { mutableStateOf(settings.loginPasscode ?: "") }
        Tile(Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TileLabel(stringResource(R.string.settings_passcode))
                Spacer(Modifier.weight(1f))
                if (LoginPasscode.normalized(passcode) != null) StatusLabel(stringResource(R.string.settings_key_saved))
            }
            Field(passcode, { value ->
                passcode = value.filter { it in '0'..'9' }.take(LoginPasscode.LENGTH)
                settings.loginPasscode = passcode
            }, stringResource(R.string.settings_passcode_field), secret = true,
                keyboard = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
            Caption(stringResource(R.string.settings_passcode_note))
        }
    }
    TvCard(actions)
    // Kurulumda seçilen TV girişi; değişince TV uygulaması o girişi açar (style.hdmiInput; Mac ile aynı koşul).
    if (settings.asksTvInput) Tile(Modifier.fillMaxWidth()) {
        var hdmi by remember { mutableStateOf(settings.hdmiInput) }
        SettingUnit(stringResource(R.string.set_hdmi), stringResource(R.string.ss_hdmi_note)) {
            Segmented((1..4).map { stringResource(R.string.set_hdmi_n, it) }, (hdmi ?: 0) - 1) { index ->
                hdmi = index + 1
                settings.hdmiInput = hdmi
                TranslationService.testSubtitle(context, context.getString(R.string.test_subtitle_text))
            }
        }
    }
    Tile(Modifier.fillMaxWidth()) {
        SectionTitle(stringResource(R.string.ss_obs))
        Caption(stringResource(R.string.ss_obs_note))
        ObsAddress()
    }
    SecondScreenTile()
}

/**
 * Eşli TV kartı (eski Çıkış Ekranları): ad, TV uygulamasının durumu, "Eşli" rozeti; Deneme Altyazısı Gönder ve TV'yi Eşleştir /
 * TV'de CouchSubs'ı Aç; TV'yi değiştir, eşleşmeyi kaldır; TV uygulamasını kur.
 */
@Composable
private fun TvCard(actions: SettingsActions) {
    val context = LocalContext.current
    val settings = Services.settings
    val live by LiveState.status.collectAsState()
    val onTarget = actions.onTarget
    Tile(Modifier.fillMaxWidth()) {
        var tvRevision by remember { mutableStateOf(0) }
        val pairedTv = remember(tvRevision) { settings.installedTv }
        val pairedName = remember(tvRevision) { settings.tvName }
        val hasTv = pairedTv != null || pairedName != null
        val waitingText = pairedTvWaitingText()
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Tokens.Space.gap)) {
            TileIcon(CouchIcons.Tv)
            Column(Modifier.weight(1f)) {
                Text(pairedName ?: "TV", style = Tokens.Type.headline, color = Tokens.Color.text)
                pairedTv?.let { Text(pairedTvDetail(it), style = Tokens.Type.caption, color = Tokens.Color.tertiary) }
                val version = pairedTv?.version?.takeIf { it.isNotEmpty() }
                Text(when {
                    !hasTv -> stringResource(R.string.set_not_set_up)
                    live.connectedTvs > 0 && version != null -> stringResource(R.string.set_tv_app_connected, version)
                    live.connectedTvs > 0 -> stringResource(R.string.set_connected)
                    else -> waitingText
                }, style = Tokens.Type.caption, color = Tokens.Color.secondary)
            }
            if (hasTv) StatusLabel(stringResource(R.string.set_linked), ok = live.connectedTvs > 0)
        }
        var sent by remember { mutableStateOf(false) }
        var testNote by remember { mutableStateOf<String?>(null) }
        var pairingOpened by remember { mutableStateOf(false) }
        var openingApp by remember { mutableStateOf(false) }
        var openFailed by remember { mutableStateOf(false) }
        var justConnected by remember { mutableStateOf(false) }
        // "TV'yi Eşleştir" / "Deneme Altyazısı Gönder" eşli TV'ye ulaşamadı: kart açık hata gösterir.
        var unreachableHost by remember { mutableStateOf<String?>(null) }
        val cardScope = rememberCoroutineScope()
        // Eylemden önce eşli TV yoklanır; ulaşılamazsa hata gösterilir, eylem yapılmaz (TV yeni adreste bulunursa sürer).
        fun whenReachable(action: () -> Unit) {
            if (pairedTv == null) { action(); return }
            cardScope.launch {
                unreachableHost = unreachablePairedTv(context)
                tvRevision++
                if (unreachableHost == null) action()
            }
        }
        LaunchedEffect(sent) { if (sent) { kotlinx.coroutines.delay(1500); sent = false } }
        Row(horizontalArrangement = Arrangement.spacedBy(Tokens.Space.gap)) {
            if (sent) Box(Modifier.weight(1f).heightIn(min = Tokens.Control.button), contentAlignment = Alignment.Center) {
                StatusLabel(stringResource(R.string.set_sent))
            } else SecondaryButton(stringResource(R.string.set_send_test), Modifier.weight(1f)) { whenReachable {
                // Çeviri sürmüyorsa bekleme sunucusu açılır, TV uygulaması bağlanınca altyazı gider (iPhone ile aynı).
                val waiting = TranslationService.connectedTvs() == 0
                testNote = if (!TranslationService.testSubtitle(context, context.getString(R.string.test_subtitle_text)))
                    context.getString(R.string.settings_test_needs_start)
                // TV'deki 6 haneli kod bir yere yazılmaz; bu telefonda açılan "Bu TV eşleşsin mi?" penceresinde onaylanır.
                else if (waiting) context.getString(R.string.settings_test_tv_not_connected)
                else null
                sent = testNote == null
            } }
            // TV yoksa "TV'yi Bağla", eşli ama TV uygulaması bağlı değilse "TV'de CouchSubs'ı Aç" (eşleşme onayı açılır,
            // bağlanana dek düğme yükleniyor), bağlıyken eşleştirme düğmesi yok (önceden eşli ve bağlı TV'de de "TV'yi
            // Eşleştir" duruyordu; Mac, Windows ve iPhone ile aynı).
            if (!hasTv) SecondaryButton(stringResource(R.string.set_pair_the_tv), Modifier.weight(1f), onClick = onTarget)
            else if (live.connectedTvs == 0) SecondaryButton(
                stringResource(if (openingApp) R.string.set_opening_on_tv else R.string.set_open_on_tv), Modifier.weight(1f),
                enabled = !openingApp, busy = openingApp,
            ) { whenReachable {
                openFailed = false
                pairingOpened = TranslationService.openPairing(context)
                openingApp = pairingOpened
                if (!pairingOpened) openFailed = true
            } }
        }
        // Açma beklenirken TV bağlanırsa "Bağlandı" kısa süre görünür; süre dolarsa açık hata.
        LaunchedEffect(openingApp, live.connectedTvs) {
            if (!openingApp) return@LaunchedEffect
            if (live.connectedTvs > 0) {
                openingApp = false
                justConnected = true
                kotlinx.coroutines.delay(4000)
                justConnected = false
                return@LaunchedEffect
            }
            kotlinx.coroutines.delay(30_000)
            openingApp = false
            openFailed = true
        }
        if (openingApp) Text(stringResource(R.string.set_pairing_waiting), style = Tokens.Type.caption, color = Tokens.Color.secondary)
        if (justConnected) StatusLabel(stringResource(R.string.set_connected))
        AnimatedNote(if (openFailed && live.connectedTvs == 0) stringResource(R.string.set_tv_open_failed) else null)
        PairedTvActions(pairedTv, connected = live.connectedTvs > 0, unreachableHost = unreachableHost,
            onChanged = { unreachableHost = null; tvRevision++ }, onChangeTv = onTarget)
        AnimatedNote(testNote, Tokens.Color.secondary)
        if (pairingOpened && live.connectedTvs == 0)
            Text(stringResource(R.string.settings_pair_tv_note), style = Tokens.Type.caption, color = Tokens.Color.secondary)
        if (settings.tvPlacement == SubtitlePlacement.FIXED)
            Caption(stringResource(R.string.settings_placement_fixed_note))
        RowItem(stringResource(R.string.tvinstall_entry), tvAppSummary(), onClick = actions.onTvInstall)
    }
}

// MARK: Uygulama

@Composable
private fun AppPage(onOpen: (SettingsPageId) -> Unit, actions: SettingsActions) {
    val context = LocalContext.current
    val settings = Services.settings
    var appearance by remember { mutableStateOf(settings.appearance) }
    var notifyDisconnect by remember { mutableStateOf(settings.notifyDisconnect) }
    var notifyPacks by remember { mutableStateOf(settings.notifyNewPacks) }
    var backgroundPip by remember { mutableStateOf(settings.backgroundPip) }
    var screenOn by remember { mutableStateOf(settings.keepScreenOn) }
    var pool by remember { mutableStateOf(settings.sharePool) }
    var usage by remember { mutableStateOf(settings.usageData) }
    var showAbout by remember { mutableStateOf(false) }
    var sendingLog by remember { mutableStateOf(false) }
    var confirmSetupAgain by remember { mutableStateOf(false) }
    Tile(Modifier.fillMaxWidth()) {
        SettingUnit(stringResource(R.string.ss_theme), stringResource(R.string.ss_theme_note)) {
            val options = listOf(AppAppearance.DARK, AppAppearance.LIGHT, AppAppearance.SYSTEM)
            Segmented(listOf(stringResource(R.string.set_look_dark), stringResource(R.string.set_look_light), stringResource(R.string.ss_system)),
                options.indexOf(appearance)) { index ->
                appearance = options[index]; settings.appearance = appearance; Tokens.appearance = appearance
            }
        }
    }
    // "Ekranı Karart" (#1584): görüntü ilk geldiğinde ekran kendiliğinden kararır (iPhone, Mac, Windows ile aynı).
    var dimOnStart by remember { mutableStateOf(settings.dimScreenOnStart) }
    Tile(Modifier.fillMaxWidth(), spacing = Tokens.Space.unit) {
        SectionTitle(stringResource(R.string.ss_screen))
        SwitchRow(stringResource(R.string.set_dim_on_start), stringResource(R.string.set_dim_on_start_note), dimOnStart) {
            dimOnStart = it; settings.dimScreenOnStart = it
        }
    }
    // Bildirimler, arka planda sürdürme ve ekranı açık tutma telefona özgü (masaüstü uygulaması arka planda zaten sürer).
    Tile(Modifier.fillMaxWidth(), spacing = Tokens.Space.unit) {
        SectionTitle(stringResource(R.string.ss_notifications))
        SwitchRow(stringResource(R.string.notify_packs), checked = notifyPacks) { notifyPacks = it; settings.notifyNewPacks = it }
        SwitchRow(stringResource(if (settings.xbox) R.string.notify_disconnect_xbox else R.string.notify_disconnect), checked = notifyDisconnect) {
            notifyDisconnect = it; settings.notifyDisconnect = it
        }
        SwitchRow(stringResource(R.string.settings_background_pip), stringResource(R.string.settings_background_pip_short), backgroundPip) {
            backgroundPip = it; settings.backgroundPip = it
        }
        // Telefonun ekranında altyazı gösterilirken ekran açık kalsın (telefon kilitlenince ne olduğu açıkça yazar).
        SwitchRow(stringResource(R.string.settings_screen_on), stringResource(R.string.settings_screen_on_note), screenOn) {
            screenOn = it; settings.keepScreenOn = it
        }
    }
    BackgroundLimitNote()
    // Gizlilik: ortak havuz ve kullanım verisi (eski Oyun Paketleri sayfasındaydı).
    Tile(Modifier.fillMaxWidth(), spacing = Tokens.Space.unit) {
        SectionTitle(stringResource(R.string.ss_privacy))
        SwitchRow(stringResource(R.string.set_pool), stringResource(R.string.set_pool_note), pool) { pool = it; settings.sharePool = it }
        SwitchRow(stringResource(R.string.set_usage), stringResource(R.string.profile_usage_note), usage) { usage = it; Services.setUsageData(it) }
        SettingsLinkRow(stringResource(R.string.ss_data_privacy), stringResource(R.string.ss_data_privacy_note)) {
            open(context, context.getString(R.string.url_privacy))
        }
    }
    // Deneme modu: konsol olmadan örnek görüntülerle (iPhone ve Mac ile aynı; çeviri sürüyorsa önce durur).
    Tile(Modifier.fillMaxWidth()) {
        TileLabel(stringResource(R.string.demo_mode))
        Caption(stringResource(R.string.demo_mode_body))
        val live by LiveState.status.collectAsState()
        if (live.running && live.demo) SecondaryButton(stringResource(R.string.demo_mode_exit)) { TranslationService.stop(context) }
        else SecondaryButton(stringResource(R.string.demo_mode_try), onClick = actions.onDemo)
    }
    Tile(Modifier.fillMaxWidth(), spacing = 0.dp) {
        SettingsLinkRow(stringResource(R.string.profile_help), stringResource(R.string.ss_help_note)) {
            open(context, context.getString(R.string.url_help))
        }
        SettingsLinkRow(stringResource(R.string.settings_about), stringResource(R.string.ss_about_note), BuildConfig.VERSION_NAME) { showAbout = true }
    }
    // Günlükler tek dosyada, kişisel veri maskelenmiş (iPhone'da da aynı); GitHub hesabı olmayan için "Günlüğü gönder" kodu.
    Tile(Modifier.fillMaxWidth()) {
        SecondaryButton(stringResource(R.string.share_logs), Modifier.fillMaxWidth()) { shareLogs(context) }
        Caption(stringResource(R.string.share_logs_note))
        SecondaryButton(stringResource(R.string.log_send), Modifier.fillMaxWidth()) { sendingLog = true }
        Caption(stringResource(R.string.ss_log_send_note))
    }
    Tile(Modifier.fillMaxWidth(), spacing = 0.dp) {
        SettingsLinkRow(stringResource(R.string.ss_setup_again), stringResource(R.string.ss_setup_again_note)) { confirmSetupAgain = true }
        SettingsLinkRow(stringResource(R.string.set_advanced), stringResource(R.string.ss_advanced_note)) { onOpen(SettingsPageId.ADVANCED) }
    }
    if (showAbout) AboutDialog { showAbout = false }
    if (sendingLog) LogSendDialog { sendingLog = false }
    if (confirmSetupAgain) androidx.compose.material3.AlertDialog(
        onDismissRequest = { confirmSetupAgain = false },
        title = { Text(stringResource(R.string.ss_setup_again_q)) },
        text = { Text(stringResource(R.string.ss_setup_again_confirm_body)) },
        confirmButton = {
            androidx.compose.material3.TextButton({
                confirmSetupAgain = false
                actions.onSetupAgain()
            }) { Text(stringResource(R.string.ss_setup_again_confirm), color = Tokens.Color.danger) }
        },
        dismissButton = { androidx.compose.material3.TextButton({ confirmSetupAgain = false }) { Text(stringResource(R.string.cancel)) } },
        containerColor = Tokens.Color.surface2,
    )
}

// MARK: Gelişmiş

/**
 * Uygulama › Gelişmiş: teknik ayarlar başlıklarıyla; en altta tek "Gelişmiş Ayarları Varsayılana Döndür"
 * ([AppSettings.restoreAdvancedDefaults], dört platformda aynı alanlar). iPhone AdvancedPage ile aynı sıra.
 */
@Composable
private fun AdvancedPage() {
    val settings = Services.settings
    // Varsayılana dönünce sayfa kayıttan yeniden okunur.
    var resets by remember { mutableStateOf(0) }
    androidx.compose.runtime.key(resets) {
        var fastReading by remember { mutableStateOf(settings.fastSubtitleDetection) }
        var misreadWait by remember { mutableStateOf(settings.misreadWaitMs) }
        var partialWait by remember { mutableStateOf(settings.partialWaitMs) }
        var beside by remember { mutableStateOf(settings.screenTextBeside) }
        var setTextApart by remember { mutableStateOf(settings.setTextApart) }
        Tile(Modifier.fillMaxWidth(), spacing = Tokens.Space.unit) {
            SectionTitle(stringResource(R.string.set_reading))
            WaitSlider(stringResource(R.string.set_misread), stringResource(R.string.set_misread_note), misreadWait) { misreadWait = it; settings.misreadWaitMs = it }
            WaitSlider(stringResource(R.string.set_partial), stringResource(R.string.set_partial_note), partialWait) { partialWait = it; settings.partialWaitMs = it }
            SwitchRow(stringResource(R.string.set_fast_check), stringResource(R.string.settings_fast_reading_short), fastReading) {
                fastReading = it; settings.fastSubtitleDetection = it
            }
        }
        Tile(Modifier.fillMaxWidth(), spacing = Tokens.Space.unit) {
            SectionTitle(stringResource(R.string.ss_screen_text))
            SwitchRow(stringResource(R.string.settings_screen_text_beside), stringResource(R.string.ss_beside_note), beside) {
                beside = it; settings.screenTextBeside = it
            }
            SwitchRow(stringResource(R.string.set_apart), stringResource(R.string.settings_set_text_apart_short), setTextApart) {
                setTextApart = it; settings.setTextApart = it; TranslationService.setTextApart(it)
            }
        }
    }
    val engine = settings.engine
    if (engine.aiProvider != null) Tile(Modifier.fillMaxWidth(), spacing = Tokens.Space.unit) {
        SectionTitle(stringResource(R.string.ss_translation))
        // Ek talimat (#306) yalnız yapay zekâ motorlarında; DeepL'de yoktur (iPhone ile aynı).
        AiInstructionField(settings)
        // Ücretli Gemini anahtarı: ücretsiz katmanın dakikalık sınırı uygulanmaz (Mac ve iPhone ile aynı).
        if (engine == EngineChoice.GEMINI) {
            var paidTier by remember { mutableStateOf(settings.geminiPaidTier) }
            SwitchRow(stringResource(R.string.set_gemini_paid), stringResource(R.string.set_gemini_paid_note), paidTier) {
                paidTier = it; settings.geminiPaidTier = it
            }
        }
    }
    var shape by remember { mutableStateOf(settings.tvBackgroundShape) }
    var stackPrevious by remember { mutableStateOf(settings.stackPrevious) }
    var displayMode by remember { mutableStateOf(settings.tvDisplayMode) }
    var overlayZoom by remember { mutableStateOf(settings.tvOverlayZoom) }
    val context = LocalContext.current
    Tile(Modifier.fillMaxWidth(), spacing = Tokens.Space.unit) {
        SectionTitle(stringResource(R.string.ss_subtitles))
        if (settings.target.usesPlacement) SettingUnit(stringResource(R.string.settings_background_area), stringResource(R.string.settings_background_note)) {
            Segmented(listOf(stringResource(R.string.settings_background_fit), stringResource(R.string.settings_background_band)),
                if (shape == SubtitleBackgroundShape.BAND) 1 else 0) {
                shape = if (it == 1) SubtitleBackgroundShape.BAND else SubtitleBackgroundShape.FIT
                settings.tvBackgroundShape = shape
            }
        }
        SwitchRow(stringResource(R.string.settings_stack_previous), stringResource(R.string.settings_stack_previous_note), stackPrevious) {
            stackPrevious = it; settings.stackPrevious = it
        }
        // Yalnız Android TV uygulaması kullanır: bazı TV'lerde (ör. TCL) uygulama içindeki PS5 görüntüsü siyah kalıyor. Seçim
        // yalnız eşli TV Android TV iken görünür (öteki markalarda etkisi yok; iPhone ile aynı).
        if (settings.installedTv?.brand == TvBrand.ANDROID_TV) SettingUnit(stringResource(R.string.settings_display_mode),
            stringResource(R.string.settings_display_mode_note)) {
            Segmented(listOf(stringResource(R.string.settings_display_mode_auto), stringResource(R.string.settings_display_mode_in_app),
                stringResource(R.string.settings_display_mode_overlay)), displayMode.ordinal) {
                displayMode = TvDisplayMode.entries[it]
                settings.tvDisplayMode = displayMode
            }
        }
        // Katmanda TV resmi büyütüyor mu (Mac, Windows ve iPhone ile aynı): bilinince örtü İngilizce satır boyunda kalır.
        if (settings.installedTv?.brand == TvBrand.ANDROID_TV && displayMode != TvDisplayMode.IN_APP_ONLY) SettingUnit(
            stringResource(R.string.settings_overlay_zoom), stringResource(R.string.settings_overlay_zoom_note)) {
            Segmented(listOf(stringResource(R.string.settings_overlay_zoom_auto), stringResource(R.string.settings_overlay_zoom_none),
                stringResource(R.string.settings_overlay_zoom_zoomed)), overlayZoom.ordinal) {
                overlayZoom = TvOverlayZoom.entries[it]
                settings.tvOverlayZoom = overlayZoom
            }
            SecondaryButton(stringResource(R.string.settings_overlay_zoom_test)) {
                TranslationService.zoomTest(context, context.getString(R.string.test_subtitle_text))
            }
        }
    }
    var transitions by remember { mutableStateOf(settings.transitionAnimations) }
    Tile(Modifier.fillMaxWidth(), spacing = Tokens.Space.unit) {
        SectionTitle(stringResource(R.string.ss_app))
        SwitchRow(stringResource(R.string.set_transitions), stringResource(R.string.set_transitions_note), transitions) {
            transitions = it; settings.transitionAnimations = it; Tokens.transitionAnimations = it
        }
        Column(verticalArrangement = Arrangement.spacedBy(Tokens.Space.hair)) {
            SecondaryButton(stringResource(R.string.tv_key_renew)) { TranslationService.renewAccessKey() }
            Caption(stringResource(R.string.ss_renew_key_note))
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(Tokens.Space.hair)) {
        SecondaryButton(stringResource(R.string.ss_restore_advanced), Modifier.fillMaxWidth()) {
            settings.restoreAdvancedDefaults()
            TranslationService.setTextApart(settings.setTextApart)
            resets++
        }
        Caption(stringResource(R.string.ss_restore_advanced_note))
    }
}


// MARK: Kurulum › TV girişi (HDMI)

/**
 * Kurulumun TV girişi adımı (Mac HDMIStep, iPhone ile aynı): dört giriş; seçim TV uygulamasına gider (style.hdmiInput, TV
 * o girişi açar). "Bilmiyorum, Sırayla Dene" girişleri sırayla açar, görüntü görülünce onaylanır.
 */
@Composable
fun HdmiInputScreen(onDone: () -> Unit) {
    val context = LocalContext.current
    val settings = Services.settings
    var selected by remember { mutableStateOf(settings.hdmiInput) }
    var trying by remember { mutableStateOf(false) }
    var confirmed by remember { mutableStateOf(false) }
    fun choose(port: Int, auto: Boolean) {
        trying = auto
        confirmed = false
        selected = port
        settings.hdmiInput = port
        TranslationService.testSubtitle(context, context.getString(R.string.test_subtitle_text))
    }
    ScreenScaffold(top = { TopBar() }, bottom = {
        PrimaryButton(stringResource(R.string.next_continue), onClick = onDone)
    }) {
        Heading(stringResource(R.string.hdmi_title), stringResource(R.string.hdmi_body),
            stringResource(R.string.setup_step, 3) + " · " + stringResource(R.string.hdmi_step))
        Row(horizontalArrangement = Arrangement.spacedBy(Tokens.Space.inline)) {
            (1..4).forEach { port ->
                Tile(Modifier.weight(1f), style = if (selected == port && !trying) TileStyle.ACTIVE else TileStyle.NORMAL,
                    onClick = { choose(port, auto = false) }) {
                    Text("HDMI", style = Tokens.Type.caption, color = Tokens.Color.secondary, modifier = Modifier.align(Alignment.CenterHorizontally))
                    Text("$port", style = Tokens.Type.title, color = Tokens.Color.text, modifier = Modifier.align(Alignment.CenterHorizontally))
                }
            }
        }
        Tile(Modifier.fillMaxWidth(), style = if (trying) TileStyle.ACTIVE else TileStyle.NORMAL,
            onClick = { choose(selected?.let { it % 4 + 1 } ?: 1, auto = true) }) {
            Text(stringResource(R.string.hdmi_auto), style = Tokens.Type.headline, color = Tokens.Color.text)
            Text(stringResource(R.string.hdmi_auto_note), style = Tokens.Type.caption, color = Tokens.Color.secondary)
        }
        Tile(Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.hdmi_how), style = Tokens.Type.headline, color = Tokens.Color.text)
            Text(stringResource(R.string.hdmi_how_body), style = Tokens.Type.caption, color = Tokens.Color.secondary)
        }
        Tile(Modifier.fillMaxWidth()) {
            selected?.let { port ->
                Pill(if (trying) stringResource(R.string.hdmi_trying, port) else stringResource(R.string.set_hdmi_n, port))
            }
            Text(stringResource(R.string.hdmi_question), style = Tokens.Type.headline, color = Tokens.Color.text)
            if (confirmed) StatusLabel(stringResource(R.string.hdmi_confirmed))
            else {
                SecondaryButton(stringResource(R.string.hdmi_yes), enabled = selected != null) { confirmed = true; trying = false }
                SecondaryButton(stringResource(R.string.hdmi_next)) { choose((selected ?: 0) % 4 + 1, auto = trying) }
            }
            selected?.let { Text(stringResource(R.string.hdmi_saved, it), style = Tokens.Type.caption, color = Tokens.Color.secondary) }
            Text(stringResource(R.string.hdmi_note), style = Tokens.Type.caption, color = Tokens.Color.secondary)
        }
    }
}
