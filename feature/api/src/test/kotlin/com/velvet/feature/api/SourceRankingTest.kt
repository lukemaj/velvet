package com.velvet.feature.api

import com.velvet.core.model.StreamSource
import org.junit.Assert.assertEquals
import org.junit.Test

class SourceRankingTest {
    private fun torrent(quality: String, range: String, audio: String, size: String, group: String? = null) = SourceOption(
        id = "$quality$range$audio$size", quality = quality, dynamicRange = range, audio = audio, sizeLabel = size, addonName = "Relay",
        stream = StreamSource.RemoteTorrent(infoHash = "0000000000000000000000000000000000000000", fileIdx = 0), bingeGroup = group,
    )

    private fun local(quality: String, range: String, audio: String, size: String) = SourceOption(
        id = "local$quality", quality = quality, dynamicRange = range, audio = audio, sizeLabel = size, addonName = "Harbor",
        stream = StreamSource.DirectHttp(url = "https://example.invalid/file"),
    )

    @Test
    fun aLocal1080pFileDoesNotBeatA4kDolbyVisionSource() {
        // The list a real account showed: a home-library 1080p stereo file first, 4K Dolby Vision after it.
        val sources = listOf(
            local("1080p", "", "AAC 2.0", "3.0 GB"),
            torrent("4K", "Dolby Vision", "E-AC-3 5.1 Atmos", "25.81 GB"),
            torrent("4K", "Dolby Vision", "", "28.5 GB"),
            torrent("4K", "Dolby Vision", "TrueHD Atmos", "78.27 GB"),
        )
        assertEquals(1, defaultSourceIndex(sources))
    }

    @Test
    fun resolutionOutranksDynamicRangeAndDynamicRangeOutranksAudio() {
        assertEquals(1, defaultSourceIndex(listOf(torrent("1080p", "Dolby Vision", "E-AC-3 5.1 Atmos", "8 GB"), torrent("4K", "", "AAC 2.0", "9 GB"))))
        assertEquals(0, defaultSourceIndex(listOf(torrent("4K", "Dolby Vision", "AAC 2.0", "20 GB"), torrent("4K", "HDR10", "E-AC-3 5.1 Atmos", "20 GB"))))
        assertEquals(1, defaultSourceIndex(listOf(torrent("4K", "HDR10", "", "20 GB"), torrent("4K", "HDR10+", "", "20 GB"))))
    }

    @Test
    fun audioOrderIsPassthroughAtmosThenTrueHdAtmosThenLosslessThenMultichannelThenStereo() {
        fun best(vararg audio: String) = audio[defaultSourceIndex(audio.map { torrent("4K", "Dolby Vision", it, "20 GB") })]
        assertEquals("E-AC-3 5.1 Atmos", best("TrueHD 7.1 Atmos", "E-AC-3 5.1 Atmos"))
        assertEquals("TrueHD 7.1 Atmos", best("DTS-HD MA 5.1", "TrueHD 7.1 Atmos"))
        assertEquals("DTS-HD MA 5.1", best("E-AC-3 5.1", "DTS-HD MA 5.1"))
        assertEquals("AC-3 5.1", best("AAC 2.0", "AC-3 5.1"))
        // Unstated audio is better than a stated stereo track, worse than a stated 5.1.
        assertEquals("", best("AAC 2.0", ""))
        assertEquals("E-AC-3 5.1", best("", "E-AC-3 5.1"))
    }

    @Test
    fun amongEqualsTheLocalSourceWinsThenSizeThenTheAddonsOrder() {
        val a = torrent("4K", "Dolby Vision", "E-AC-3 5.1 Atmos", "25 GB")
        assertEquals(1, defaultSourceIndex(listOf(a, local("4K", "Dolby Vision", "E-AC-3 5.1 Atmos", "40 GB"))))
        // A remux far over a sane size loses to an equal release of normal size.
        assertEquals(1, defaultSourceIndex(listOf(torrent("4K", "Dolby Vision", "", "73.17 GB"), torrent("4K", "Dolby Vision", "", "24.9 GB"))))
        // Among sane sizes the larger file has the higher bitrate. This is the list a real account showed.
        assertEquals(
            2,
            defaultSourceIndex(
                listOf(
                    torrent("4K", "Dolby Vision", "E-AC-3 5.1 Atmos", "5.92 GB"), torrent("4K", "Dolby Vision", "E-AC-3 5.1 Atmos", "24.68 GB"),
                    torrent("4K", "Dolby Vision", "E-AC-3 5.1 Atmos", "25.81 GB"), torrent("4K", "Dolby Vision", "E-AC-3 5.1 Atmos", "25.49 GB"),
                ),
            ),
        )
        // Unstated size sits between: below a sane known size, above an oversize one.
        assertEquals(0, defaultSourceIndex(listOf(torrent("4K", "Dolby Vision", "", "24.9 GB"), torrent("4K", "Dolby Vision", "", ""))))
        assertEquals(1, defaultSourceIndex(listOf(torrent("4K", "Dolby Vision", "", "78 GB"), torrent("4K", "Dolby Vision", "", ""))))
        assertEquals(0, defaultSourceIndex(listOf(a, a.copy(id = "second"))))
        assertEquals(0, defaultSourceIndex(emptyList()))
    }

    @Test
    fun aRememberedChoiceWinsWhileItIsStillOffered() {
        val low = torrent("1080p", "", "AAC 2.0", "3 GB", group = "relay-1080")
        val high = torrent("4K", "Dolby Vision", "E-AC-3 5.1 Atmos", "25 GB", group = "relay-4k-dv")
        assertEquals(0, chooseSource(listOf(low, high), rememberedPickKey = "relay-1080"))
        assertEquals(1, chooseSource(listOf(low, high), rememberedPickKey = null))
        // The remembered source is gone for this episode: fall back to the default.
        assertEquals(1, chooseSource(listOf(low, high), rememberedPickKey = "harbor-720"))
    }

    @Test
    fun aChoiceWithoutABingeGroupIsFoundByTheFactsShownNotBySize() {
        val picked = torrent("4K", "HDR10", "DTS-HD MA 5.1", "38.4 GB")
        val nextEpisode = picked.copy(id = "other", sizeLabel = "41.0 GB")
        assertEquals(picked.pickKey, nextEpisode.pickKey)
    }
}
