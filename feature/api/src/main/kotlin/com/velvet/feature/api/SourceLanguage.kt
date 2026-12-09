package com.velvet.feature.api

import com.velvet.core.model.tracks.LanguageCodes

/** Audio language cues parsed from a stream source's addon name, title, description, and filename. */
data class SourceLanguages(
    val languages: Set<String> = emptySet(),
    val multiAudio: Boolean = false,
)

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
    "\uD83C\uDDF3\uD83C\uDDF4" to "nb", // 🇳🇴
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

// Subtitle-only markers (e.g. EngSub, Multi-Subs, VOSTFR) describe subtitles, not dubbed audio.
private val SUBTITLE_QUALIFIER = Regex(
    """(?i)(?<![A-Za-z])(?:(?:multi|dual|eng(?:lish)?|rus(?:sian)?|fre(?:nch)?|fra|ger(?:man)?|deu|spa(?:nish)?|esp|ita(?:lian)?|pol(?:ish)?|por(?:tuguese)?|jpn|jap|japanese|kor(?:ean)?|chi(?:nese)?|ukr(?:ainian)?|tur(?:kish)?|dut(?:ch)?|swe(?:dish)?|nor(?:wegian)?|dan(?:ish)?|fin(?:nish)?|cze(?:ch)?|hun(?:garian)?|gre(?:ek)?|ara(?:bic)?|heb(?:rew)?|hin(?:di)?|soft|hard)[\s._-]*subs?(?:bed|titles?)?|vostfr)(?![A-Za-z])""",
)

private val DUAL_OR_MULTI_AUDIO = Regex(
    """(?i)(?<![A-Za-z])(?:dual[\s._-]*audio|multi[\s._-]*audio|multi)(?![A-Za-z])""",
)

// Unambiguous 3-letter tags and full language names (case-insensitive, word/delimiter-bounded).
private val CASE_INSENSITIVE_AUDIO_TOKENS: Map<String, String> = mapOf(
    "jpn" to "ja", "jap" to "ja", "japanese" to "ja",
    "rus" to "ru", "russian" to "ru",
    "ger" to "de", "deu" to "de", "german" to "de", "deutsch" to "de",
    "eng" to "en", "english" to "en",
    "ita" to "it", "italian" to "it", "italiano" to "it",
    "fre" to "fr", "fra" to "fr", "french" to "fr", "francais" to "fr", "français" to "fr", "truefrench" to "fr", "vff" to "fr", "vfq" to "fr",
    "esp" to "es", "spanish" to "es", "espanol" to "es", "español" to "es", "castellano" to "es", "latino" to "es",
    "por" to "pt", "portuguese" to "pt", "portugues" to "pt", "português" to "pt",
    "pol" to "pl", "polish" to "pl", "polski" to "pl", "lektor" to "pl",
    "kor" to "ko", "korean" to "ko",
    "zho" to "zh", "cmn" to "zh", "chinese" to "zh", "mandarin" to "zh", "cantonese" to "yue",
    "ukr" to "uk", "ukrainian" to "uk",
    "tur" to "tr", "turkish" to "tr",
    "nld" to "nl", "dut" to "nl", "dutch" to "nl",
    "swe" to "sv", "swedish" to "sv",
    "norwegian" to "nb",
    "danish" to "da",
    "finnish" to "fi",
    "cze" to "cs", "ces" to "cs", "czech" to "cs",
    "hun" to "hu", "hungarian" to "hu",
    "gre" to "el", "ell" to "el", "greek" to "el",
    "ron" to "ro", "romanian" to "ro",
    "heb" to "he", "hebrew" to "he",
    "ara" to "ar", "arabic" to "ar",
    "hin" to "hi", "hindi" to "hi",
    "tha" to "th", "thai" to "th",
    "vie" to "vi", "vietnamese" to "vi",
    "indonesian" to "id",
    "hrv" to "hr", "croatian" to "hr",
    "slk" to "sk", "slo" to "sk", "slovak" to "sk",
    "bul" to "bg", "bulgarian" to "bg",
    "srp" to "sr", "serbian" to "sr",
)

// Ambiguous short codes (e.g. "spa", "nor", "fin", "dan", "rum", "ind", "chi", "de", "fr", "ru", "jp", "pl", "kr", "es", "pt")
// are accepted ONLY in ALL-CAPS so ordinary movie title words ("La Casa de Papel", "It", "Dan") never false-positive.
private val UPPERCASE_ONLY_AUDIO_TOKENS: Map<String, String> = mapOf(
    "SPA" to "es", "NOR" to "nb", "FIN" to "fi", "DAN" to "da",
    "RUM" to "ro", "IND" to "id", "CHI" to "zh",
    "JP" to "ja", "JA" to "ja", "RU" to "ru", "DE" to "de",
    "FR" to "fr", "ES" to "es", "PT" to "pt", "PL" to "pl",
    "KR" to "ko", "KO" to "ko", "CN" to "zh", "ZH" to "zh",
    "UA" to "uk", "UK" to "uk", "TR" to "tr", "NL" to "nl",
    "CZ" to "cs", "HU" to "hu", "GR" to "el", "RO" to "ro",
    "BR" to "pt", "EN" to "en",
)

private val WORD_TOKEN = Regex("""[\p{L}]+""")

/**
 * Extracts audio language tags and multi/dual-audio cues from a source's addon name, stream title,
 * description, and filename. Subtitle markers (`EngSub`, `Multi-Subs`, `VOSTFR`) and ordinary title
 * words (`La Casa de Papel`, `It`) are ignored.
 */
fun parseSourceLanguages(text: String): SourceLanguages {
    if (text.isBlank()) return SourceLanguages()
    val found = LinkedHashSet<String>()
    for ((flag, lang) in FLAG_TO_LANGUAGE) {
        if (flag in text) found += lang
    }
    val cleaned = SUBTITLE_QUALIFIER.replace(text, " ")
    val multiAudio = DUAL_OR_MULTI_AUDIO.containsMatchIn(cleaned)
    for (match in WORD_TOKEN.findAll(cleaned)) {
        val raw = match.value
        val lower = raw.lowercase()
        val ci = CASE_INSENSITIVE_AUDIO_TOKENS[lower]
        if (ci != null) {
            found += ci
        } else if (raw.length in 2..3 && raw.all { it in 'A'..'Z' }) {
            UPPERCASE_ONLY_AUDIO_TOKENS[raw]?.let { found += it }
        }
    }
    return SourceLanguages(languages = found, multiAudio = multiAudio)
}

/**
 * Language preference tier for a source relative to the title's [originalLanguage] (higher wins):
 *
 * - Unknown [originalLanguage]: `0` for every source (ranking unchanged from quality-only order).
 * - English-original (`"en"`): unmarked sources and sources marked English or Dual/Multi Audio all
 *   share the top tier (`2`), because standard English releases rarely carry an explicit `ENG` tag;
 *   only sources marked strictly with non-English dubs (`RUS`, `ITA`, etc.) rank below (`0`).
 * - Non-English-original (e.g. `"ja"`, `"de"`):
 *   - `2`: explicitly marked with [originalLanguage], or Dual/Multi Audio (unless listing only
 *     conflicting non-original languages).
 *   - `1`: no language marker at all (possibly original; ranks below marked original and above
 *     other-language-only dubs).
 *   - `0`: marked only with other languages (e.g. Russian dub of a Japanese anime, or English-only
 *     dub of a German movie).
 */
internal fun sourceLanguageRank(source: SourceOption, originalLanguage: String?): Int {
    val orig = LanguageCodes.normalize(originalLanguage) ?: return 0
    val hasOrig = source.languages.any { LanguageCodes.same(it, orig) }
    if (hasOrig) return 2
    if (source.multiAudio) {
        return if (source.languages.isEmpty()) 2 else 1
    }
    if (source.languages.isEmpty()) {
        return if (orig == "en") 2 else 1
    }
    return 0
}
