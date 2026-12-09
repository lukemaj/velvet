package com.velvet.feature.api

import com.velvet.core.model.ExternalSubtitle
import com.velvet.core.model.SubtitleFormat
import org.junit.Assert.assertEquals
import org.junit.Test

class MergeExternalSubtitlesTest {
    @Test
    fun deduplicatesSameUrlAcrossTwoAddonsWhenStreamHasNoBundledSubtitles() {
        val fromAddonA = ExternalSubtitle(
            id = "sub-a",
            lang = "eng",
            url = "https://subs.invalid/shared.srt",
            label = "English A",
            addonId = "addon.a",
            format = SubtitleFormat.SRT,
        )
        val fromAddonB = ExternalSubtitle(
            id = "sub-b",
            lang = "eng",
            url = " https://subs.invalid/shared.srt ",
            label = "English B",
            addonId = "addon.b",
            format = SubtitleFormat.SRT,
        )
        val distinct = ExternalSubtitle(
            id = "sub-pl",
            lang = "pol",
            url = "https://subs.invalid/pl.srt",
            label = "Polish",
            addonId = "addon.b",
            format = SubtitleFormat.SRT,
        )

        val merged = mergeExternalSubtitles(
            streamSubtitles = emptyList(),
            addonSubtitles = listOf(fromAddonA, fromAddonB, distinct),
        )

        assertEquals(listOf("sub-a", "sub-pl"), merged.map { it.id })
        assertEquals(
            "keeps the first addon's identity for the deduplicated URL",
            "addon.a",
            merged.first().addonId,
        )
    }

    @Test
    fun deduplicatesDuplicateBundledStreamSubtitlesWhenAddonsAreEmpty() {
        val first = ExternalSubtitle(
            id = "stream-1",
            lang = "eng",
            url = "https://subs.invalid/bundled.srt",
            addonId = "stream.addon.1",
            format = SubtitleFormat.SRT,
        )
        val duplicate = ExternalSubtitle(
            id = "stream-2",
            lang = "eng",
            url = "https://subs.invalid/bundled.srt",
            addonId = "stream.addon.2",
            format = SubtitleFormat.SRT,
        )

        val merged = mergeExternalSubtitles(
            streamSubtitles = listOf(first, duplicate),
            addonSubtitles = emptyList(),
        )

        assertEquals(listOf(first), merged)
    }
}
