package com.velvet.player

import org.junit.Assert.assertEquals
import org.junit.Test

/** Table of which tracks an A1-like file keeps for each request shape. */
class Mp4TrackKeepPolicyTest {
    private fun t(i: Long, handler: String, entry: String, lang: String? = null, enabled: Boolean = true) =
        Mp4TrakInfo(typeFieldOffset = i, handler = handler, sampleEntry = entry, language = lang, enabled = enabled)

    private val video = t(1, "vide", "dvh1")
    private val eac3Joc = t(2, "soun", "ec-3", "eng", enabled = true)
    private val eac3Second = t(3, "soun", "ec-3", "eng", enabled = false)
    private val truehd = t(4, "soun", "mlpa", "eng", enabled = false)
    private val subEng = t(5, "sbtl", "tx3g", "eng", enabled = true)
    private val subPol = t(6, "sbtl", "tx3g", "pol", enabled = false)
    private val subDeu = t(7, "sbtl", "tx3g", "deu", enabled = false)
    private val data = t(8, "meta", "mebx")
    private val cover = t(9, "vide", "jpeg")
    private val all = listOf(video, eac3Joc, eac3Second, truehd, subEng, subPol, subDeu, data, cover)

    private fun kept(policy: Mp4TrackKeepPolicy, tracks: List<Mp4TrakInfo> = all) = tracks - policy.tracksToDrop(tracks).toSet()

    @Test
    fun subtitlesOffKeepsVideoAndTheEnabledAudioOnly() {
        assertEquals(listOf(video, eac3Joc), kept(Mp4TrackKeepPolicy(subtitlesEnabled = false)))
    }

    @Test
    fun subtitlesOnKeepTheRequestedLanguageInEitherCodeForm() {
        assertEquals(listOf(video, eac3Joc, subPol), kept(Mp4TrackKeepPolicy(true, preferredSubtitleLanguage = "pl")))
        assertEquals(listOf(video, eac3Joc, subDeu), kept(Mp4TrackKeepPolicy(true, preferredSubtitleLanguage = "deu")))
    }

    @Test
    fun subtitlesOnWithoutAMatchKeepTheEnabledTrack() {
        assertEquals(listOf(video, eac3Joc, subEng), kept(Mp4TrackKeepPolicy(true, preferredSubtitleLanguage = "jpn")))
        assertEquals(listOf(video, eac3Joc, subEng), kept(Mp4TrackKeepPolicy(true)))
    }

    @Test
    fun preferredAudioMimeWinsOverTheEnabledFlag() {
        assertEquals(listOf(video, truehd), kept(Mp4TrackKeepPolicy(false, preferredAudioMime = "audio/true-hd")))
    }

    @Test
    fun withoutAnEnabledAudioTheFirstAudioIsKept() {
        val tracks = listOf(video, eac3Second, truehd)
        assertEquals(listOf(video, eac3Second), kept(Mp4TrackKeepPolicy(false), tracks))
    }

    @Test
    fun aFileWithoutPlayableVideoIsLeftUntouched() {
        val tracks = listOf(cover, eac3Joc, subEng)
        assertEquals(tracks, kept(Mp4TrackKeepPolicy(false), tracks))
    }
}
