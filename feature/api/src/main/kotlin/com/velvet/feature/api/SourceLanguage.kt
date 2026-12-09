package com.velvet.feature.api

import com.velvet.core.model.tracks.LanguageCodes

private val FLAG_TO_LANGUAGE: Map<String, String> = mapOf(
    "\uD83C\uDDEF\uD83C\uDDF5" to "ja", // 🇯🇵
    "\uD83C\uDDE9\uD83C\uDDEA" to "de", // 🇩🇪
    "\uD83C\uDDE6\uD83C\uDDF9" to "de", // 🇦🇹
    "\uD83C\uDDF7\uD83C\uDDFA" to "ru", // 🇷🇺
    "\uD83C\uDDEC\uD83C\uDDE7" to "en", // 🇬🇧
    "\uD83C\uDDFA\uD83C\uDDF8" to "en", // 🇺🇸
    "\uD83C\uDDE6\uD83C\uDDFA" to "en", // 🇦🇺
    "\uD83C\uDDEB\uD83C\uDDF7" to "fr", // 🇫🇷
    "\uD83C\uDDEE\uD83C\uDDF9" to "it", // 🇮🇹
    "\uD83C\uDDEA\uD83C\uDDF8" to "es", // 🇪🇸
    "\uD83C\uDDF2\uD83C\uDDFD" to "es", // 🇲🇽
    "\uD83C\uDDE6\uD83C\uDDF7" to "es", // 🇦🇷
    "\uD83C\uDDF5\uD83C\uDDF9" to "pt", // 🇵🇹
    "\uD83C\uDDE7\uD83C\uDDF7" to "pt", // 🇧🇷
    "\uD83C\uDDF5\uD83C\uDDF1" to "pl", // 🇵🇱
    "\uD83C\uDDF0\uD83C\uDDF7" to "ko", // 🇰🇷
    "\uD83C\uDDE8\uD83C\uDDF3" to "zh", // 🇨🇳
    "\uD83C\uDDF9\uD83C\uDDFC" to "zh", // 🇹🇼
    "\uD83C\uDDED\uD83C\uDDF0" to "zh", // 🇭🇰
    "\uD83C\uDDFA\uD83C\uDDE6" to "uk", // 🇺🇦
    "\uD83C\uDDF9\uD83C\uDDF7" to "tr", // 🇹🇷
    "\uD83C\uDDF3\uD83C\uDDF1" to "nl", // 🇳🇱
    "\uD83C\uDDF8\uD83C\uDDEA" to "sv", // 🇸🇪
    "\uD83C\uDDF3\uD83C\uDDF4" to "no", // 🇳🇴
    "\uD83C\uDDE9\uD83C\uDDF0" to "da", // 🇩🇰
    "\uD83C\uDDEB\uD83C\uDDEE" to "fi", // 🇫🇮
    "\uD83C\uDDE8\uD83C\uDDFF" to "cs", // 🇨🇿
    "\uD83C\uDDED\uD83C\uDDFA" to "hu", // 🇭🇺
    "\uD83C\uDDEC\uD83C\uDDF7" to "el", // 🇬🇷
    "\uD83C\uDDF7\uD83C\uDDF4" to "ro", // 🇷🇴
    "\uD83C\uDDEE\uD83C\uDDF1" to "he", // 🇮🇱
    "\uD83C\uDDF8\uD83C\uDDE6" to "ar", // 🇸🇦
    "\uD83C\uDDEE\uD83C\uDDF3" to "hi", // 🇮🇳
    "\uD83C\uDDF9\uD83C\uDDED" to "th", // 🇹🇭
    "\uD83C\uDDFB\uD83C\uDDF3" to "vi", // 🇻🇳
    "\uD83C\uDDEE\uD83C\uDDE9" to "id", // 🇮🇩
    "\uD83C\uDDED\uD83C\uDDF7" to "hr", // 🇭🇷
    "\uD83C\uDDF8\uD83C\uDDF0" to "sk", // 🇸🇰
    "\uD83C\uDDE7\uD83C\uDDEC" to "bg", // 🇧🇬
    "\uD83C\uDDF7\uD83C\uDDF8" to "sr", // 🇷🇸
)

// Any subtitle marker (`SUB`, `SUBS`, `Subbed`, `Subtitle`, `Subtitles`, `EngSub`, `HardSub`,
// `Multi-Subs`, `SUB[JPN]`, `VOSTFR`) makes bare language tokens and flags in the name ambiguous.
// Does not match words that merely start with "sub" (`SubsPlease`, `Submarine`, `The.Substance`).
private val SUBTITLE_MARKER = Regex(
    """(?i)(?:(?<![\p{L}\d])vostfr|sub(?:s|bed|titles?)?)(?![\p{L}\d])""",
)

// Explicit `Audio: ...` sections where flags, 2-letter/3-letter codes, and full names are audio.
// Uses horizontal whitespace `[ \t]` only so a section never crosses a line break.
private val AUDIO_SECTION = Regex(
    """(?i)(?<![\p{L}\d])audio[ \t]*[:=][ \t]*([^|\n\r•·\x{1F4BE}\x{1F464}\u2699]+)""",
)

// Explicit `Dual-Audio` / `Multi-Audio` headers followed immediately by audio language tokens/flags.
private val EXPLICIT_AUDIO_LIST_HEADER = Regex(
    """(?i)(?<![\p{L}\d])(?:dual|multi)[ \t._-]*audio(?![\p{L}\d])""",
)

// `MULTi` header that may introduce an explicit audio list (`MULTi: JPN, ENG`, `MULTi.JPN-ENG`).
private val MULTI_LIST_HEADER = Regex(
    """(?i)(?<![\p{L}\d])multi(?![\p{L}\d])""",
)

// Full language names (case-insensitive, separator-bounded).
private val FULL_LANGUAGE_NAMES: Map<String, String> = mapOf(
    "japanese" to "ja",
    "russian" to "ru",
    "german" to "de", "deutsch" to "de",
    "english" to "en",
    "italian" to "it", "italiano" to "it",
    "french" to "fr", "francais" to "fr", "français" to "fr", "truefrench" to "fr",
    "spanish" to "es", "espanol" to "es", "español" to "es", "castellano" to "es", "latino" to "es",
    "portuguese" to "pt", "portugues" to "pt", "português" to "pt",
    "polish" to "pl", "polski" to "pl", "lektor" to "pl",
    "korean" to "ko",
    "chinese" to "zh", "mandarin" to "zh", "cantonese" to "yue",
    "ukrainian" to "uk",
    "turkish" to "tr",
    "dutch" to "nl",
    "swedish" to "sv",
    "norwegian" to "no", "bokmal" to "no", "bokmål" to "no", "nynorsk" to "no",
    "danish" to "da",
    "finnish" to "fi",
    "czech" to "cs",
    "hungarian" to "hu",
    "greek" to "el",
    "romanian" to "ro",
    "hebrew" to "he",
    "arabic" to "ar",
    "hindi" to "hi",
    "thai" to "th",
    "vietnamese" to "vi",
    "indonesian" to "id",
    "croatian" to "hr",
    "slovak" to "sk",
    "bulgarian" to "bg",
    "serbian" to "sr",
)

// Strict ALL-CAPS 3-letter ISO/release tags only so mixed-case title words (`Vie`, `Ron`, `Por`,
// `Dan`, `Fin`, `Nor`, `Spa`, `Rum`, `Ind`, `Chi`) never false-positive.
private val UPPERCASE_THREE_LETTER_TAGS: Map<String, String> = mapOf(
    "JPN" to "ja", "JAP" to "ja",
    "RUS" to "ru",
    "GER" to "de", "DEU" to "de",
    "ENG" to "en",
    "ITA" to "it",
    "FRE" to "fr", "FRA" to "fr", "VFF" to "fr", "VFQ" to "fr",
    "SPA" to "es", "ESP" to "es",
    "POR" to "pt",
    "POL" to "pl",
    "KOR" to "ko",
    "CHI" to "zh", "ZHO" to "zh", "CMN" to "zh", "YUE" to "yue",
    "UKR" to "uk",
    "TUR" to "tr",
    "NLD" to "nl", "DUT" to "nl",
    "SWE" to "sv",
    "NOR" to "no", "NOB" to "no", "NNO" to "no",
    "DAN" to "da",
    "FIN" to "fi",
    "CZE" to "cs", "CES" to "cs",
    "HUN" to "hu",
    "GRE" to "el", "ELL" to "el",
    "RON" to "ro", "RUM" to "ro",
    "HEB" to "he",
    "ARA" to "ar",
    "HIN" to "hi",
    "THA" to "th",
    "VIE" to "vi",
    "IND" to "id",
    "HRV" to "hr",
    "SLK" to "sk", "SLO" to "sk",
    "BUL" to "bg",
    "SRP" to "sr",
)

// 2-letter ALL-CAPS ISO codes recognized ONLY inside explicit `Audio:` sections (`Audio: EN, JA`).
// `UK` and `BR` are intentionally excluded everywhere (`The.Office.UK`, `BR-Rip`).
private val AUDIO_SECTION_TWO_LETTER_TAGS: Map<String, String> = mapOf(
    "EN" to "en", "JA" to "ja", "JP" to "ja", "DE" to "de", "FR" to "fr",
    "ES" to "es", "IT" to "it", "PT" to "pt", "PL" to "pl", "RU" to "ru",
    "KO" to "ko", "KR" to "ko", "ZH" to "zh", "CN" to "zh", "NO" to "no",
    "NB" to "no", "NN" to "no", "SV" to "sv", "DA" to "da", "FI" to "fi",
    "NL" to "nl", "CS" to "cs", "SK" to "sk", "HU" to "hu", "RO" to "ro",
    "EL" to "el", "HE" to "he", "AR" to "ar", "HI" to "hi", "TH" to "th",
    "VI" to "vi", "ID" to "id", "UA" to "uk", "TR" to "tr", "HR" to "hr",
    "BG" to "bg", "SR" to "sr",
)

// Separator-bounded word tokens (not touching letters or digits).
private val BOUNDED_WORD = Regex("""(?<![\p{L}\d])([\p{L}]+)(?![\p{L}\d])""")

private const val LIST_SEPARATORS = " \t._-/+,:=(" + "["

/**
 * Parses each stream metadata field (`addonName`, `name`, `description`, `filename`) on its own
 * and unions the results, so a subtitle marker or `Audio:` section in one field never suppresses
 * or bleeds into another field.
 */
fun parseSourceLanguages(vararg fields: String?): Set<String> {
    val found = LinkedHashSet<String>()
    for (field in fields) {
        if (!field.isNullOrBlank()) {
            found.addAll(parseSourceLanguages(field))
        }
    }
    return found
}

/**
 * Conservatively extracts explicit audio languages (normalized ISO 639-1, Norwegian unified as
 * `"no"`) from a single source metadata field (addon name, stream title, description, or filename).
 *
 * When a release name or description contains any subtitle marker (`SUB`, `SUBS`, `Subtitles`,
 * `EngSub`, `Multi-Subs`, `VOSTFR`, etc.), bare language tokens and flags are ambiguous and do
 * not count as audio: only explicit audio sections (`Audio: ...`, `Dual-Audio.JPN-ENG`, explicit
 * `MULTi` audio lists) count, leaving ambiguous subtitle-marked names unmarked (possibly original).
 * Names without any subtitle marker use standard token and flag parsing.
 */
fun parseSourceLanguages(text: String): Set<String> {
    if (text.isBlank()) return emptySet()
    val found = LinkedHashSet<String>()
    if (SUBTITLE_MARKER.containsMatchIn(text)) {
        for (section in AUDIO_SECTION.findAll(text)) {
            val raw = section.groupValues[1]
            val cut = SUBTITLE_MARKER.find(raw)?.range?.first ?: raw.length
            scanSegment(raw.substring(0, cut), found, allowTwoLetter = true)
        }
        for (header in EXPLICIT_AUDIO_LIST_HEADER.findAll(text)) {
            scanExplicitAudioList(text, header.range.last + 1, requireExplicitMulti = false, into = found)
        }
        for (header in MULTI_LIST_HEADER.findAll(text)) {
            scanExplicitAudioList(text, header.range.last + 1, requireExplicitMulti = true, into = found)
        }
        return found
    }

    for (section in AUDIO_SECTION.findAll(text)) {
        scanSegment(section.groupValues[1], found, allowTwoLetter = true)
    }
    scanSegment(text, found, allowTwoLetter = false)
    return found
}

private fun scanSegment(segment: String, into: MutableSet<String>, allowTwoLetter: Boolean) {
    for ((flag, lang) in FLAG_TO_LANGUAGE) {
        if (flag in segment) into += lang
    }
    for (match in BOUNDED_WORD.findAll(segment)) {
        val raw = match.groupValues[1]
        lookupWord(raw, allowTwoLetter)?.let { into += it }
    }
}

private fun lookupWord(raw: String, allowTwoLetter: Boolean): String? {
    FULL_LANGUAGE_NAMES[raw.lowercase()]?.let { return it }
    if (raw.length == 3 && raw.all { it in 'A'..'Z' }) {
        return UPPERCASE_THREE_LETTER_TAGS[raw]
    }
    if (allowTwoLetter && raw.length == 2 && raw.all { it in 'A'..'Z' }) {
        return AUDIO_SECTION_TWO_LETTER_TAGS[raw]
    }
    return null
}

private fun scanExplicitAudioList(
    text: String,
    startIndex: Int,
    requireExplicitMulti: Boolean,
    into: MutableSet<String>,
) {
    val n = text.length
    var pos = startIndex
    var delimited = false
    while (pos < n && text[pos] in " \t") pos++
    if (pos < n && text[pos] in ":=([") {
        delimited = true
    }
    val collected = LinkedHashSet<String>()
    while (pos < n) {
        val sepStart = pos
        while (pos < n && text[pos] in LIST_SEPARATORS) pos++
        if (pos == sepStart && collected.isNotEmpty()) break
        if (pos >= n) break

        // Check for a flag emoji (4 UTF-16 code units).
        if (pos + 4 <= n) {
            val flagLang = FLAG_TO_LANGUAGE[text.substring(pos, pos + 4)]
            if (flagLang != null) {
                collected += flagLang
                pos += 4
                continue
            }
        }

        // Read the next alphanumeric word token.
        if (!text[pos].isLetter()) break
        val wordStart = pos
        while (pos < n && (text[pos].isLetterOrDigit())) pos++
        val word = text.substring(wordStart, pos)
        val allowTwo = !requireExplicitMulti || delimited
        val lang = lookupWord(word, allowTwoLetter = allowTwo) ?: break

        // For bare `MULTi.<LANG>.SUB`, a token immediately followed by a subtitle marker is
        // ambiguous (e.g. `MULTi.ENG.SUB.mkv`), so stop without counting it.
        if (requireExplicitMulti && !delimited && nextTokenIsSubtitleMarker(text, pos)) {
            break
        }
        collected += lang
    }
    into.addAll(collected)
}

private fun nextTokenIsSubtitleMarker(text: String, fromIndex: Int): Boolean {
    var i = fromIndex
    while (i < text.length && text[i] in " \t._-/+([") i++
    if (i >= text.length || !text[i].isLetter()) return false
    val start = i
    while (i < text.length && text[i].isLetterOrDigit()) i++
    return SUBTITLE_MARKER.matches(text.substring(start, i))
}

/**
 * Language preference tier for a source relative to the title's [originalLanguage] (higher wins):
 *
 * - Unknown [originalLanguage]: `0` for every source (ranking unchanged from quality-only order).
 * - English-original (`"en"`): unmarked sources (including bare `Multi`/`Dual Audio`) and sources
 *   marked English share tier `2`, because standard English releases rarely carry an explicit `ENG`
 *   tag; only sources marked strictly with non-English dubs (`RUS`, `ITA`, etc.) rank at `0`.
 * - Non-English-original (e.g. `"ja"`, `"de"`, `"no"`):
 *   - `2`: explicitly marked with [originalLanguage] (including `Dual Audio [ENG+JPN]`).
 *   - `1`: no explicit audio language marker (unmarked, including bare `Multi` / `Dual Audio`):
 *     possibly original, ranks below confirmed original and above other-language-only dubs.
 *   - `0`: marked only with other languages (e.g. Russian dub of a Japanese anime, or English-only
 *     dub of a German movie).
 */
internal fun sourceLanguageRank(source: SourceOption, originalLanguage: String?): Int {
    val orig = LanguageCodes.normalize(originalLanguage) ?: return 0
    if (source.languages.any { LanguageCodes.same(it, orig) }) return 2
    if (source.languages.isEmpty()) return if (orig == "en") 2 else 1
    return 0
}
