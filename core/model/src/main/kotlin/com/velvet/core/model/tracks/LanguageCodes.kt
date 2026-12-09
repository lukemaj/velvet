package com.velvet.core.model.tracks

import java.util.Locale

/**
 * Reduces a language tag to its primary ISO 639-1 subtag so "eng", "en" and "en-US" compare equal.
 * Containers write ISO 639-2 (often the bibliographic form, "ger" or "fre"), Media3 normalizes to
 * BCP 47 (writing some languages in macrolanguage form, "hbs-hrv" for Croatian), and settings may
 * hold either. Every form reduces to the individual language before any comparison.
 */
object LanguageCodes {
    private val bibliographic = mapOf(
        "alb" to "sq", "arm" to "hy", "baq" to "eu", "bur" to "my", "chi" to "zh", "cze" to "cs",
        "dut" to "nl", "fre" to "fr", "geo" to "ka", "ger" to "de", "gre" to "el", "ice" to "is",
        "mac" to "mk", "mao" to "mi", "may" to "ms", "per" to "fa", "rum" to "ro", "slo" to "sk",
        "tib" to "bo", "wel" to "cy",
    )
    private val legacy = mapOf("iw" to "he", "in" to "id", "ji" to "yi", "nb" to "no", "nn" to "no")

    /** Individual languages that stand for their macrolanguage: Mandarin is "zh", Standard Arabic "ar", Norwegian "no". */
    private val macrolanguageDefault = mapOf("cmn" to "zh", "arb" to "ar", "nob" to "no", "nno" to "no")
    private val undetermined = setOf("und", "mis", "mul", "zxx", "qaa", "xx", "zz")

    private val terminologyToIso1: Map<String, String> = buildMap {
        for (code in Locale.getISOLanguages()) {
            val iso3 = runCatching { Locale(code).isO3Language }.getOrNull()
            if (!iso3.isNullOrEmpty()) put(iso3, legacy[code] ?: code)
        }
        putAll(bibliographic)
        put("nob", "no")
        put("nno", "no")
        put("nor", "no")
    }

    private val validLanguageCodes: Set<String> = buildSet {
        for (code in Locale.getISOLanguages()) {
            add(legacy[code] ?: code)
        }
        add("yue")
        add("fil")
    }

    private val englishNameToCode: Map<String, String> = buildMap {
        for (code in Locale.getISOLanguages()) {
            val canonical = legacy[code] ?: code
            val display = Locale(code).getDisplayLanguage(Locale.ENGLISH).trim().lowercase(Locale.ENGLISH)
            if (display.isNotEmpty() && display != code) put(display, canonical)
        }
        put("mandarin", "zh")
        put("cantonese", "yue")
        put("norwegian", "no")
        put("norwegian bokmål", "no")
        put("norwegian bokmal", "no")
        put("norwegian nynorsk", "no")
        put("bokmål", "no")
        put("bokmal", "no")
        put("nynorsk", "no")
        put("castilian", "es")
        put("farsi", "fa")
        put("flemish", "nl")
        put("filipino", "fil")
        put("tagalog", "tl")
    }

    /** A parsed BCP 47 tag: the individual language, script, region and variants, lowercase. */
    private data class Tag(val language: String, val script: String?, val region: String?, val variants: List<String>) {
        fun full(): String = (listOf(language) + listOfNotNull(script, region) + variants).joinToString("-")
    }

    private fun parse(tag: String?): Tag? {
        val subtags = tag?.trim()?.lowercase()?.split('-', '_')?.filter { it.isNotEmpty() }.orEmpty()
        val first = subtags.firstOrNull()
        if (first.isNullOrEmpty() || first in undetermined) return null
        var i = 1
        // An extlang names the individual language within a macrolanguage, and BCP 47 prefers it
        // alone: Media3 writes "hrv" as "hbs-hrv", "ind" as "ms-ind", "nob" as "no-nob", "cmn" as
        // "zh-cmn"; zh-yue is yue (Cantonese).
        val individual = if (i < subtags.size && subtags[i].length == 3 && subtags[i].all(Char::isLetter)) subtags[i++] else first
        val language = iso1(macrolanguageDefault[individual] ?: individual)
        var script: String? = null
        if (i < subtags.size && subtags[i].length == 4 && subtags[i].all(Char::isLetter)) script = subtags[i++]
        var region: String? = null
        if (i < subtags.size && (subtags[i].length == 2 && subtags[i].all(Char::isLetter) || subtags[i].length == 3 && subtags[i].all(Char::isDigit))) {
            region = subtags[i++]
        }
        val variants = ArrayList<String>()
        while (i < subtags.size) {
            val v = subtags[i]
            if (v.length in 5..8 || v.length == 4 && v[0].isDigit()) variants += v else break
            i++
        }
        // Chinese without a script: the region implies it (Taiwan, Hong Kong, Macau use Traditional).
        if (script == null && language == "zh") {
            script = when (region) {
                "tw", "hk", "mo" -> "hant"
                "cn", "sg", "my" -> "hans"
                else -> null
            }
        }
        return Tag(language, script, region, variants)
    }

    private fun iso1(code: String): String {
        val iso1 = if (code.length == 3) terminologyToIso1[code] ?: code else code
        return legacy[iso1] ?: iso1
    }

    /**
     * The comparable form: the language plus a script when the tag names or implies one
     * ("eng" and "en-US" give "en", "zh-Hant-TW" gives "zh-hant"), or null when undetermined.
     */
    fun normalize(tag: String?): String? = parse(tag)?.let { t -> t.script?.let { "${t.language}-$it" } ?: t.language }

    /**
     * Strict normalizer for external metadata fields (`spoken_language`, `language`,
     * `originalLanguage`). Accepts ISO 639-1/2/BCP-47 codes and full English language names
     * (e.g. `"Japanese"` -> `"ja"`, `"Norwegian"` / `"nb"` / `"nn"` / `"nor"` -> `"no"`), and
     * returns null for blanks, `"und"`, TMDB `"xx"`, `"n/a"`, or any unrecognized string.
     */
    fun normalizeMetadata(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        for (segment in raw.split(',', '/', ';')) {
            val trimmed = segment.trim()
            if (trimmed.isEmpty()) continue
            val lower = trimmed.lowercase(Locale.ENGLISH)
            englishNameToCode[lower]?.let { return it }
            val parsed = parse(trimmed) ?: continue
            if (parsed.language in validLanguageCodes) {
                return parsed.script?.let { "${parsed.language}-$it" } ?: parsed.language
            }
        }
        return null
    }

    /**
     * The full comparable tag: individual language, script, region and variants ("pt-BR" gives
     * "pt-br", "zh-TW" gives "zh-hant-tw", "spa-419" gives "es-419", "ca-valencia" stays, "hbs-hrv"
     * gives "hr", "zh-yue-HK" gives "yue-hk"), or null when undetermined. A remembered pick stores
     * this.
     */
    fun fullTag(tag: String?): String? = parse(tag)?.full()

    /** How a file track's tag relates to a remembered one. */
    enum class Match {
        /** Same language, script, region and variants. */
        EXACT,

        /** Same language and a compatible script (same, or one unnamed); region or variant differs. */
        COMPATIBLE,

        /** Another language or another script (zh-Hant vs zh-Hans). */
        NONE,
    }

    fun match(remembered: String?, track: String?): Match {
        val r = parse(remembered)
        val t = parse(track)
        if (r == null || t == null) return if (r == null && t == null) Match.EXACT else Match.NONE
        if (r.language != t.language) return Match.NONE
        if (r.script != null && t.script != null && r.script != t.script) return Match.NONE
        return if (r.full() == t.full()) Match.EXACT else Match.COMPATIBLE
    }

    /** Whether [tag] names nothing beyond the language (an old row such as "pt"). */
    fun isBareLanguage(tag: String?): Boolean = parse(tag)?.let { it.script == null && it.region == null && it.variants.isEmpty() } ?: true

    /** Same language; a script, when both name one, must match too (Simplified vs Traditional). */
    fun same(left: String?, right: String?): Boolean {
        val l = parse(left) ?: return false
        val r = parse(right) ?: return false
        return l.language == r.language && (l.script == null || r.script == null || l.script == r.script)
    }

    /**
     * Whether [track] satisfies every subtag named by [preferred] (language, plus any script,
     * region, or variants on [preferred]). Used to prefer an exact regional or script tag such as
     * "pt-br" or "zh-hant-tw" over other variants of the same language.
     */
    fun satisfies(preferred: String?, track: String?): Boolean {
        val p = parse(preferred) ?: return false
        val t = parse(track) ?: return false
        if (p.language != t.language) return false
        if (p.script != null && p.script != t.script) return false
        if (p.region != null && p.region != t.region) return false
        if (p.variants.isNotEmpty() && p.variants != t.variants) return false
        return true
    }

    /**
     * How specifically [ruleTag] matches [audioTag] for per-audio subtitle overrides; higher wins,
     * and `-1` means [ruleTag] does not match [audioTag]. Exact full-tag matches (`pt-BR` == `pt-br`)
     * beat general prefixes (`zh-Hant`, bare `pt`), which in turn beat conflicting-region fallbacks.
     */
    fun overrideSpecificity(ruleTag: String?, audioTag: String?): Int {
        val rule = parse(ruleTag) ?: return -1
        val audio = parse(audioTag) ?: return -1
        if (rule.language != audio.language) return -1
        if (rule.script != null && audio.script != null && rule.script != audio.script) return -1
        if (rule.full() == audio.full()) return 100 + specificityPoints(rule)
        val regionConflicts = rule.region != null && audio.region != null && rule.region != audio.region
        val variantConflicts = rule.variants.isNotEmpty() && audio.variants.isNotEmpty() && rule.variants != audio.variants
        if (regionConflicts || variantConflicts) return 0
        val ruleMoreGeneral = (rule.script == null || rule.script == audio.script) &&
            (rule.region == null || rule.region == audio.region) &&
            (rule.variants.isEmpty() || rule.variants == audio.variants)
        return if (ruleMoreGeneral) 10 + specificityPoints(rule) else 1
    }

    private fun specificityPoints(tag: Tag): Int =
        (if (tag.script != null) 4 else 0) +
            (if (tag.region != null) 2 else 0) +
            tag.variants.size
}
