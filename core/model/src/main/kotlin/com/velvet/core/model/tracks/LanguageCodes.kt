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

    /** The comparable primary language, or null for a missing or undetermined tag. */
    fun primary(tag: String?): String? {
        val subtag = tag?.trim()?.lowercase()?.split('-', '_')?.firstOrNull()
        if (subtag.isNullOrEmpty() || subtag in undetermined) return null
        val iso1 = if (subtag.length == 3) terminologyToIso1[subtag] ?: subtag else subtag
        return legacy[iso1] ?: iso1
    }

    fun same(left: String?, right: String?): Boolean {
        val l = primary(left) ?: return false
        return l == primary(right)
    }
}
