package com.velvet.player

import java.util.Locale

/** One text track the player currently offers: its group/track index, language and support. */
internal data class TextTrackOption(val groupIndex: Int, val trackIndex: Int, val language: String?, val supported: Boolean)

/**
 * Subtitle on/off. Turning subtitles on picks a text track right away (preferred language first,
 * else the first supported track) and applies it as an override in the same step, so a text track
 * is selected even when Media3's own selection would not change (no track change event follows).
 */
internal class SubtitleToggle(
    private val currentTextTracks: () -> List<TextTrackOption>,
    private val apply: (enabled: Boolean, choice: TextTrackOption?) -> Unit,
) {
    fun set(enabled: Boolean, preferredLanguage: String?) {
        apply(enabled, if (enabled) choose(currentTextTracks(), preferredLanguage) else null)
    }

    companion object {
        fun choose(options: List<TextTrackOption>, preferredLanguage: String?): TextTrackOption? {
            val supported = options.filter { it.supported }
            val wanted = primaryLanguage(preferredLanguage)
            return supported.firstOrNull { wanted != null && primaryLanguage(it.language) == wanted }
                ?: supported.firstOrNull()
        }

        /** "eng", "en", "en-US", "ger" and "de-DE" become "en" / "de" (ISO 639-1 where one exists). */
        internal fun primaryLanguage(code: String?): String? {
            val primary = code?.trim()?.lowercase()?.split('-', '_')?.firstOrNull()?.takeIf { it.isNotEmpty() } ?: return null
            if (primary.length != 3) return primary
            return BIBLIOGRAPHIC[primary] ?: ISO3_TO_ISO1[primary] ?: primary
        }

        private val ISO3_TO_ISO1: Map<String, String> by lazy {
            Locale.getISOLanguages().mapNotNull { iso1 ->
                runCatching { Locale(iso1).isO3Language }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { it to iso1 }
            }.toMap()
        }

        private val BIBLIOGRAPHIC = mapOf(
            "alb" to "sq", "arm" to "hy", "baq" to "eu", "bur" to "my", "chi" to "zh", "cze" to "cs", "dut" to "nl",
            "fre" to "fr", "geo" to "ka", "ger" to "de", "gre" to "el", "ice" to "is", "mac" to "mk", "mao" to "mi",
            "may" to "ms", "per" to "fa", "rum" to "ro", "slo" to "sk", "tib" to "bo", "wel" to "cy",
        )
    }
}

/**
 * Applies an expired-URL recovery only to the player it was meant for. A replaced (or released)
 * player reports false so the caller logs ABANDONED instead of preparing the wrong player.
 */
internal object RecoveryTarget {
    fun <P : Any> applyIfSame(current: P?, recovering: P?, prepare: (P) -> Unit): Boolean {
        if (recovering == null || current !== recovering) return false
        prepare(recovering)
        return true
    }
}
