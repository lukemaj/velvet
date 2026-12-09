package com.velvet.feature.api

import com.velvet.core.model.StreamSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SourceRankingTest {
    private fun torrent(quality: String, range: String, audio: String, size: String, group: String? = null) = SourceOption(
        id = "$quality$range$audio$size", quality = quality, dynamicRange = range, audio = audio, sizeBytes = parseSizeBytes(size), addonName = "Relay",
        stream = StreamSource.RemoteTorrent(infoHash = "0000000000000000000000000000000000000000", fileIdx = 0), bingeGroup = group,
    )

    // The older tests here say nothing of the runtime: for them it is unknown.
    private fun defaultSourceIndex(sources: List<SourceOption>) = defaultSourceIndex(sources, runtimeMs = 0L)
    private fun rankedSourceIndices(sources: List<SourceOption>) = rankedSourceIndices(sources, runtimeMs = 0L)
    private fun chooseSource(sources: List<SourceOption>, remembered: SourcePick?) = chooseSource(sources, remembered, runtimeMs = 0L)

    private fun local(quality: String, range: String, audio: String, size: String) = SourceOption(
        id = "local$quality", quality = quality, dynamicRange = range, audio = audio, sizeBytes = parseSizeBytes(size), addonName = "Harbor",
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
        assertEquals(0, chooseSource(listOf(low, high), SourcePick(null, "relay-1080")))
        assertEquals(1, chooseSource(listOf(low, high), null))
        // The remembered source is gone for this episode: fall back to the default.
        assertEquals(1, chooseSource(listOf(low, high), SourcePick("ffffffffffffffff", "harbor-720")))
    }

    @Test
    fun aChoiceWithoutABingeGroupIsFoundByTheFactsShownNotBySize() {
        val picked = torrent("4K", "HDR10", "DTS-HD MA 5.1", "38.4 GB")
        val nextEpisode = picked.copy(id = "other", sizeBytes = parseSizeBytes("41.0 GB"))
        assertEquals(picked.pickKey, nextEpisode.pickKey)
    }

    private fun hashed(hash: Char, quality: String, range: String, audio: String, size: String) =
        torrent(quality, range, audio, size).copy(id = "t$hash", stream = StreamSource.RemoteTorrent(infoHash = hash.toString().repeat(40), fileIdx = 0))

    @Test
    fun ofTwoSourcesThatLookAlikeTheOneTheViewerChoseComesBack() {
        val first = hashed('a', "4K", "Dolby Vision", "E-AC-3 5.1 Atmos", "24.6 GB")
        val second = hashed('b', "4K", "Dolby Vision", "E-AC-3 5.1 Atmos", "24.9 GB")
        // Nothing on screen tells them apart, and their group key is the same.
        assertEquals(first.pickKey, second.pickKey)
        assertEquals(1, chooseSource(listOf(first, second), second.pick))
        assertEquals(0, chooseSource(listOf(first, second), first.pick))
    }

    @Test
    fun inAnotherEpisodeTheChoiceIsFoundByItsGroup() {
        val chosen = hashed('a', "1080p", "", "AAC 2.0", "3 GB").copy(bingeGroup = "relay-1080")
        val nextLow = hashed('c', "1080p", "", "AAC 2.0", "3.1 GB").copy(bingeGroup = "relay-1080")
        val nextHigh = hashed('d', "4K", "Dolby Vision", "E-AC-3 5.1 Atmos", "25 GB").copy(bingeGroup = "relay-4k")
        // The exact stream is not offered for the next episode; its like is.
        assertEquals(1, chooseSource(listOf(nextHigh, nextLow), chosen.pick))
    }

    @Test
    fun theFingerprintNamesAStreamWithoutShowingIt() {
        val direct = StreamSource.DirectHttp(url = "https://media.invalid/film.mkv?token=SECRET")
        val mark = sourceFingerprint(direct)
        assertEquals(16, mark.length)
        assertEquals(false, mark.contains("SECRET"))
    }

    @Test
    fun theSameAddressFetchedWithOtherHeadersIsAnotherStream() {
        val url = "https://media.invalid/film.mkv"
        val asOne = StreamSource.DirectHttp(url = url, requestHeaders = mapOf("Authorization" to "Bearer SECRET-ONE", "Referer" to "https://a.invalid/"))
        val asOther = asOne.copy(requestHeaders = mapOf("Authorization" to "Bearer SECRET-TWO", "Referer" to "https://a.invalid/"))
        assertEquals(false, sourceFingerprint(asOne) == sourceFingerprint(asOther))
        assertEquals(false, sourceFingerprint(asOne) == sourceFingerprint(StreamSource.DirectHttp(url = url)))
        // The order headers are listed in, and the case of their names, make no difference.
        val reordered = asOne.copy(requestHeaders = mapOf("referer" to "https://a.invalid/", "AUTHORIZATION" to "Bearer SECRET-ONE"))
        assertEquals(sourceFingerprint(asOne), sourceFingerprint(reordered))
        // Only a digest is kept.
        assertEquals(false, sourceFingerprint(asOne).contains("SECRET"))

        // Two options that differ in nothing but a header: the one chosen comes back.
        val first = SourceOption("a", "1080p", "", "", null, "Harbor", stream = asOne)
        val second = SourceOption("b", "1080p", "", "", null, "Harbor", stream = asOther)
        assertEquals(1, chooseSource(listOf(first, second), second.pick))
        assertEquals(0, chooseSource(listOf(first, second), first.pick))
        assertEquals(false, sourceFingerprint(asOne) == sourceFingerprint(StreamSource.DirectHttp(url = "https://media.invalid/other.mkv")))
    }

    @Test
    fun jocIsAtmosThatPassesThroughAndBeatsTrueHd() {
        // Both written without the word Atmos.
        val joc = torrent("4K", "Dolby Vision", "E-AC-3 JOC 5.1", "20 GB")
        val trueHd = torrent("4K", "Dolby Vision", "TrueHD 7.1", "21 GB")
        assertEquals(0, defaultSourceIndex(listOf(joc, trueHd)))
        assertEquals(1, defaultSourceIndex(listOf(trueHd, joc)))
    }

    @Test
    fun plainTrueHdAndDtsHdAreNotTheSameRank() {
        val trueHd = torrent("4K", "HDR10", "TrueHD 7.1", "20 GB")
        val dtsHd = torrent("4K", "HDR10", "DTS-HD MA 7.1", "30 GB")
        // The larger file would win a tie; the codec decides first.
        assertEquals(0, defaultSourceIndex(listOf(trueHd, dtsHd)))
        assertEquals(1, defaultSourceIndex(listOf(dtsHd, trueHd)))
        val dtsX = torrent("4K", "HDR10", "DTS:X 7.1", "20 GB")
        assertEquals(0, defaultSourceIndex(listOf(dtsX, trueHd.copy(sizeBytes = parseSizeBytes("30 GB")))))
    }


    @Test
    fun ofTorrentsEqualInPictureAndSoundTheOneMorePeersHoldPlays() {
        val few = torrent("4K", "Dolby Vision", "E-AC-3 5.1 Atmos", "20 GB").copy(seeders = 6)
        val many = torrent("4K", "Dolby Vision", "E-AC-3 5.1 Atmos", "8 GB").copy(seeders = 60)
        val unsaid = torrent("4K", "Dolby Vision", "E-AC-3 5.1 Atmos", "30 GB")
        // More seeders beat the larger file and the addon's order.
        assertEquals(1, defaultSourceIndex(listOf(few, many, unsaid)))
        // An unstated count stands for exactly the least that is enough: it loses to six, and
        // against five it is a tie that the larger file settles, either way round.
        val five = few.copy(seeders = 5)
        assertEquals(0, defaultSourceIndex(listOf(few, unsaid)))
        assertEquals("unsaid, 30 GB, over five seeders, 20 GB", 0, defaultSourceIndex(listOf(unsaid, five)))
        assertEquals("five seeders, 40 GB, over unsaid, 30 GB", 1, defaultSourceIndex(listOf(unsaid, five.copy(sizeBytes = parseSizeBytes("40 GB")))))
        assertEquals(listOf(1, 0, 2), rankedSourceIndices(listOf(few, many, unsaid)))
        // Seeders decide among equals only: the better picture with enough of them still wins.
        val lesser = torrent("1080p", "", "E-AC-3 5.1", "4 GB").copy(seeders = 900)
        assertEquals(0, defaultSourceIndex(listOf(few, lesser)))
    }

    @Test
    fun aTorrentAlmostNobodyHoldsComesAfterEveryOtherSource() {
        val bestPictureNobodyShares = torrent("4K", "Dolby Vision", "E-AC-3 5.1 Atmos", "20 GB").copy(seeders = 4)
        val plain = torrent("1080p", "", "", "2 GB").copy(seeders = 5)
        val unsaid = torrent("720p", "", "", "1 GB")
        assertEquals(1, defaultSourceIndex(listOf(bestPictureNobodyShares, plain)))
        assertEquals("a torrent whose addon does not say is not held against it", listOf(1, 2, 0), rankedSourceIndices(listOf(bestPictureNobodyShares, plain, unsaid)))
        // A directly served source has no seeders to count and keeps its place.
        val home = local("4K", "Dolby Vision", "E-AC-3 5.1 Atmos", "20 GB")
        assertEquals(1, defaultSourceIndex(listOf(torrent("4K", "Dolby Vision", "E-AC-3 5.1 Atmos", "20 GB").copy(seeders = 500), home)))
        // When nobody shares any of them, the best picture is still the one to try first.
        assertEquals(0, defaultSourceIndex(listOf(bestPictureNobodyShares, plain.copy(seeders = 1))))
    }

    @Test
    fun aTorrentAveragingOverTheBitrateCapComesAfterEverySourceWithinIt() {
        val twoHours = 2 * 60 * 60_000L
        // 54 GB over two hours is exactly 60 Mbit/s: within the cap, and the larger file wins.
        val within = torrent("4K", "Dolby Vision", "E-AC-3 5.1 Atmos", "54 GB")
        val smaller = torrent("4K", "Dolby Vision", "E-AC-3 5.1 Atmos", "40 GB")
        assertEquals(60.0, averageMbit(54_000_000_000L, twoHours)!!, 0.0)
        assertEquals(0, defaultSourceIndex(listOf(within, smaller), twoHours))
        // 70 GB over two hours is about 78 Mbit/s: last, below a worse picture and below a
        // torrent almost nobody holds.
        val over = torrent("4K", "Dolby Vision", "E-AC-3 5.1 Atmos", "70 GB").copy(seeders = 900)
        val plain = torrent("720p", "", "", "1 GB")
        val unshared = torrent("1080p", "", "", "2 GB").copy(seeders = 1)
        assertEquals(listOf(1, 2, 3, 4, 0), rankedSourceIndices(listOf(over, within, smaller, plain, unshared), twoHours))
        // The cap is on the bitrate, not the size: the same 30 GB is fine for a film and too much for a 50 minute episode.
        val thirty = torrent("4K", "Dolby Vision", "", "30 GB")
        val ten = torrent("4K", "Dolby Vision", "", "10 GB")
        assertEquals(0, defaultSourceIndex(listOf(thirty, ten), twoHours))
        assertEquals(1, defaultSourceIndex(listOf(thirty, ten), 50 * 60_000L))
        // A size the addon does not state gives no bitrate and is not held against the source.
        assertEquals(listOf(1, 0), rankedSourceIndices(listOf(torrent("4K", "", "", ""), torrent("4K", "", "", "20 GB")), twoHours))
        // A directly served source does not come through the streaming server and keeps its place.
        assertEquals(1, defaultSourceIndex(listOf(smaller, local("4K", "Dolby Vision", "E-AC-3 5.1 Atmos", "70 GB")), twoHours))
    }

    @Test
    fun withoutARuntimeTheOrderIsWhatItWasBeforeTheBitrateCap() {
        val within = torrent("4K", "Dolby Vision", "E-AC-3 5.1 Atmos", "54 GB")
        val smaller = torrent("4K", "Dolby Vision", "E-AC-3 5.1 Atmos", "40 GB")
        val over = torrent("4K", "Dolby Vision", "E-AC-3 5.1 Atmos", "70 GB")
        val plain = torrent("720p", "", "", "1 GB")
        // No bitrate can be worked out: the 70 GB file is not set below a worse picture, and
        // among equals the files over 45 GB still come after the others, smallest first.
        assertEquals(listOf(1, 0, 2, 3), rankedSourceIndices(listOf(within, smaller, over, plain), runtimeMs = 0L))
    }

    @Test
    fun aSizeIsReadIntoBytesWithTheUnitAsItIsWritten() {
        // Thousands for KB, MB, GB and TB; 1024s for KiB, MiB, GiB and TiB.
        assertEquals(1_500L, parseSizeBytes("1.5 KB"))
        assertEquals(56_250_000_000L, parseSizeBytes("56250 MB"))
        assertEquals(56_250_000_000L, parseSizeBytes("56.25 GB"))
        assertEquals(2_000_000_000_000L, parseSizeBytes("2 TB"))
        assertEquals(1_536L, parseSizeBytes("1.5 KiB"))
        assertEquals(862L * 1024 * 1024, parseSizeBytes("862 MiB"))
        assertEquals(56_264_071_578L, parseSizeBytes("52.4 GiB"))
        assertEquals(2L * 1024 * 1024 * 1024 * 1024, parseSizeBytes("2 TiB"))
        // However it is spaced or cased, with a decimal comma, and in the middle of other text.
        assertEquals(24_900_000_000L, parseSizeBytes("Fixture 2160p DV 5.1 \n 24,9gb | Relay"))
        assertEquals(1_073_741_824L, parseSizeBytes("1GIB"))
        // A plain count of bytes, unless a larger unit is written anywhere in the text.
        assertEquals(123_456L, parseSizeBytes("123456 B"))
        assertEquals(4_000_000_000L, parseSizeBytes("part 2 B, 4 GB"))
        assertNull(parseSizeBytes("Fixture 2024 1080p 10bit"))
        assertNull(parseSizeBytes(""))
        // What the list shows is those same bytes, a thousand megabytes to the gigabyte.
        assertEquals("56.3 GB", formatBytes(56_250_000_000L))
        assertEquals("862 MB", formatBytes(862_740_000L))
        assertEquals("56.3 GB", torrent("4K", "", "", "52.4 GiB").sizeLabel)
        assertEquals("", torrent("4K", "", "", "").sizeLabel)
    }

    @Test
    fun theSameBytesAreOverTheCapHoweverTheirSizeIsWritten() {
        val twoHours = 2 * 60 * 60_000L
        // 56,250,000,000 bytes over two hours is 62.5 Mbit/s.
        assertEquals(62.5, averageMbit(56_250_000_000L, twoHours)!!, 0.0)
        val within = torrent("1080p", "", "", "8 GB")
        for (label in listOf("56.25 GB", "52.4 GiB", "56250 MB")) {
            val over = torrent("4K", "Dolby Vision", "E-AC-3 5.1 Atmos", label)
            assertEquals("labelled $label", listOf(1, 0), rankedSourceIndices(listOf(over, within), twoHours))
        }
        // 52.4 of the decimal kind is 58.2 Mbit/s and within: the unit decides, not the number.
        assertEquals(listOf(0, 1), rankedSourceIndices(listOf(torrent("4K", "Dolby Vision", "E-AC-3 5.1 Atmos", "52.4 GB"), within), twoHours))
        // The addon's exact count is what counts, whatever the label shows.
        // To the byte: one more than 54 GB over two hours is over, however the label rounds it.
        val justOver = torrent("4K", "Dolby Vision", "E-AC-3 5.1 Atmos", "").copy(sizeBytes = 54_000_000_001L)
        assertEquals("54.0 GB", justOver.sizeLabel)
        assertEquals(listOf(1, 0), rankedSourceIndices(listOf(justOver, within), twoHours))
    }

    @Test
    fun theRuntimeIsTheEpisodesWhenItStatesOneElseTheTitles() {
        val series = Title("series:fixture", "Fixture", TitleKind.Series, runtimeMinutes = 45)
        assertEquals(50 * 60_000L, catalogRuntimeMs(series, Episode(1, 1, "One", runtimeMinutes = 50)))
        assertEquals(45 * 60_000L, catalogRuntimeMs(series, Episode(1, 1, "One")))
        assertEquals(45 * 60_000L, catalogRuntimeMs(series, null))
        assertEquals(0L, catalogRuntimeMs(series.copy(runtimeMinutes = null), null))
        assertEquals(0L, catalogRuntimeMs(null, null))
    }

    @Test
    fun matchRefreshedSourceIndexUsesStableIdentityAndFallsBackToRanking() {
        val wanted = SourceOption(
            "s0", "1080p", "", "AAC", 2_000_000_000L, "Harbor",
            stream = StreamSource.DirectHttp("https://cdn.invalid/v?token=old"),
            bingeGroup = "harbor-1080",
            refreshKey = "harbor-key",
        )
        val inserted = SourceOption(
            "s0", "4K", "HDR10", "TrueHD", 20_000_000_000L, "Other",
            stream = StreamSource.DirectHttp("https://other.invalid/4k"),
            bingeGroup = "other-4k",
            refreshKey = "other-key",
        )
        val rotated = wanted.copy(id = "s1", stream = StreamSource.DirectHttp("https://cdn.invalid/v?token=new"))
        assertEquals(1, matchRefreshedSourceIndex(wanted, listOf(inserted, rotated), runtimeMs = 0L))

        // Original source is gone; a 720p source in the same addon and binge group must NOT beat a ranked 4K.
        val sameGroup720 = SourceOption(
            "s0", "720p", "", "AAC", 800_000_000L, "Harbor",
            stream = StreamSource.DirectHttp("https://cdn.invalid/720"),
            bingeGroup = "harbor-1080",
            refreshKey = "harbor-720-key",
        )
        val best4k = SourceOption(
            "s1", "4K", "HDR10", "E-AC-3 5.1", 12_000_000_000L, "Best",
            stream = StreamSource.DirectHttp("https://best.invalid/4k"),
            refreshKey = "best-key",
        )
        assertEquals(1, matchRefreshedSourceIndex(wanted, listOf(sameGroup720, best4k), runtimeMs = 0L))
        // Same behavior even when refreshKey is null: binge group never gates ahead of ranking.
        assertEquals(
            1,
            matchRefreshedSourceIndex(
                wanted.copy(refreshKey = null),
                listOf(sameGroup720.copy(refreshKey = null), best4k.copy(refreshKey = null)),
                runtimeMs = 0L,
            ),
        )
    }

    @Test
    fun matchRefreshedSourceIndexPrefersExactStreamThenOccurrenceAmongEqualKeys() {
        val mirror1 = SourceOption(
            "s0", "1080p", "", "AAC", 2_000_000_000L, "Harbor",
            stream = StreamSource.DirectHttp("https://cdn.invalid/mirror1.mp4?token=v1"),
            bingeGroup = "harbor-1080",
            refreshKey = "harbor-same-key",
        )
        val mirror2 = mirror1.copy(
            id = "s1",
            stream = StreamSource.DirectHttp("https://cdn.invalid/mirror2.mp4?token=v1"),
        )
        val list = listOf(mirror1, mirror2)
        // Unchanged list: choosing the second of two identical-metadata streams starts its exact URL.
        assertEquals(1, matchRefreshedSourceIndex(mirror2, list, runtimeMs = 0L, preferredOccurrence = stableIdentityOccurrence(list, 1)))
        // Even if preferredOccurrence is omitted, exact stream match still picks mirror2.
        assertEquals(1, matchRefreshedSourceIndex(mirror2, list, runtimeMs = 0L))

        // Rotated URLs + an inserted source ahead: occurrence 1 among equal keys picks mirror2's rotated URL.
        val inserted = SourceOption("s0", "720p", "", "AAC", 800_000_000L, "Other", stream = StreamSource.DirectHttp("https://other.invalid/720"), refreshKey = "other-key")
        val mirror1v2 = mirror1.copy(id = "s1", stream = StreamSource.DirectHttp("https://cdn.invalid/mirror1.mp4?token=v2"))
        val mirror2v2 = mirror2.copy(id = "s2", stream = StreamSource.DirectHttp("https://cdn.invalid/mirror2.mp4?token=v2"))
        assertEquals(
            2,
            matchRefreshedSourceIndex(
                mirror2,
                listOf(inserted, mirror1v2, mirror2v2),
                runtimeMs = 0L,
                preferredOccurrence = stableIdentityOccurrence(list, 1),
            ),
        )

        // Two rows sharing the EXACT same stream (e.g. different subtitles): choosing the second resolves to index 1.
        val shared = StreamSource.DirectHttp("https://cdn.invalid/same.mp4")
        val row0NoSubs = SourceOption("s0", "1080p", "", "AAC", 2_000_000_000L, "Harbor", stream = shared, refreshKey = "key-no-subs")
        val row1WithSubs = SourceOption("s1", "1080p", "", "AAC", 2_000_000_000L, "Harbor", stream = shared, refreshKey = "key-with-subs")
        assertEquals(
            1,
            matchRefreshedSourceIndex(
                row1WithSubs,
                listOf(row0NoSubs, row1WithSubs),
                runtimeMs = 0L,
                preferredOccurrence = stableIdentityOccurrence(listOf(row0NoSubs, row1WithSubs), 1),
            ),
        )
        // Even with equal refreshKey and exact same stream, occurrence 1 resolves to index 1.
        val sameKeyRow1 = row0NoSubs.copy(id = "s1")
        val sameKeyList = listOf(row0NoSubs, sameKeyRow1)
        assertEquals(
            1,
            matchRefreshedSourceIndex(
                sameKeyRow1,
                sameKeyList,
                runtimeMs = 0L,
                preferredOccurrence = stableIdentityOccurrence(sameKeyList, 1),
            ),
        )
    }
}
