package com.velvet.core.model.tracks

import java.util.Locale

/**
 * Reduces a language tag to its primary ISO 639-1 subtag so "eng", "en" and "en-US" compare equal.
 * Containers write ISO 639-2 (often the bibliographic form, "ger" or "fre"), Media3 normalizes to
 * BCP 47, and settings may hold either.
 */
object LanguageCodes {
    private val bibliographic = mapOf(
        "alb" to "sq", "arm" to "hy", "baq" to "eu", "bur" to "my", "chi" to "zh", "cze" to "cs",
        "dut" to "nl", "fre" to "fr", "geo" to "ka", "ger" to "de", "gre" to "el", "ice" to "is",
        "mac" to "mk", "mao" to "mi", "may" to "ms", "per" to "fa", "rum" to "ro", "slo" to "sk",
        "tib" to "bo", "wel" to "cy",
    )
    private val legacy = mapOf("iw" to "he", "in" to "id", "ji" to "yi")
    private val undetermined = setOf("und", "mis", "mul", "zxx", "qaa")

    private val terminologyToIso1: Map<String, String> = buildMap {
        for (code in Locale.getISOLanguages()) {
            val iso3 = runCatching { Locale(code).isO3Language }.getOrNull()
            if (!iso3.isNullOrEmpty()) put(iso3, legacy[code] ?: code)
        }
        putAll(bibliographic)
    }

    private data class Tag(val language: String, val script: String?)

    private fun parse(tag: String?): Tag? {
        val subtags = tag?.trim()?.lowercase()?.split('-', '_').orEmpty()
        val first = subtags.firstOrNull()
        if (first.isNullOrEmpty() || first in undetermined) return null
        val iso1 = if (first.length == 3) terminologyToIso1[first] ?: first else first
        val script = subtags.drop(1).firstOrNull { it.length == 4 && it.all(Char::isLetter) }
        return Tag(legacy[iso1] ?: iso1, script)
    }

    /**
     * The comparable form: the ISO 639-1 language plus a script when the tag names one
     * ("eng" and "en-US" give "en", "zh-Hant-TW" gives "zh-hant"), or null when undetermined.
     */
    fun normalize(tag: String?): String? = parse(tag)?.let { t -> t.script?.let { "${t.language}-$it" } ?: t.language }

    /** Same language; a script, when both name one, must match too (Simplified vs Traditional). */
    fun same(left: String?, right: String?): Boolean {
        val l = parse(left) ?: return false
        val r = parse(right) ?: return false
        return l.language == r.language && (l.script == null || r.script == null || l.script == r.script)
    }
}
