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

// Regional-indicator flag emoji (two supplementary code points U+1F1E6..U+1F1FF).
private const val FLAG_EMOJI = """[\x{1F1E6}-\x{1F1FF}]{2}"""

// 1. Explicit subtitle sections (`Subtitles: JPN`, `Subs: EN, RU`, `Subtitles: 🇯🇵 🇬🇧`,
// `Subs 🇯🇵`) are stripped first so neither tokens nor flags in subtitle sections count as audio.
private val SUBTITLE_SECTION = Regex(
    """(?i)(?<![\p{L}\d])sub(?:title)?s?(?:\s*[:=]\s*|\s+(?=$FLAG_EMOJI))[^|\n\r•·\x{1F4BE}\x{1F464}\u2699]+""",
)

private const val LANG_ONLY_SUB_TOKEN =
    """(?:eng(?:lish)?|en|rus(?:sian)?|ru|fre(?:nch)?|fra|fr|ger(?:man)?|deu|de|spa(?:nish)?|esp|es|ita(?:lian)?|it|pol(?:ish)?|pl|por(?:tuguese)?|pt|jpn|jap|ja|jp|japanese|kor(?:ean)?|ko|kr|chi(?:nese)?|zho|zh|ukr(?:ainian)?|ua|tur(?:kish)?|tr|dut(?:ch)?|nld|nl|swe(?:dish)?|sv|nor(?:wegian)?|nob|nno|no|nb|nn|dan(?:ish)?|da|fin(?:nish)?|fi|cze(?:ch)?|ces|cs|hun(?:garian)?|hu|gre(?:ek)?|ell|el|ara(?:bic)?|ar|heb(?:rew)?|he|hin(?:di)?|hi|tha(?:i)?|th|vie(?:tnamese)?|vi|ind(?:onesian)?|id|ron|rum|ro)"""

// 2. Non-language subtitle modifiers (`Multi-Subs`, `HardSub`, `SoftSub`, `VOSTFR`) stripped before
// reversed qualifiers so `Multi-Subs.JPN` cannot steal a following audio language.
private val NON_LANG_SUBTITLE_MODIFIER = Regex(
    """(?i)(?<![\p{L}\d])(?:(?:multi|dual|soft|hard)[\s._-]*subs?(?:bed|titles?)?|vostfr)(?![\p{L}\d])""",
)

// 3. Reversed subtitle qualifiers (`SUB.ENG`, `SUB.JPN`, `SUB.ENG.ITA`, `Sub.English`, `Subs 🇯🇵`)
// MUST run before forward qualifiers so `<audioLang>.SUB.<subLang>` strips `SUB.<subLang>` and
// keeps `<audioLang>` intact, stripping every consecutive subtitle language/flag after `SUB`/`Subs`.
private val SUBTITLE_QUALIFIER_REVERSED = Regex(
    """(?i)(?<![\p{L}\d])subs?(?:bed|titles?)?(?:[\s._/+,-]+(?:$LANG_ONLY_SUB_TOKEN|$FLAG_EMOJI))+(?![\p{L}\d])""",
)

// 4. Forward inline subtitle qualifiers (`EngSub`, `Eng-Subs`, `English.Subs`) after reversed
// qualifiers have already consumed any `SUB.<lang>` suffix.
private val SUBTITLE_QUALIFIER_FORWARD = Regex(
    """(?i)(?<![\p{L}\d])$LANG_ONLY_SUB_TOKEN[\s._-]*subs?(?:bed|titles?)?(?![\p{L}\d])""",
)

// Explicit `Audio: ...` sections where 2-letter codes (`EN`, `JA`, `RU`, `NO`) are unambiguously audio.
private val AUDIO_SECTION = Regex(
    """(?i)(?<![\p{L}\d])audio\s*[:=]\s*([^|\n\r•·\x{1F4BE}\x{1F464}\u2699]+)""",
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

/**
 * Conservatively extracts explicit audio languages (normalized ISO 639-1, Norwegian unified as
 * `"no"`) from a source's addon name, stream title, description, and filename.
 *
 * Subtitle sections (`Subtitles: JPN`, `Subs: EN, RU`, flags inside subtitle sections) and inline
 * subtitle qualifiers (`EngSub`, `SUB.ENG`, `Multi-Subs`, `VOSTFR`) are stripped before scanning.
 * Ambiguous tokens (`UK`, `BR`, mixed-case `Vie`/`Ron`/`Por`, bare `Multi`/`Dual Audio`) return no
 * language so the source stays unmarked rather than misclassified.
 */
fun parseSourceLanguages(text: String): Set<String> {
    if (text.isBlank()) return emptySet()
    val noSections = SUBTITLE_SECTION.replace(text, " ")
    val noModifiers = NON_LANG_SUBTITLE_MODIFIER.replace(noSections, " ")
    val noReversed = SUBTITLE_QUALIFIER_REVERSED.replace(noModifiers, " ")
    val audioOnly = SUBTITLE_QUALIFIER_FORWARD.replace(noReversed, " ")
    val found = LinkedHashSet<String>()
    for ((flag, lang) in FLAG_TO_LANGUAGE) {
        if (flag in audioOnly) found += lang
    }
    for (section in AUDIO_SECTION.findAll(audioOnly)) {
        for (match in BOUNDED_WORD.findAll(section.groupValues[1])) {
            val raw = match.groupValues[1]
            if (raw.length == 2 && raw.all { it in 'A'..'Z' }) {
                AUDIO_SECTION_TWO_LETTER_TAGS[raw]?.let { found += it }
            }
        }
    }
    for (match in BOUNDED_WORD.findAll(audioOnly)) {
        val raw = match.groupValues[1]
        val full = FULL_LANGUAGE_NAMES[raw.lowercase()]
        if (full != null) {
            found += full
        } else if (raw.length == 3 && raw.all { it in 'A'..'Z' }) {
            UPPERCASE_THREE_LETTER_TAGS[raw]?.let { found += it }
        }
    }
    return found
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
