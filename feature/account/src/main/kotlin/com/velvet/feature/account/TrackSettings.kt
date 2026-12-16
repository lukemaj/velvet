package com.velvet.feature.account

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import com.velvet.core.model.tracks.LanguageCodes
import com.velvet.core.model.tracks.TrackPreferences
import com.velvet.feature.api.TrackPreferencesRepository
import com.velvet.ui.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.Locale

private fun langKey(code: String): String = LanguageCodes.fullTag(code) ?: code.trim().lowercase(Locale.ENGLISH)

object LanguageCatalog {
    data class Option(val code: String, val name: String)

    private val specialNames = mapOf("pt-br" to "Portuguese (Brazil)", "zh-hans" to "Chinese (Simplified)", "zh-hant" to "Chinese (Traditional)")

    val all: List<Option> = listOf(
        "en", "pl", "es", "fr", "de", "it", "pt", "pt-br", "ja", "ko", "zh-hans", "zh-hant",
        "nl", "sv", "no", "da", "fi", "cs", "sk", "uk", "ru", "tr", "ar", "hi", "hu", "ro",
        "el", "he", "th", "vi",
    ).map { code -> Option(code, specialNames[code] ?: Locale(code).getDisplayLanguage(Locale.ENGLISH)) }

    private val byCode: Map<String, String> = all.associate { it.code.lowercase(Locale.ENGLISH) to it.name }

    fun displayName(code: String): String {
        val normalized = langKey(code)
        byCode[normalized]?.let { return it }
        val locale = Locale.forLanguageTag(normalized)
        val lang = locale.getDisplayLanguage(Locale.ENGLISH).takeIf { it.isNotBlank() && !it.equals(normalized, ignoreCase = true) }
            ?: normalized.uppercase(Locale.ENGLISH)
        val region = locale.getDisplayCountry(Locale.ENGLISH).takeIf { it.isNotBlank() }
        return if (region != null) "$lang ($region)" else lang
    }

    fun formatList(codes: List<String>): String = if (codes.isEmpty()) "None" else codes.joinToString(", ", transform = ::displayName)
    fun summary(prefs: TrackPreferences): String = "Audio: ${formatList(prefs.audioLanguages)} · Subtitles: ${displayName(prefs.subtitleLanguage)}"
}

class TrackSettingsState(
    private val store: TrackPreferencesRepository,
    private val scope: CoroutineScope,
) : KeyTarget {
    enum class Page { Overview, AudioLanguages, SpokenLanguages, SubtitleOverrides }

    var page by mutableStateOf(Page.Overview)
        private set
    var prefs by mutableStateOf(store.preferences.value)
        private set

    val listState = LazyListState()
    val menu: MenuHost = MenuHost { focus }
    private var overviewReturnIndex = 0

    val title: String
        get() = when (page) {
            Page.Overview -> "Audio and subtitles"
            Page.AudioLanguages -> "Audio languages"
            Page.SpokenLanguages -> "Spoken languages"
            Page.SubtitleOverrides -> "Subtitles by audio language"
        }

    val subtitle: String
        get() = when (page) {
            Page.Overview -> "Automatic audio and subtitle rules applied on every play"
            Page.AudioLanguages -> if (prefs.audioLanguages.size > 1) "First available language plays. Press OK to reorder or remove."
            else "First available language plays. Add another language to reorder or remove."
            Page.SpokenLanguages -> "Subtitles stay off for spoken audio, except forced tracks."
            Page.SubtitleOverrides -> "Use a specific subtitle language when audio is in a language you do not speak."
        }

    val rows: List<SettingRow>
        get() = when (page) {
            Page.Overview -> overviewRows()
            Page.AudioLanguages -> orderedLanguageRows(
                prefs.audioLanguages, allowRemoveLast = false, rowOffset = 0,
                rankOf = { when (it) { 0 -> "Primary audio language"; 1 -> "Second choice"; else -> "Choice #${it + 1}" } },
                addLabel = "Add audio language", addDetail = "Append another language to the priority list",
                save = { updated -> updatePrefs { it.copy(audioLanguages = updated) } },
            )
            Page.SpokenLanguages -> spokenLanguageRows()
            Page.SubtitleOverrides -> subtitleOverrideRows()
        }

    val focus: ZoneFocus = ZoneFocus(
        listOf(menu.zone, Zone(ROWS, count = { rows.size }, columns = 1, onAct = { rows.getOrNull(it)?.run?.invoke() })),
        start = ROWS,
    )

    init { scope.launch { store.preferences.collect { prefs = it; clampFocus() } } }

    private fun updatePrefs(transform: (TrackPreferences) -> TrackPreferences) { prefs = store.update(transform) }

    private fun clampFocus() {
        val maxIndex = rows.lastIndex
        if (focus.zoneId == ROWS && maxIndex >= 0 && focus.index > maxIndex) focus.focus(ROWS, maxIndex)
    }

    private fun openSubPage(target: Page, returnTo: Int) {
        overviewReturnIndex = returnTo; page = target; focus.focus(ROWS, 0)
    }

    private fun overviewRows(): List<SettingRow> {
        val spoken = if (prefs.spokenLanguages == null) "Same as audio (${LanguageCatalog.formatList(prefs.audioLanguages)})" else LanguageCatalog.formatList(prefs.spoken)
        val overrides = if (prefs.subtitleLanguageByAudio.isEmpty()) "None"
        else prefs.subtitleLanguageByAudio.entries.joinToString(", ") { (a, s) -> "${LanguageCatalog.displayName(a)} → ${LanguageCatalog.displayName(s)}" }
        return listOf(
            SettingRow("Audio languages", LanguageCatalog.formatList(prefs.audioLanguages), "Edit") { openSubPage(Page.AudioLanguages, 0) },
            SettingRow("Spoken languages", spoken, "Edit") { openSubPage(Page.SpokenLanguages, 1) },
            SettingRow("Default subtitle language", LanguageCatalog.displayName(prefs.subtitleLanguage), "Change") {
                pickLanguage("Default subtitle language", prefs.subtitleLanguage) { code -> updatePrefs { it.copy(subtitleLanguage = code) } }
            },
            SettingRow("Subtitles by audio language", overrides, "Edit") { openSubPage(Page.SubtitleOverrides, 3) },
        )
    }

    private fun orderedLanguageRows(
        languages: List<String>,
        allowRemoveLast: Boolean,
        rowOffset: Int,
        rankOf: (Int) -> String,
        addLabel: String,
        addDetail: String,
        save: (List<String>) -> Unit,
    ): List<SettingRow> {
        val editable = allowRemoveLast || languages.size > 1
        val itemRows = languages.mapIndexed { index, code ->
            SettingRow("${index + 1}. ${LanguageCatalog.displayName(code)}", rankOf(index), if (editable) "Edit" else "") {
                if (!editable) return@SettingRow
                openLanguageActions(index, languages, allowRemoveLast) { updated, nextFocus ->
                    save(updated)
                    focus.focus(ROWS, (nextFocus + rowOffset).coerceIn(0, rows.lastIndex))
                }
            }
        }
        val addRow = SettingRow(addLabel, addDetail, "Add") {
            val available = LanguageCatalog.all.filter { opt -> languages.none { it.equals(opt.code, ignoreCase = true) } }
            if (available.isEmpty()) return@SettingRow
            menu.open(MenuModel("Add language", available.map { MenuItem(it.name) }, selected = -1, focused = 0) { i ->
                available.getOrNull(i)?.let { opt ->
                    save(languages + opt.code)
                    focus.focus(ROWS, (languages.size + rowOffset).coerceIn(0, rows.lastIndex))
                }
            })
        }
        return itemRows + addRow
    }

    private fun spokenLanguageRows(): List<SettingRow> {
        val matchAudio = prefs.spokenLanguages == null
        val toggleRow = SettingRow(
            "Match audio languages",
            if (matchAudio) "Uses your audio list (${LanguageCatalog.formatList(prefs.audioLanguages)})" else "Using a separate spoken-languages list",
            if (matchAudio) "On" else "Off",
        ) {
            updatePrefs { it.copy(spokenLanguages = if (it.spokenLanguages == null) it.audioLanguages else null) }
            clampFocus()
        }
        if (matchAudio) return listOf(toggleRow)
        return listOf(toggleRow) + orderedLanguageRows(
            prefs.spokenLanguages.orEmpty(), allowRemoveLast = true, rowOffset = 1,
            rankOf = { "Subtitles stay off except forced tracks" },
            addLabel = "Add spoken language", addDetail = "Add a language you understand without subtitles",
            save = { updated -> updatePrefs { it.copy(spokenLanguages = updated) } },
        )
    }

    private fun subtitleOverrideRows(): List<SettingRow> {
        val entries = prefs.subtitleLanguageByAudio.entries.toList()
        val itemRows = entries.mapIndexed { index, (audioCode, subCode) ->
            val audioName = LanguageCatalog.displayName(audioCode)
            SettingRow("$audioName audio", "${LanguageCatalog.displayName(subCode)} subtitles", "Edit") {
                menu.open(
                    MenuModel(
                        "$audioName audio",
                        listOf(
                            MenuItem("Change subtitle language", "Currently ${LanguageCatalog.displayName(subCode)}"),
                            MenuItem("Remove override", "Fall back to ${LanguageCatalog.displayName(prefs.subtitleLanguage)}"),
                        ),
                        selected = -1, focused = 0,
                    ) { choice ->
                        when (choice) {
                            0 -> pickLanguage("Subtitles for $audioName audio", subCode) { code ->
                                updatePrefs { it.copy(subtitleLanguageByAudio = it.subtitleLanguageByAudio + (audioCode to code)) }
                            }
                            1 -> {
                                updatePrefs { it.copy(subtitleLanguageByAudio = it.subtitleLanguageByAudio - audioCode) }
                                focus.focus(ROWS, index.coerceAtMost(rows.lastIndex))
                            }
                        }
                    },
                )
            }
        }
        val addRow = SettingRow("Add override", "Choose subtitles for a specific audio language", "Add") {
            val existing = prefs.subtitleLanguageByAudio.keys.mapTo(HashSet(), ::langKey)
            val available = LanguageCatalog.all.filter { langKey(it.code) !in existing }
            if (available.isEmpty()) return@SettingRow
            menu.open(MenuModel("Audio language", available.map { MenuItem(it.name) }, selected = -1, focused = 0) { i ->
                val audio = available.getOrNull(i) ?: return@MenuModel
                pickLanguage("Subtitles for ${LanguageCatalog.displayName(audio.code)} audio", prefs.subtitleLanguage) { code ->
                    updatePrefs { it.copy(subtitleLanguageByAudio = it.subtitleLanguageByAudio + (audio.code to code)) }
                }
            })
        }
        return itemRows + addRow
    }

    private fun pickLanguage(title: String, current: String, onPick: (String) -> Unit) {
        val currentFull = langKey(current)
        val exactIndex = LanguageCatalog.all.indexOfFirst { langKey(it.code) == currentFull }
        val (options, selected) = if (exactIndex >= 0) LanguageCatalog.all to exactIndex
        else (listOf(LanguageCatalog.Option(current, LanguageCatalog.displayName(current))) + LanguageCatalog.all) to 0
        menu.open(MenuModel(title, options.map { MenuItem(it.name) }, selected = selected) { i ->
            onPick(if (i == selected) current else (options.getOrNull(i)?.code ?: return@MenuModel))
        })
    }

    private fun openLanguageActions(index: Int, list: List<String>, allowRemoveLast: Boolean, apply: (List<String>, Int) -> Unit) {
        fun move(to: Int) = apply(list.toMutableList().apply { add(to, removeAt(index)) }, to)
        val actions = buildList<Pair<MenuItem, () -> Unit>> {
            if (index > 0) add(MenuItem("Move up", "Higher priority") to { move(index - 1) })
            if (index < list.lastIndex) add(MenuItem("Move down", "Lower priority") to { move(index + 1) })
            if (allowRemoveLast || list.size > 1) add(MenuItem("Remove") to {
                val m = list.toMutableList().apply { removeAt(index) }
                apply(m, index.coerceAtMost(m.lastIndex.coerceAtLeast(0)))
            })
        }
        if (actions.isEmpty()) return
        menu.open(MenuModel(LanguageCatalog.displayName(list[index]), actions.map { it.first }, selected = -1, focused = 0) { c ->
            actions.getOrNull(c)?.second?.invoke()
        })
    }

    override fun onRemoteKey(key: RemoteKey): Boolean {
        if (key == RemoteKey.Back) {
            if (menu.isOpen) { menu.close(); return true }
            if (page != Page.Overview) { page = Page.Overview; focus.focus(ROWS, overviewReturnIndex.coerceIn(0, rows.lastIndex)); return true }
            return false
        }
        return focus.handle(key)
    }
}

@Composable
fun TrackSettingsScreen(state: TrackSettingsState, modifier: Modifier = Modifier) = SettingsListLayout(
    state.title, state.rows, state.focus, state.listState, modifier, state.subtitle, state.menu, topPadding = 132, titleSize = 36, menuTopPadding = 220,
)

@Composable
internal fun SettingsListLayout(
    title: String,
    rows: List<SettingRow>,
    focus: ZoneFocus,
    listState: LazyListState,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    menu: MenuHost? = null,
    topPadding: Int = 190,
    titleSize: Int = 30,
    menuTopPadding: Int = 240,
    start: Int = 60,
    overlay: @Composable () -> Unit = {},
) {
    Box(modifier.fillMaxSize().drawBehind { drawRect(Color.Black) }) {
        Column(
            Modifier.padding(start = (start - SETTINGS_LIST_HORIZONTAL_PADDING_PX).px, top = topPadding.px)
                .width((SETTINGS_LIST_ROW_WIDTH_PX + SETTINGS_LIST_HORIZONTAL_PADDING_PX * 2).px),
        ) {
            VText(
                title, titleSize,
                Modifier.padding(start = (20 + SETTINGS_LIST_HORIZONTAL_PADDING_PX).px, bottom = if (subtitle == null) 14.px else 0.px),
                weight = 700, letterSpacingEm = if (subtitle == null) -0.01f else 0f, maxLines = 1,
            )
            if (subtitle != null) {
                VText(subtitle, 24, Modifier.padding(start = (20 + SETTINGS_LIST_HORIZONTAL_PADDING_PX).px, top = 10.px, bottom = 18.px), color = VelvetColors.Dim, maxLines = 2)
            }
            ColumnScroll(focus, ROWS, listState, pitch = 114, visible = SETTINGS_VISIBLE)
            LazyColumn(
                Modifier.height((114 * SETTINGS_VISIBLE + SETTINGS_LIST_VERTICAL_PADDING_PX * 2).px).testTag(SETTINGS_LIST_TEST_TAG),
                state = listState,
                contentPadding = PaddingValues(horizontal = SETTINGS_LIST_HORIZONTAL_PADDING_PX.px, vertical = SETTINGS_LIST_VERTICAL_PADDING_PX.px),
                userScrollEnabled = false,
            ) {
                items(rows.size) { i ->
                    val row = rows[i]
                    val focused by focus.focusedState(ROWS, i)
                    ListRow(
                        focused, minHeight = 108, corner = 22, scale = SETTINGS_LIST_FOCUS_SCALE, paddingH = 22,
                        modifier = Modifier.padding(top = 6.px).height(108.px).zoneItem(
                            focus, ROWS, i, if (row.action.isNotBlank()) "${row.label}, ${row.action}" else row.label, row.value,
                        ),
                    ) { ink, dim, _ ->
                        Column(Modifier.weight(1f)) {
                            VText(row.label, 28, weight = 700, color = ink, maxLines = 1)
                            VText(row.value, 22, Modifier.padding(top = 6.px), color = dim, maxLines = 1)
                        }
                        if (row.action.isNotBlank()) VText(row.action, 24, Modifier.padding(start = 20.px), weight = 600, color = dim, maxLines = 1)
                    }
                }
            }
        }
        if (menu != null) {
            AnimatedVisibility(visible = menu.isOpen, enter = fadeIn(tween(180)), exit = fadeOut(tween(180))) {
                Box(Modifier.fillMaxSize().testTag(SETTINGS_MENU_SCRIM_TEST_TAG).drawBehind { drawRect(Color.Black.copy(alpha = 0.78f)) })
            }
            PopupMenu(menu, focus, width = 760, Modifier.align(Alignment.TopStart).padding(start = 580.px, top = menuTopPadding.px))
        }
        overlay()
    }
}
