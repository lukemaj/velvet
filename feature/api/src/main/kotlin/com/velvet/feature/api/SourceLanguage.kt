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

// Any subtitle marker (`SUB`, `SUBS`, `Subbed`, `Subtitle`, `Subtitles`, `Subtitled`, `EngSub`,
// `HardSub`, `SoftSub`, `Multi-Subs`, `SUB[JPN]`, `VOSTFR`) makes bare language tokens and flags
// in the field ambiguous. Does not match words that merely start with "sub" (`SubsPlease`,
// `Submarine`, `The.Substance`).
private val SUBTITLE_MARKER = Regex(
    """(?i)(?:(?<![\p{L}\d])vostfr|sub(?:s|bed|titled|titles?)?)(?![\p{L}\d])""",
)

// Subtitle qualifiers that bind to an immediately preceding language token or flag
// (`JPN Subs`, `ENG.SUB`, `ENG.HardSub`, `ENG.SoftSub`, `English.Subtitled`, `🇯🇵 Subs`).
private val QUALIFYING_SUBTITLE_WORD = Regex(
    """(?i)^(?:(?:hard|soft)[ \t._-]*)?sub(?:s|bed|titled|titles?)?$""",
)

// Explicit audio list headers (all parsed by the single shared `scanExplicitAudioList` grammar):
// `Audio: ...`, `Dual-Audio...`, `Multi-Audio...`, and `MULTi...`. Uses `[ \t]` only, never `\s`.
private val AUDIO_SECTION_HEADER = Regex(
    """(?i)(?<![\p{L}\d])audio[ \t]*[:=]""",
)

private val EXPLICIT_AUDIO_LIST_HEADER = Regex(
    """(?i)(?<![\p{L}\d])(?:dual|multi)[ \t._-]*audio(?![\p{L}\d])(?:[ \t]*[:=])?""",
)

private val MULTI_LIST_HEADER = Regex(
    """(?i)(?<![\p{L}\d])multi(?![\p{L}\d])(?:[ \t]*[:=])?""",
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

// Separators permitted inside an explicit audio list (`, / + - . _`, space, tab).
// Anything else (`(`, `[`, `|`, `•`, line break, non-language word, subtitle marker) stops the scan.
private const val AUDIO_LIST_SEPARATORS = " \t,/+-._"

// Horizontal binding separators between a language/flag and its subtitle qualifier (`JPN Subs`, `ENG.SUB`).
private const val SUB_QUALIFIER_SEPARATORS = " \t.-_"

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
 * When a field contains any subtitle marker (`SUB`, `SUBS`, `Subbed`, `Subtitle`, `Subtitles`,
 * `Subtitled`, `EngSub`, `HardSub`, `SoftSub`, `Multi-Subs`, `VOSTFR`, etc.), bare language tokens
 * and flags are ambiguous and do not count as audio: only explicit audio lists (`Audio: ...`,
 * `Dual-Audio...`, `Multi-Audio...`, `MULTi...`) parsed by [scanExplicitAudioList] count, leaving
 * ambiguous subtitle-marked fields unmarked (possibly original). Fields without any subtitle marker
 * also scan bare tokens and flags.
 */
fun parseSourceLanguages(text: String): Set<String> {
    if (text.isBlank()) return emptySet()
    val found = LinkedHashSet<String>()
    for (header in AUDIO_SECTION_HEADER.findAll(text)) {
        scanExplicitAudioList(text, header.range.last + 1, allowTwoLetter = true, into = found)
    }
    for (header in EXPLICIT_AUDIO_LIST_HEADER.findAll(text)) {
        scanExplicitAudioList(text, header.range.last + 1, allowTwoLetter = true, into = found)
    }
    for (header in MULTI_LIST_HEADER.findAll(text)) {
        val delimited = text[header.range.last] in ":="
        scanExplicitAudioList(text, header.range.last + 1, allowTwoLetter = delimited, into = found)
    }
    if (!SUBTITLE_MARKER.containsMatchIn(text)) {
        scanSegment(text, found, allowTwoLetter = false)
    }
    return found
}

private fun isRegionalIndicator(text: String, pos: Int): Boolean =
    pos + 1 < text.length && text[pos] == '\uD83C' && text[pos + 1] in '\uDDE6'..'\uDDFF'

private fun scanSegment(segment: String, into: MutableSet<String>, allowTwoLetter: Boolean) {
    var i = 0
    while (i < segment.length) {
        if (isRegionalIndicator(segment, i)) {
            while (isRegionalIndicator(segment, i) && isRegionalIndicator(segment, i + 2)) {
                FLAG_TO_LANGUAGE[segment.substring(i, i + 4)]?.let { into += it }
                i += 4
            }
            if (isRegionalIndicator(segment, i)) i += 2
        } else {
            i++
        }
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

/**
 * Unified explicit audio list scanner shared by `Audio:`, `Dual-Audio`, `Multi-Audio`, and `MULTi`
 * headers. Reads only pure language tokens, flag emoji, and [AUDIO_LIST_SEPARATORS], stopping at
 * the first `(`, `[`, `|`, `•`, line break, subtitle marker, or compound non-language word
 * (`JPNSUB`, `JapaneseSub`). Any language token or flag immediately followed by a subtitle marker
 * (`Sub`, `Subs`, `Subtitles`, `Subtitled`, `HardSub`, `SoftSub`) is not audio and ends the scan.
 */
private fun scanExplicitAudioList(
    text: String,
    startIndex: Int,
    allowTwoLetter: Boolean,
    into: MutableSet<String>,
) {
    val n = text.length
    var pos = startIndex
    var count = 0
    var lastWasFlag = false
    while (pos < n) {
        val sepStart = pos
        while (pos < n && text[pos] in AUDIO_LIST_SEPARATORS) pos++
        val hasSeparator = pos > sepStart
        if (pos >= n) break

        // Check for a flag emoji (4 UTF-16 code units). Adjacent flags without a separator
        // (`🇷🇺🇯🇵`) are valid inside an explicit audio list.
        if (pos + 4 <= n) {
            val flagLang = FLAG_TO_LANGUAGE[text.substring(pos, pos + 4)]
            if (flagLang != null) {
                if (!hasSeparator && count > 0 && !lastWasFlag) break
                pos += 4
                if (nextTokenIsQualifyingSubtitleMarker(text, pos, allowAdjacent = true)) break
                into += flagLang
                count++
                lastWasFlag = true
                continue
            }
        }
        if (!hasSeparator && count > 0) break

        // Read the entire maximal alphanumeric word so compound tokens (`JPNSUB`, `JapaneseSub`)
        // are never split in half.
        if (!text[pos].isLetter()) break
        val wordStart = pos
        while (pos < n && text[pos].isLetterOrDigit()) pos++
        val word = text.substring(wordStart, pos)
        val lang = lookupWord(word, allowTwoLetter = allowTwoLetter) ?: break
        if (nextTokenIsQualifyingSubtitleMarker(text, pos, allowAdjacent = false)) break
        into += lang
        count++
        lastWasFlag = false
    }
}

private fun nextTokenIsQualifyingSubtitleMarker(
    text: String,
    fromIndex: Int,
    allowAdjacent: Boolean,
): Boolean {
    val n = text.length
    var i = fromIndex
    while (i < n && text[i] in SUB_QUALIFIER_SEPARATORS) i++
    if ((!allowAdjacent && i == fromIndex) || i >= n || !text[i].isLetter()) return false
    val start = i
    while (i < n && text[i].isLetterOrDigit()) i++
    val word = text.substring(start, i)
    if (QUALIFYING_SUBTITLE_WORD.matches(word)) return true
    if (word.equals("hard", ignoreCase = true) || word.equals("soft", ignoreCase = true)) {
        var j = i
        while (j < n && text[j] in SUB_QUALIFIER_SEPARATORS) j++
        if (j > i && j < n && text[j].isLetter()) {
            val subStart = j
            while (j < n && text[j].isLetterOrDigit()) j++
            return QUALIFYING_SUBTITLE_WORD.matches(text.substring(subStart, j))
        }
    }
    return false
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
