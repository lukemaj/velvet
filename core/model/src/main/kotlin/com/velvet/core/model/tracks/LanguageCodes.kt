package com.velvet.core.model.tracks

import java.util.Locale

/**
 * Reduces BCP 47 and ISO 639-1/2 tags to comparable individual-language forms ("eng", "en",
 * "en-US" -> "en"; "hbs-hrv" -> "hr"). Uses zero-allocation `when` tables for common/media
 * languages so first-touch initialization avoids eager ICU scans, with lazy [Fallback] for rare codes.
 */
object LanguageCodes {
    private object Fallback {
        val iso3ToIso1: Map<String, String> = buildMap {
            for (c in Locale.getISOLanguages()) {
                runCatching { Locale(c).isO3Language }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { put(it, canonicalLegacy(c)) }
            }
        }
        val validCodes: Set<String> = buildSet { for (c in Locale.getISOLanguages()) add(canonicalLegacy(c)) }
        val englishNames: Map<String, String> = buildMap {
            for (c in Locale.getISOLanguages()) {
                val display = Locale(c).getDisplayLanguage(Locale.ENGLISH).trim().lowercase(Locale.ENGLISH)
                if (display.isNotEmpty() && display != c) put(display, canonicalLegacy(c))
            }
        }
    }

    private fun canonicalLegacy(code: String): String = when (code) {
        "iw" -> "he"; "in" -> "id"; "ji" -> "yi"; "nb", "nn" -> "no"; else -> code
    }

    private fun isUndetermined(code: String): Boolean = when (code) {
        "und", "mis", "mul", "zxx", "qaa", "xx", "zz" -> true; else -> false
    }

    private fun staticIso3ToIso1(code: String): String? = when (code) {
        "alb", "sqi" -> "sq"; "arm", "hye" -> "hy"; "baq", "eus" -> "eu"; "bur", "mya" -> "my"
        "chi", "cmn", "zho" -> "zh"; "cze", "ces" -> "cs"; "dut", "nld" -> "nl"; "fre", "fra" -> "fr"
        "geo", "kat" -> "ka"; "ger", "deu" -> "de"; "gre", "ell" -> "el"; "ice", "isl" -> "is"
        "mac", "mkd" -> "mk"; "mao", "mri" -> "mi"; "may", "msa" -> "ms"; "per", "fas" -> "fa"
        "rum", "ron" -> "ro"; "slo", "slk" -> "sk"; "tib", "bod" -> "bo"; "wel", "cym" -> "cy"
        "afr" -> "af"; "ara", "arb" -> "ar"; "bel" -> "be"; "ben" -> "bn"; "bos" -> "bs"; "bul" -> "bg"
        "cat" -> "ca"; "dan" -> "da"; "eng" -> "en"; "est" -> "et"; "fin" -> "fi"; "glg" -> "gl"
        "guj" -> "gu"; "heb" -> "he"; "hin" -> "hi"; "hrv" -> "hr"; "hun" -> "hu"; "ind" -> "id"
        "ita" -> "it"; "jpn" -> "ja"; "kan" -> "kn"; "kaz" -> "kk"; "khm" -> "km"; "kor" -> "ko"
        "lat" -> "la"; "lav" -> "lv"; "lit" -> "lt"; "mal" -> "ml"; "mar" -> "mr"; "mon" -> "mn"
        "nep" -> "ne"; "nno", "nob", "nor" -> "no"; "pan" -> "pa"; "pol" -> "pl"; "por" -> "pt"
        "rus" -> "ru"; "sin" -> "si"; "slv" -> "sl"; "spa" -> "es"; "srp" -> "sr"; "swa" -> "sw"
        "swe" -> "sv"; "tam" -> "ta"; "tel" -> "te"; "tgl" -> "tl"; "tha" -> "th"; "tur" -> "tr"
        "twi" -> "tw"; "ukr" -> "uk"; "urd" -> "ur"; "uzb" -> "uz"; "vie" -> "vi"; "yid" -> "yi"
        else -> null
    }

    private fun isStaticValidCode(code: String): Boolean = when (code) {
        "af", "ar", "be", "bg", "bn", "bo", "bs", "ca", "cs", "cy", "da", "de", "el", "en", "es",
        "et", "eu", "fa", "fi", "fil", "fr", "gl", "gu", "he", "hi", "hr", "hu", "hy", "id", "is",
        "it", "ja", "ka", "kk", "km", "kn", "ko", "la", "lt", "lv", "mi", "mk", "ml", "mn", "mr",
        "ms", "my", "ne", "nl", "no", "pa", "pl", "pt", "ro", "ru", "si", "sk", "sl", "sq", "sr",
        "sv", "sw", "ta", "te", "th", "tl", "tr", "tw", "uk", "ur", "uz", "vi", "yi", "yue", "zh" -> true
        else -> false
    }

    private fun staticEnglishName(lower: String): String? = when (lower) {
        "afrikaans" -> "af"; "albanian" -> "sq"; "arabic" -> "ar"; "armenian" -> "hy"
        "basque" -> "eu"; "belarusian" -> "be"; "bengali" -> "bn"
        "bokmål", "bokmal", "norwegian", "norwegian bokmål", "norwegian bokmal", "norwegian nynorsk", "nynorsk" -> "no"
        "bosnian" -> "bs"; "bulgarian" -> "bg"; "burmese" -> "my"; "cantonese" -> "yue"
        "castilian", "spanish" -> "es"; "catalan" -> "ca"; "chinese", "mandarin" -> "zh"
        "croatian" -> "hr"; "czech" -> "cs"; "danish" -> "da"; "dutch", "flemish" -> "nl"
        "english" -> "en"; "estonian" -> "et"; "farsi", "persian" -> "fa"; "filipino" -> "fil"
        "finnish" -> "fi"; "french" -> "fr"; "galician" -> "gl"; "georgian" -> "ka"
        "german" -> "de"; "greek" -> "el"; "gujarati" -> "gu"; "hebrew" -> "he"; "hindi" -> "hi"
        "hungarian" -> "hu"; "icelandic" -> "is"; "indonesian" -> "id"; "italian" -> "it"
        "japanese" -> "ja"; "kannada" -> "kn"; "kazakh" -> "kk"; "khmer" -> "km"; "korean" -> "ko"
        "latin" -> "la"; "latvian" -> "lv"; "lithuanian" -> "lt"; "macedonian" -> "mk"
        "malay" -> "ms"; "malayalam" -> "ml"; "maori" -> "mi"; "marathi" -> "mr"; "mongolian" -> "mn"
        "nepali" -> "ne"; "polish" -> "pl"; "portuguese" -> "pt"; "punjabi" -> "pa"
        "romanian" -> "ro"; "russian" -> "ru"; "serbian" -> "sr"; "sinhala" -> "si"
        "slovak" -> "sk"; "slovenian" -> "sl"; "swahili" -> "sw"; "swedish" -> "sv"
        "tagalog" -> "tl"; "tamil" -> "ta"; "telugu" -> "te"; "thai" -> "th"; "tibetan" -> "bo"
        "turkish" -> "tr"; "ukrainian" -> "uk"; "urdu" -> "ur"; "uzbek" -> "uz"
        "vietnamese" -> "vi"; "welsh" -> "cy"; "yiddish" -> "yi"
        else -> null
    }

    private class Tag(val language: String, val script: String?, val region: String?, val variants: List<String>?) {
        fun full(): String {
            if (script == null && region == null && variants == null) return language
            val sb = StringBuilder(16).append(language)
            if (script != null) sb.append('-').append(script)
            if (region != null) sb.append('-').append(region)
            if (variants != null) for (v in variants) sb.append('-').append(v)
            return sb.toString()
        }
    }

    private fun isWs(c: Char): Boolean = Character.isWhitespace(c) || Character.isSpaceChar(c)

    private fun lowerSlice(s: String, start: Int, end: Int): String {
        val out = CharArray(end - start)
        for (i in out.indices) {
            val c = s[start + i]
            if (c.code >= 128) return s.substring(start, end).lowercase(Locale.ENGLISH)
            out[i] = if (c in 'A'..'Z') (c.code + 32).toChar() else c
        }
        return String(out)
    }

    private fun isLetters(s: String): Boolean {
        for (i in 0 until s.length) if (!Character.isLetter(s[i])) return false
        return s.isNotEmpty()
    }

    private fun isDigits(s: String): Boolean {
        for (i in 0 until s.length) if (!Character.isDigit(s[i])) return false
        return s.isNotEmpty()
    }

    private fun parse(tag: String?): Tag? {
        if (tag == null) return null
        var start = 0; var end = tag.length
        while (start < end && isWs(tag[start])) start++
        while (end > start && isWs(tag[end - 1])) end--
        if (start >= end) return null
        val subtags = ArrayList<String>(4)
        var s = start
        while (s < end) {
            while (s < end && (tag[s] == '-' || tag[s] == '_')) s++
            if (s >= end) break
            var e = s
            while (e < end && tag[e] != '-' && tag[e] != '_') e++
            subtags.add(lowerSlice(tag, s, e))
            s = e
        }
        if (subtags.isEmpty() || isUndetermined(subtags[0])) return null
        var i = 1
        val individual = if (i < subtags.size && subtags[i].length == 3 && isLetters(subtags[i])) subtags[i++] else subtags[0]
        val language = canonicalLegacy(if (individual.length == 3) staticIso3ToIso1(individual) ?: Fallback.iso3ToIso1[individual] ?: individual else individual)
        val scriptRaw = if (i < subtags.size && subtags[i].length == 4 && isLetters(subtags[i])) subtags[i++] else null
        val region = if (i < subtags.size && (subtags[i].length == 2 && isLetters(subtags[i]) || subtags[i].length == 3 && isDigits(subtags[i]))) subtags[i++] else null
        var variants: MutableList<String>? = null
        while (i < subtags.size) {
            val v = subtags[i++]
            if (v.length in 5..8 || (v.length == 4 && Character.isDigit(v[0]))) (variants ?: ArrayList<String>(2).also { variants = it }).add(v) else break
        }
        val script = scriptRaw ?: if (language == "zh") when (region) { "tw", "hk", "mo" -> "hant"; "cn", "sg", "my" -> "hans"; else -> null } else null
        return Tag(language, script, region, variants)
    }

    fun normalize(tag: String?): String? = parse(tag)?.let { t -> t.script?.let { "${t.language}-$it" } ?: t.language }

    fun normalizeMetadata(raw: String?): String? {
        if (raw == null) return null
        var pos = 0; val n = raw.length
        while (pos < n) {
            var end = pos
            while (end < n && raw[end] != ',' && raw[end] != '/' && raw[end] != ';') end++
            var a = pos; var b = end
            while (a < b && isWs(raw[a])) a++
            while (b > a && isWs(raw[b - 1])) b--
            pos = end + 1
            if (a >= b) continue
            val trimmed = raw.substring(a, b)
            val lower = lowerSlice(raw, a, b)
            if (isUndetermined(lower) || lower == "n/a" || lower == "unknown") continue
            staticEnglishName(lower)?.let { return it }
            val parsed = parse(trimmed)
            if (parsed != null && isStaticValidCode(parsed.language)) return parsed.script?.let { "${parsed.language}-$it" } ?: parsed.language
            Fallback.englishNames[lower]?.let { return it }
            if (parsed != null && parsed.language in Fallback.validCodes) return parsed.script?.let { "${parsed.language}-$it" } ?: parsed.language
        }
        return null
    }

    fun fullTag(tag: String?): String? = parse(tag)?.full()

    enum class Match { EXACT, COMPATIBLE, NONE }

    fun match(remembered: String?, track: String?): Match {
        val r = parse(remembered); val t = parse(track)
        if (r == null || t == null) return if (r == null && t == null) Match.EXACT else Match.NONE
        if (r.language != t.language || (r.script != null && t.script != null && r.script != t.script)) return Match.NONE
        return if (r.full() == t.full()) Match.EXACT else Match.COMPATIBLE
    }

    fun isBareLanguage(tag: String?): Boolean = parse(tag)?.let { it.script == null && it.region == null && it.variants == null } ?: true

    fun same(left: String?, right: String?): Boolean {
        val l = parse(left) ?: return false; val r = parse(right) ?: return false
        return l.language == r.language && (l.script == null || r.script == null || l.script == r.script)
    }

    fun satisfies(preferred: String?, track: String?): Boolean {
        val p = parse(preferred) ?: return false; val t = parse(track) ?: return false
        return p.language == t.language && (p.script == null || p.script == t.script) &&
            (p.region == null || p.region == t.region) && (p.variants == null || p.variants == t.variants)
    }

    fun overrideSpecificity(ruleTag: String?, audioTag: String?): Int {
        val rule = parse(ruleTag) ?: return -1; val audio = parse(audioTag) ?: return -1
        if (rule.language != audio.language || (rule.script != null && audio.script != null && rule.script != audio.script)) return -1
        val pts = (if (rule.script != null) 4 else 0) + (if (rule.region != null) 2 else 0) + (rule.variants?.size ?: 0)
        if (rule.full() == audio.full()) return 100 + pts
        val conflicts = (rule.region != null && audio.region != null && rule.region != audio.region) ||
            (rule.variants != null && audio.variants != null && rule.variants != audio.variants)
        if (conflicts) return 0
        val general = (rule.script == null || rule.script == audio.script) &&
            (rule.region == null || rule.region == audio.region) && (rule.variants == null || rule.variants == audio.variants)
        return if (general) 10 + pts else 1
    }
}
