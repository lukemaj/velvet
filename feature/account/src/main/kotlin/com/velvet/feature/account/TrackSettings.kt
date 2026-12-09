package com.velvet.feature.account

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import com.velvet.core.model.tracks.LanguageCodes
import com.velvet.core.model.tracks.TrackPreferences
import com.velvet.feature.api.TrackPreferencesRepository
import com.velvet.ui.ColumnScroll
import com.velvet.ui.KeyTarget
import com.velvet.ui.ListRow
import com.velvet.ui.MenuHost
import com.velvet.ui.MenuItem
import com.velvet.ui.MenuModel
import com.velvet.ui.PopupMenu
import com.velvet.ui.RemoteKey
import com.velvet.ui.VText
import com.velvet.ui.VelvetColors
import com.velvet.ui.Zone
import com.velvet.ui.ZoneFocus
import com.velvet.ui.focusedState
import com.velvet.ui.px
import com.velvet.ui.zoneItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.Locale

/** Curated BCP 47 language options for TV language settings. */
object LanguageCatalog {
    data class Option(val code: String, val name: String)

    val all: List<Option> = listOf(
        Option("en", "English"),
        Option("pl", "Polish"),
        Option("es", "Spanish"),
        Option("fr", "French"),
        Option("de", "German"),
        Option("it", "Italian"),
        Option("pt", "Portuguese"),
        Option("pt-br", "Portuguese (Brazil)"),
        Option("ja", "Japanese"),
        Option("ko", "Korean"),
        Option("zh-hans", "Chinese (Simplified)"),
        Option("zh-hant", "Chinese (Traditional)"),
        Option("nl", "Dutch"),
        Option("sv", "Swedish"),
        Option("no", "Norwegian"),
        Option("da", "Danish"),
        Option("fi", "Finnish"),
        Option("cs", "Czech"),
        Option("sk", "Slovak"),
        Option("uk", "Ukrainian"),
        Option("ru", "Russian"),
        Option("tr", "Turkish"),
        Option("ar", "Arabic"),
        Option("hi", "Hindi"),
        Option("hu", "Hungarian"),
        Option("ro", "Romanian"),
        Option("el", "Greek"),
        Option("he", "Hebrew"),
        Option("th", "Thai"),
        Option("vi", "Vietnamese"),
    )

    private val byCode: Map<String, String> = all.associate { it.code.lowercase(Locale.ENGLISH) to it.name }

    fun displayName(code: String): String {
        val normalized = LanguageCodes.fullTag(code) ?: code.trim().lowercase(Locale.ENGLISH)
        byCode[normalized]?.let { return it }
        val locale = Locale.forLanguageTag(normalized)
        val lang = locale.getDisplayLanguage(Locale.ENGLISH).takeIf { it.isNotBlank() && !it.equals(normalized, ignoreCase = true) }
            ?: normalized.uppercase(Locale.ENGLISH)
        val region = locale.getDisplayCountry(Locale.ENGLISH).takeIf { it.isNotBlank() }
        return if (region != null) "$lang ($region)" else lang
    }

    fun formatList(codes: List<String>): String =
        if (codes.isEmpty()) "None" else codes.joinToString(", ") { displayName(it) }

    fun summary(prefs: TrackPreferences): String {
        val audio = formatList(prefs.audioLanguages)
        val sub = displayName(prefs.subtitleLanguage)
        return "Audio: $audio · Subtitles: $sub"
    }
}

/**
 * Audio and subtitle language settings: ordered audio-language priority list, spoken-languages list
 * (defaulting to the audio list), default subtitle language, and per-audio-language subtitle
 * overrides. All edits are D-pad friendly (reorder, add, remove) and persist immediately.
 */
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
            Page.AudioLanguages -> if (prefs.audioLanguages.size > 1) {
                "First available language plays. Press OK to reorder or remove."
            } else {
                "First available language plays. Add another language to reorder or remove."
            }
            Page.SpokenLanguages -> "Subtitles stay off for spoken audio, except forced tracks."
            Page.SubtitleOverrides -> "Use a specific subtitle language when audio is in a language you do not speak."
        }

    val rows: List<SettingRow>
        get() = when (page) {
            Page.Overview -> overviewRows()
            Page.AudioLanguages -> audioLanguageRows()
            Page.SpokenLanguages -> spokenLanguageRows()
            Page.SubtitleOverrides -> subtitleOverrideRows()
        }

    val focus: ZoneFocus = ZoneFocus(
        listOf(
            menu.zone,
            Zone(ROWS, count = { rows.size }, columns = 1, onAct = { rows.getOrNull(it)?.run?.invoke() }),
        ),
        start = ROWS,
    )

    init {
        scope.launch {
            store.preferences.collect {
                prefs = it
                clampFocus()
            }
        }
    }

    private fun updatePrefs(transform: (TrackPreferences) -> TrackPreferences) {
        prefs = store.update(transform)
    }

    private fun clampFocus() {
        val maxIndex = rows.lastIndex
        if (focus.zoneId == ROWS && maxIndex >= 0 && focus.index > maxIndex) {
            focus.focus(ROWS, maxIndex)
        }
    }

    private fun openSubPage(target: Page, returnTo: Int) {
        overviewReturnIndex = returnTo
        page = target
        focus.focus(ROWS, 0)
    }

    private fun overviewRows(): List<SettingRow> {
        val spokenSummary = if (prefs.spokenLanguages == null) {
            "Same as audio (${LanguageCatalog.formatList(prefs.audioLanguages)})"
        } else {
            LanguageCatalog.formatList(prefs.spoken)
        }
        val overridesSummary = if (prefs.subtitleLanguageByAudio.isEmpty()) {
            "None"
        } else {
            prefs.subtitleLanguageByAudio.entries.joinToString(", ") { (audio, sub) ->
                "${LanguageCatalog.displayName(audio)} → ${LanguageCatalog.displayName(sub)}"
            }
        }
        return listOf(
            SettingRow("Audio languages", LanguageCatalog.formatList(prefs.audioLanguages), "Edit") {
                openSubPage(Page.AudioLanguages, 0)
            },
            SettingRow("Spoken languages", spokenSummary, "Edit") {
                openSubPage(Page.SpokenLanguages, 1)
            },
            SettingRow("Default subtitle language", LanguageCatalog.displayName(prefs.subtitleLanguage), "Change") {
                pickDefaultSubtitleLanguage()
            },
            SettingRow("Subtitles by audio language", overridesSummary, "Edit") {
                openSubPage(Page.SubtitleOverrides, 3)
            },
        )
    }

    private fun audioLanguageRows(): List<SettingRow> {
        val languages = prefs.audioLanguages
        val editable = languages.size > 1
        val itemRows = languages.mapIndexed { index, code ->
            val rank = when (index) {
                0 -> "Primary audio language"
                1 -> "Second choice"
                else -> "Choice #${index + 1}"
            }
            SettingRow("${index + 1}. ${LanguageCatalog.displayName(code)}", rank, if (editable) "Edit" else "") {
                if (!editable) return@SettingRow
                openLanguageActions(index = index, list = languages, allowRemoveLast = false) { updated, nextFocus ->
                    updatePrefs { it.copy(audioLanguages = updated) }
                    focus.focus(ROWS, nextFocus.coerceIn(0, rows.lastIndex))
                }
            }
        }
        val addRow = SettingRow("Add audio language", "Append another language to the priority list", "Add") {
            pickLanguageToAdd(existing = languages) { code ->
                updatePrefs { it.copy(audioLanguages = it.audioLanguages + code) }
                focus.focus(ROWS, prefs.audioLanguages.lastIndex)
            }
        }
        return itemRows + addRow
    }

    private fun spokenLanguageRows(): List<SettingRow> {
        val matchAudio = prefs.spokenLanguages == null
        val toggleRow = SettingRow(
            label = "Match audio languages",
            value = if (matchAudio) "Uses your audio list (${LanguageCatalog.formatList(prefs.audioLanguages)})" else "Using a separate spoken-languages list",
            action = if (matchAudio) "On" else "Off",
        ) {
            updatePrefs { current ->
                if (current.spokenLanguages == null) {
                    current.copy(spokenLanguages = current.audioLanguages)
                } else {
                    current.copy(spokenLanguages = null)
                }
            }
            clampFocus()
        }
        if (matchAudio) return listOf(toggleRow)

        val spoken = prefs.spokenLanguages.orEmpty()
        val itemRows = spoken.mapIndexed { index, code ->
            SettingRow("${index + 1}. ${LanguageCatalog.displayName(code)}", "Subtitles stay off except forced tracks", "Edit") {
                openLanguageActions(index = index, list = spoken, allowRemoveLast = true) { updated, nextFocus ->
                    updatePrefs { it.copy(spokenLanguages = updated) }
                    focus.focus(ROWS, (nextFocus + 1).coerceIn(0, rows.lastIndex))
                }
            }
        }
        val addRow = SettingRow("Add spoken language", "Add a language you understand without subtitles", "Add") {
            pickLanguageToAdd(existing = spoken) { code ->
                updatePrefs { it.copy(spokenLanguages = (it.spokenLanguages ?: it.audioLanguages) + code) }
                focus.focus(ROWS, prefs.spoken.size)
            }
        }
        return listOf(toggleRow) + itemRows + addRow
    }

    private fun subtitleOverrideRows(): List<SettingRow> {
        val entries = prefs.subtitleLanguageByAudio.entries.toList()
        val itemRows = entries.mapIndexed { index, (audioCode, subCode) ->
            SettingRow(
                label = "${LanguageCatalog.displayName(audioCode)} audio",
                value = "${LanguageCatalog.displayName(subCode)} subtitles",
                action = "Edit",
            ) {
                menu.open(
                    MenuModel(
                        title = "${LanguageCatalog.displayName(audioCode)} audio",
                        items = listOf(
                            MenuItem("Change subtitle language", "Currently ${LanguageCatalog.displayName(subCode)}"),
                            MenuItem("Remove override", "Fall back to ${LanguageCatalog.displayName(prefs.subtitleLanguage)}"),
                        ),
                        selected = -1,
                        focused = 0,
                    ) { choice ->
                        when (choice) {
                            0 -> pickSubtitleLanguageForAudio(audioCode, currentSub = subCode)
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
            val available = LanguageCatalog.all.filter { opt ->
                val optFull = LanguageCodes.fullTag(opt.code) ?: opt.code.lowercase(Locale.ENGLISH)
                prefs.subtitleLanguageByAudio.keys.none {
                    (LanguageCodes.fullTag(it) ?: it.lowercase(Locale.ENGLISH)) == optFull
                }
            }
            if (available.isEmpty()) return@SettingRow
            menu.open(
                MenuModel(
                    title = "Audio language",
                    items = available.map { MenuItem(it.name) },
                    selected = -1,
                    focused = 0,
                ) { pickedIndex ->
                    val audio = available.getOrNull(pickedIndex) ?: return@MenuModel
                    pickSubtitleLanguageForAudio(audio.code, currentSub = prefs.subtitleLanguage)
                },
            )
        }
        return itemRows + addRow
    }

    private fun languagePickerOptions(current: String): Pair<List<LanguageCatalog.Option>, Int> {
        val currentFull = LanguageCodes.fullTag(current) ?: current.trim().lowercase(Locale.ENGLISH)
        val exactIndex = LanguageCatalog.all.indexOfFirst {
            (LanguageCodes.fullTag(it.code) ?: it.code.lowercase(Locale.ENGLISH)) == currentFull
        }
        if (exactIndex >= 0) return LanguageCatalog.all to exactIndex
        val custom = LanguageCatalog.Option(current, LanguageCatalog.displayName(current))
        return (listOf(custom) + LanguageCatalog.all) to 0
    }

    private fun pickDefaultSubtitleLanguage() {
        val current = prefs.subtitleLanguage
        val (options, selected) = languagePickerOptions(current)
        menu.open(
            MenuModel("Default subtitle language", options.map { MenuItem(it.name) }, selected = selected) { index ->
                val codeToSave = if (index == selected) current else (options.getOrNull(index)?.code ?: return@MenuModel)
                updatePrefs { it.copy(subtitleLanguage = codeToSave) }
            },
        )
    }

    private fun pickSubtitleLanguageForAudio(audioCode: String, currentSub: String) {
        val (options, selected) = languagePickerOptions(currentSub)
        menu.open(
            MenuModel(
                title = "Subtitles for ${LanguageCatalog.displayName(audioCode)} audio",
                items = options.map { MenuItem(it.name) },
                selected = selected,
            ) { index ->
                val codeToSave = if (index == selected) currentSub else (options.getOrNull(index)?.code ?: return@MenuModel)
                updatePrefs { it.copy(subtitleLanguageByAudio = it.subtitleLanguageByAudio + (audioCode to codeToSave)) }
            },
        )
    }

    private fun pickLanguageToAdd(existing: List<String>, onAdd: (String) -> Unit) {
        val available = LanguageCatalog.all.filter { opt ->
            existing.none { it.equals(opt.code, ignoreCase = true) }
        }
        if (available.isEmpty()) return
        menu.open(
            MenuModel("Add language", available.map { MenuItem(it.name) }, selected = -1, focused = 0) { index ->
                available.getOrNull(index)?.let { onAdd(it.code) }
            },
        )
    }

    private fun openLanguageActions(
        index: Int,
        list: List<String>,
        allowRemoveLast: Boolean,
        apply: (List<String>, Int) -> Unit,
    ) {
        val actions = buildList<Pair<MenuItem, () -> Unit>> {
            if (index > 0) {
                add(
                    MenuItem("Move up", "Higher priority") to {
                        val mutable = list.toMutableList()
                        val item = mutable.removeAt(index)
                        mutable.add(index - 1, item)
                        apply(mutable, index - 1)
                    },
                )
            }
            if (index < list.lastIndex) {
                add(
                    MenuItem("Move down", "Lower priority") to {
                        val mutable = list.toMutableList()
                        val item = mutable.removeAt(index)
                        mutable.add(index + 1, item)
                        apply(mutable, index + 1)
                    },
                )
            }
            if (allowRemoveLast || list.size > 1) {
                add(
                    MenuItem("Remove") to {
                        val mutable = list.toMutableList()
                        mutable.removeAt(index)
                        apply(mutable, index.coerceAtMost(mutable.lastIndex.coerceAtLeast(0)))
                    },
                )
            }
        }
        if (actions.isEmpty()) return
        menu.open(
            MenuModel(
                title = LanguageCatalog.displayName(list[index]),
                items = actions.map { it.first },
                selected = -1,
                focused = 0,
            ) { choice -> actions.getOrNull(choice)?.second?.invoke() },
        )
    }

    override fun onRemoteKey(key: RemoteKey): Boolean {
        if (key == RemoteKey.Back) {
            if (menu.isOpen) {
                menu.close()
                return true
            }
            if (page != Page.Overview) {
                page = Page.Overview
                focus.focus(ROWS, overviewReturnIndex.coerceIn(0, rows.lastIndex))
                return true
            }
            return false
        }
        return focus.handle(key)
    }
}

private const val TRACK_SETTINGS_VISIBLE = 7

@Composable
fun TrackSettingsScreen(state: TrackSettingsState, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize().drawBehind { drawRect(Color.Black) }) {
        Column(
            Modifier
                .padding(start = (60 - SETTINGS_LIST_HORIZONTAL_PADDING_PX).px, top = 132.px)
                .width((SETTINGS_LIST_ROW_WIDTH_PX + SETTINGS_LIST_HORIZONTAL_PADDING_PX * 2).px),
        ) {
            VText(state.title, 36, Modifier.padding(start = (20 + SETTINGS_LIST_HORIZONTAL_PADDING_PX).px), weight = 700, maxLines = 1)
            VText(
                state.subtitle, 24,
                Modifier.padding(start = (20 + SETTINGS_LIST_HORIZONTAL_PADDING_PX).px, top = 10.px, bottom = 18.px),
                color = VelvetColors.Dim, maxLines = 2,
            )
            ColumnScroll(state.focus, ROWS, state.listState, pitch = 114, visible = TRACK_SETTINGS_VISIBLE)
            LazyColumn(
                Modifier
                    .height((114 * TRACK_SETTINGS_VISIBLE + SETTINGS_LIST_VERTICAL_PADDING_PX * 2).px)
                    .testTag(SETTINGS_LIST_TEST_TAG),
                state = state.listState,
                contentPadding = PaddingValues(
                    horizontal = SETTINGS_LIST_HORIZONTAL_PADDING_PX.px,
                    vertical = SETTINGS_LIST_VERTICAL_PADDING_PX.px,
                ),
                userScrollEnabled = false,
            ) {
                items(state.rows.size) { i ->
                    val row = state.rows[i]
                    val focused by state.focus.focusedState(ROWS, i)
                    ListRow(
                        focused, minHeight = 108, corner = 22, scale = SETTINGS_LIST_FOCUS_SCALE, paddingH = 22,
                        modifier = Modifier.padding(top = 6.px).height(108.px)
                            .zoneItem(
                                state.focus,
                                ROWS,
                                i,
                                if (row.action.isNotBlank()) "${row.label}, ${row.action}" else row.label,
                                row.value,
                            ),
                    ) { ink, dim, _ ->
                        Column(Modifier.weight(1f)) {
                            VText(row.label, 28, weight = 700, color = ink, maxLines = 1)
                            VText(row.value, 22, Modifier.padding(top = 6.px), color = dim, maxLines = 1)
                        }
                        if (row.action.isNotBlank()) {
                            VText(row.action, 24, Modifier.padding(start = 20.px), weight = 600, color = dim, maxLines = 1)
                        }
                    }
                }
            }
        }
        AnimatedVisibility(
            visible = state.menu.isOpen,
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(180)),
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .testTag(SETTINGS_MENU_SCRIM_TEST_TAG)
                    .drawBehind { drawRect(Color.Black.copy(alpha = 0.78f)) },
            )
        }
        PopupMenu(state.menu, state.focus, width = 760, Modifier.align(Alignment.TopStart).padding(start = 580.px, top = 220.px))
    }
}
