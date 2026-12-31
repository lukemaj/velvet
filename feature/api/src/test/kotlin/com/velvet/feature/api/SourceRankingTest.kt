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
    fun aDirectStreamPlaysBeforeEveryTorrentHoweverGoodTheTorrent() {
        val sources = listOf(
            torrent("4K", "Dolby Vision", "E-AC-3 5.1 Atmos", "25.81 GB"),
            local("1080p", "", "AAC 2.0", "3.0 GB"),
            torrent("4K", "Dolby Vision", "TrueHD Atmos", "78.27 GB"),
        )
        assertEquals(1, defaultSourceIndex(sources))
        assertEquals(listOf(1, 0, 2), rankedSourceIndices(sources))
    }

    @Test
    fun theOriginalLanguageStillComesBeforeADirectStream() {
        val dubbedDirect = local("4K", "Dolby Vision", "E-AC-3 5.1", "20 GB").copy(languages = setOf("pl"))
        val originalTorrent = torrent("1080p", "", "AAC 2.0", "2 GB").copy(languages = setOf("en"))
        assertEquals(1, defaultSourceIndex(listOf(dubbedDirect, originalTorrent), runtimeMs = 0L, originalLanguage = "en"))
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
    fun japaneseOriginal1080pSourceBeats4kRussianOnlyDub() {
        val rus4k = torrent("4K", "Dolby Vision", "E-AC-3 5.1 Atmos", "12 GB").copy(languages = setOf("ru"))
        val unmarked4k = torrent("4K", "HDR10", "E-AC-3 5.1", "10 GB")
        val bareMulti4k = torrent("4K", "Dolby Vision", "E-AC-3 5.1", "11 GB").copy(
            languages = parseSourceLanguages("Anime.S01E01.2160p.Dual.Audio.Multi.mkv"),
        )
        val jpn1080 = torrent("1080p", "", "AAC 2.0", "1.4 GB").copy(languages = setOf("ja"))
        val dualWithJpn1080 = torrent("1080p", "HDR10", "E-AC-3 5.1", "3.0 GB").copy(
            languages = parseSourceLanguages("Anime.S01E01.1080p.Dual.Audio.ENG.JPN.mkv"),
        )

        // Marked Japanese beats 4K Russian-only dub and beats unmarked / bare Multi 4K.
        assertEquals(
            "1080p Japanese beats 4K Russian-only dub",
            1,
            defaultSourceIndex(listOf(rus4k, jpn1080), runtimeMs = 0L, originalLanguage = "ja"),
        )
        // Confirmed Japanese (dualWithJpn1080 > jpn1080) outranks unmarked (bareMulti4k > unmarked4k),
        // which outranks Russian-only 4K.
        assertEquals(
            listOf(4, 3, 2, 1, 0),
            rankedSourceIndices(listOf(rus4k, unmarked4k, bareMulti4k, jpn1080, dualWithJpn1080), runtimeMs = 0L, originalLanguage = "ja"),
        )
        // Confirmed original language also outranks the seeder threshold.
        val unsharedJpn = jpn1080.copy(seeders = 2)
        assertEquals(
            "unshared Japanese torrent ranks above unmarked and dubbed sources",
            listOf(2, 1, 0),
            rankedSourceIndices(listOf(rus4k, unmarked4k, unsharedJpn), runtimeMs = 0L, originalLanguage = "ja"),
        )
    }

    @Test
    fun originalLanguageOutranksBitrateAndPictureWhilePictureOrdersItsTier() {
        val dub = torrent("4K", "Dolby Vision", "E-AC-3 5.1 Atmos", "10 GB").copy(languages = setOf("ru"), seeders = 20)
        val original1080 = torrent("1080p", "", "AAC 2.0", "70 GB").copy(languages = setOf("ja"), seeders = 20)
        val original4k = torrent("4K", "", "AAC 2.0", "70 GB").copy(languages = setOf("ja"), seeders = 20)
        val original4kDv = original4k.copy(dynamicRange = "Dolby Vision")
        val runtime = 2 * 60 * 60_000L

        assertEquals(listOf(1, 0), rankedSourceIndices(listOf(dub, original1080), runtime, "ja"))
        assertEquals(listOf(3, 2, 1, 0), rankedSourceIndices(listOf(dub, original1080, original4k, original4kDv), runtime, "ja"))
    }

    @Test
    fun germanOriginal720pSourceBeats4kEnglishOnlySource() {
        val eng4k = torrent("4K", "Dolby Vision", "E-AC-3 5.1 Atmos", "20 GB").copy(languages = setOf("en"))
        val ger720 = torrent("720p", "", "AC-3 5.1", "2.5 GB").copy(languages = setOf("de"))

        assertEquals(
            "720p German source beats 4K English-only dub for a German-original movie",
            1,
            defaultSourceIndex(listOf(eng4k, ger720), runtimeMs = 0L, originalLanguage = "de"),
        )
    }

    @Test
    fun englishOriginalTitleAndUnknownOriginalLanguageRankAsToday() {
        val unmarked4kDv = torrent("4K", "Dolby Vision", "E-AC-3 5.1 Atmos", "25 GB")
        val eng1080 = torrent("1080p", "", "AC-3 5.1", "4 GB").copy(languages = setOf("en"))
        val rus4k = torrent("4K", "Dolby Vision", "E-AC-3 5.1 Atmos", "26 GB").copy(languages = setOf("ru"))

        // English-original: standard unmarked 4K DV still beats 1080p explicitly tagged ENG.
        assertEquals(
            0,
            defaultSourceIndex(listOf(unmarked4kDv, eng1080), runtimeMs = 0L, originalLanguage = "en"),
        )
        // English-original: a Russian-only dub still loses to unmarked English.
        assertEquals(
            listOf(0, 1, 2),
            rankedSourceIndices(listOf(unmarked4kDv, eng1080, rus4k), runtimeMs = 0L, originalLanguage = "en"),
        )
        // Unknown original language (null): ranking is identical to today (rus4k has larger size so wins).
        assertEquals(
            listOf(2, 0, 1),
            rankedSourceIndices(listOf(unmarked4kDv, eng1080, rus4k), runtimeMs = 0L, originalLanguage = null),
        )
    }

    @Test
    fun rememberedPickStillWinsOverOriginalLanguageRanking() {
        val rus4k = torrent("4K", "Dolby Vision", "E-AC-3 5.1 Atmos", "12 GB", group = "rus-4k").copy(languages = setOf("ru"))
        val jpn1080 = torrent("1080p", "", "AAC 2.0", "1.4 GB", group = "jpn-1080").copy(languages = setOf("ja"))

        assertEquals(
            "without remembered pick, Japanese 1080p wins",
            1,
            chooseSource(listOf(rus4k, jpn1080), remembered = null, runtimeMs = 0L, originalLanguage = "ja"),
        )
        assertEquals(
            "remembered pick still wins even when it is not the original language",
            0,
            chooseSource(listOf(rus4k, jpn1080), remembered = rus4k.pick, runtimeMs = 0L, originalLanguage = "ja"),
        )
    }

    @Test
    fun sourceLanguageParserIsConservativeAndCountsAudioOnly() {
        assertEquals(setOf("ru"), parseSourceLanguages("Torrentio 4K\nShow.S01E01.2160p.RUS.mkv\n🇷🇺"))
        assertEquals(setOf("ja"), parseSourceLanguages("[SubsPlease] Anime - 01 (1080p) [JPN] 🇯🇵"))
        assertEquals(setOf("de"), parseSourceLanguages("Das.Leben.der.Anderen.720p.German.DL 🇩🇪"))
        assertEquals(setOf("en", "ja"), parseSourceLanguages("Anime.1080p.Dual-Audio.mkv 🇬🇧 / 🇯🇵"))
        assertEquals(setOf("it"), parseSourceLanguages("Film.2024.1080p.ITA.WEB-DL 🇮🇹"))
        // Bare Multi / Dual Audio without explicit language stays unmarked (emptySet).
        assertEquals(emptySet<String>(), parseSourceLanguages("Anime.S01E01.1080p.BluRay.Dual.Audio.Multi.x265"))
        // Norwegian variants unify to "no".
        assertEquals(setOf("no"), parseSourceLanguages("Film.2024.1080p.NOR.mkv"))
        assertEquals(setOf("no"), parseSourceLanguages("Film.2024.1080p.NOB.mkv"))
        assertEquals(setOf("no"), parseSourceLanguages("Film.2024.1080p.NNO.mkv"))
        assertEquals(setOf("no"), parseSourceLanguages("Film.2024.1080p.Norwegian.mkv 🇳🇴"))
        // Ambiguous title/rip tokens (UK, BR, mixed-case Vie/Ron/Por) must NOT false-positive.
        assertEquals(emptySet<String>(), parseSourceLanguages("The.Office.UK.S01E01.1080p.mkv"))
        assertEquals(emptySet<String>(), parseSourceLanguages("Movie.2020.1080p.BR-Rip.x264.mkv"))
        assertEquals(emptySet<String>(), parseSourceLanguages("La.Vie.en.Rose.2007.1080p.BluRay.mkv"))
        assertEquals(emptySet<String>(), parseSourceLanguages("Ron.s.Gone.Wrong.2021.2160p.mkv"))
        assertEquals(emptySet<String>(), parseSourceLanguages("La.Casa.de.Papel.S01E01.1080p.WEB-DL.Real-Debrid"))
        assertEquals(emptySet<String>(), parseSourceLanguages("It.2017.2160p.UHD.BluRay.HDR10.DTS-HD.MA.mkv"))
        // Subtitle sections, flags in subtitle sections, and forward/reversed subtitle qualifiers are ignored.
        assertEquals(setOf("ru"), parseSourceLanguages("Audio: RUS | Subtitles: JPN"))
        assertEquals(setOf("ru"), parseSourceLanguages("Audio: 🇷🇺 | Subtitles: 🇯🇵 🇬🇧"))
        assertEquals(emptySet<String>(), parseSourceLanguages("Movie.1080p.SUB.ENG.mkv"))
        assertEquals(emptySet<String>(), parseSourceLanguages("Movie.1080p.Subs: EN, RU"))
        assertEquals(emptySet<String>(), parseSourceLanguages("[SubsPlease] Anime - 01 (1080p) [EngSub] [Multi-Subs]"))
        assertEquals(emptySet<String>(), parseSourceLanguages("Anime.S01E01.1080p.VOSTFR.mkv"))
    }

    @Test
    fun subtitleMarkerAndExplicitAudioListGrammar() {
        data class Case(val label: String, val fields: List<String?>, val expected: Set<String>)
        val cases = listOf(
            // Round 4 explicit audio list grammar cases
            Case("Audio: RUS (JPN Subs)", listOf("Audio: RUS (JPN Subs)"), setOf("ru")),
            Case("Audio: RUS, JPN Subs", listOf("Audio: RUS, JPN Subs"), setOf("ru")),
            Case("Audio: RUS / JPN Subs", listOf("Audio: RUS / JPN Subs"), setOf("ru")),
            Case("Audio: RUS, JPNSUB", listOf("Audio: RUS, JPNSUB"), setOf("ru")),
            Case("Audio: RUS, JPSUB", listOf("Audio: RUS, JPSUB"), setOf("ru")),
            Case("Audio: RUS, JapaneseSub", listOf("Audio: RUS, JapaneseSub"), setOf("ru")),
            Case("Audio: RUS (JPN Subtitles)", listOf("Audio: RUS (JPN Subtitles)"), setOf("ru")),
            Case("Dual.Audio.ENG.SUB.mkv", listOf("Anime.S01E01.2160p.Dual.Audio.ENG.SUB.mkv"), emptySet()),
            Case("Dual.Audio.EN.Subs", listOf("Dual.Audio.EN.Subs"), emptySet()),
            Case("Dual.Audio.English.Sub", listOf("Dual.Audio.English.Sub"), emptySet()),
            Case("Dual-Audio.JPN.Sub", listOf("Dual-Audio.JPN.Sub"), emptySet()),
            Case("MULTi (ENG SUB)", listOf("Film.2024.MULTi (ENG SUB)"), emptySet()),
            Case("Dual-Audio JP flag Subs", listOf("Dual-Audio 🇯🇵 Subs"), emptySet()),
            Case("MULTi.ENG.HardSub", listOf("MULTi.ENG.HardSub"), emptySet()),
            Case("Dual-Audio.JPN-ENG", listOf("Dual-Audio.JPN-ENG"), setOf("ja", "en")),
            Case("MULTi.VFF", listOf("MULTi.VFF"), setOf("fr")),
            Case("Audio: RUS | Subs JP flag", listOf("Audio: RUS | Subs 🇯🇵"), setOf("ru")),
            Case("English.Subtitled", listOf("English.Subtitled"), emptySet()),
            // Round 3 subtitle-marked ambiguous names -> unmarked
            Case("RUS.SUB[JPN]", listOf("Film.2160p.RUS.SUB[JPN].mkv"), emptySet()),
            Case("ENG.SUB.SRP", listOf("ENG.SUB.SRP"), emptySet()),
            Case("RUS.SUB.JPN", listOf("Film.2160p.RUS.SUB.JPN.mkv"), emptySet()),
            Case("JPN.SUB.ENG", listOf("Anime.1080p.JPN.SUB.ENG.mkv"), emptySet()),
            Case("GER.SUB.ENG", listOf("GER.SUB.ENG"), emptySet()),
            Case("German.Sub.English", listOf("German.Sub.English"), emptySet()),
            Case("RUS.SUB.ENG", listOf("RUS.SUB.ENG"), emptySet()),
            Case("JPN.Sub.EN", listOf("JPN.Sub.EN"), emptySet()),
            Case("SUB.ENG.ITA", listOf("Movie.1080p.SUB.ENG.ITA.mkv"), emptySet()),
            Case("Subs.EN.FR.DE", listOf("Movie.1080p.Subs.EN.FR.DE.mkv"), emptySet()),
            Case("Multi-Subs.JPN", listOf("Anime.1080p.Multi-Subs.JPN.mkv"), emptySet()),
            Case("ENG.SUB.mkv", listOf("Show.S01E01.1080p.ENG.SUB.mkv"), emptySet()),
            Case("JPN.ENGSUB.mkv", listOf("Show.S01E01.1080p.JPN.ENGSUB.mkv"), emptySet()),
            Case("MULTi.ENG.SUB.mkv", listOf("Film.2024.1080p.MULTi.ENG.SUB.mkv"), emptySet()),
            Case("Audio: RUS | Subtitles JP GB flags", listOf("Audio: RUS | Subtitles 🇯🇵 🇬🇧"), setOf("ru")),
            Case("Dual-Audio.JPN-ENG.Multi-Subs", listOf("Anime.1080p.Dual-Audio.JPN-ENG.Multi-Subs.mkv"), setOf("ja", "en")),
            Case("MULTi.JPN-ENG.Multi-Subs", listOf("Film.2024.1080p.MULTi.JPN-ENG.Multi-Subs.mkv"), setOf("ja", "en")),
            Case("MULTi: JPN, ENG | Subs FR flag", listOf("Film.2024.1080p.MULTi: JPN, ENG | Subs 🇫🇷"), setOf("ja", "en")),
            // Non-subtitle "sub*" words keep normal parsing
            Case("SubsPlease [JPN] flag", listOf("[SubsPlease] Anime - 01 (1080p) [JPN] 🇯🇵"), setOf("ja")),
            Case("The.Substance RUS", listOf("The.Substance.2024.2160p.RUS.mkv"), setOf("ru")),
            // Per-field & line-break boundaries
            Case(
                "Subs in description does not hide JPN in filename",
                listOf("Torrentio", "Torrentio 1080p", "Show.S01E01\nSubs: EN", "Show.S01E01.1080p.JPN.mkv"),
                setOf("ja"),
            ),
            Case(
                "Subs in description does not hide RUS in filename",
                listOf("Torrentio", "Torrentio 4K", "Show.S01E01\nSubs: EN", "Show.S01E01.2160p.RUS.mkv"),
                setOf("ru"),
            ),
            Case(
                "Audio section in description does not bleed into IT filename",
                listOf("Torrentio", "Torrentio 1080p", "Movie\nAudio: RUS", "IT.2017.1080p.mkv"),
                setOf("ru"),
            ),
            Case(
                "Audio section stops at line break before IT on next line",
                listOf("Movie\nAudio:\nIT.2017.1080p.mkv"),
                emptySet(),
            ),
            Case("single field ENG.Sub + JP flag", listOf("Anime.S01E01.1080p.ENG.Sub\n🇯🇵"), emptySet()),
            Case("single field ENG.SUB + JPN", listOf("Anime.S01E01.1080p.ENG.SUB\nJPN"), emptySet()),
            Case("single field RUS.Sub + JP flag", listOf("Anime.S01E01.1080p.RUS.Sub\n🇯🇵"), emptySet()),
            Case("ENG.HardSub", listOf("ENG.HardSub"), emptySet()),
            Case("HardSub.ENG", listOf("HardSub.ENG"), emptySet()),
            Case("SoftSub.ENG", listOf("SoftSub.ENG"), emptySet()),
            Case("RUS.HardSub.JPN", listOf("RUS.HardSub.JPN"), emptySet()),
            // Round 5: explicit audio list scanner runs in no-marker fields too + adjacent/glued flags
            Case("no-marker Dual.Audio.EN.JA", listOf("Film.2160p.WEB-DL.Dual.Audio.EN.JA"), setOf("en", "ja")),
            Case("no-marker Dual-Audio.EN.JP.mkv", listOf("Dual-Audio.EN.JP.mkv"), setOf("en", "ja")),
            Case("no-marker MULTi: EN, JA", listOf("MULTi: EN, JA"), setOf("en", "ja")),
            Case("no-marker Dual-Audio.ENG.JP.mkv", listOf("Dual-Audio.ENG.JP.mkv"), setOf("en", "ja")),
            Case("adjacent flags without separator", listOf("Audio: 🇷🇺🇯🇵 | Subs: EN"), setOf("ru", "ja")),
            Case("flag glued to subtitle marker", listOf("Audio: RUS, 🇯🇵Subs"), setOf("ru")),
        )
        for (case in cases) {
            assertEquals(case.label, case.expected, parseSourceLanguages(*case.fields.toTypedArray()))
        }
    }

    @Test
    fun japaneseOriginalTitleRanksConfirmedJapaneseOverUnmarkedOverRussianOnly() {
        val rusOnly4k = torrent("4K", "Dolby Vision", "E-AC-3 5.1 Atmos", "14 GB").copy(
            languages = parseSourceLanguages("Audio: RUS (JPN Subs)"),
        )
        val rusCommaJpnSubs4k = torrent("4K", "Dolby Vision", "E-AC-3 5.1 Atmos", "12 GB").copy(
            languages = parseSourceLanguages("Audio: RUS, JPN Subs"),
        )
        val unmarkedDualAudioSub4k = torrent("4K", "HDR10", "E-AC-3 5.1", "10 GB").copy(
            languages = parseSourceLanguages("Anime.S01E01.2160p.Dual.Audio.ENG.SUB.mkv"),
        )
        val unmarkedSub1080 = torrent("1080p", "", "AC-3 5.1", "4 GB").copy(
            languages = parseSourceLanguages("Anime.1080p.JPN.SUB.ENG.mkv"),
        )
        val confirmedJpn1080 = torrent("1080p", "", "AAC 2.0", "2 GB").copy(
            languages = parseSourceLanguages("Anime.1080p.Dual-Audio.JPN-ENG.Multi-Subs.mkv"),
        )

        assertEquals(
            listOf(4, 2, 3, 0, 1),
            rankedSourceIndices(
                listOf(rusOnly4k, rusCommaJpnSubs4k, unmarkedDualAudioSub4k, unmarkedSub1080, confirmedJpn1080),
                runtimeMs = 0L,
                originalLanguage = "ja",
            ),
        )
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

        // When the refreshed source disappears on a non-English original title, fallback ranking respects originalLanguage.
        val rus4k = best4k.copy(languages = setOf("ru"))
        val jpn1080 = SourceOption(
            "s2", "1080p", "", "AAC 2.0", 1_400_000_000L, "SubAddon",
            stream = StreamSource.DirectHttp("https://sub.invalid/1080"),
            languages = setOf("ja"),
            refreshKey = "jpn-key",
        )
        assertEquals(
            1,
            matchRefreshedSourceIndex(wanted, listOf(rus4k, jpn1080), runtimeMs = 0L, originalLanguage = "ja"),
        )
        assertEquals(
            1,
            matchRefreshedSourceIndex(
                wanted.copy(refreshKey = null),
                listOf(rus4k.copy(refreshKey = null), jpn1080.copy(refreshKey = null)),
                runtimeMs = 0L,
                originalLanguage = "ja",
            ),
        )
    }

    @Test
    fun matchRefreshedSourceIndexPrefersExactStreamThenStableKeyThenRanking() {
        val mirror1 = SourceOption(
            "s0", "1080p", "", "AAC", 2_000_000_000L, "Harbor",
            stream = StreamSource.DirectHttp("https://cdn.invalid/mirror1.mp4?token=v1"),
            bingeGroup = "harbor-1080",
            refreshKey = "harbor-key",
        )
        val mirror2 = mirror1.copy(
            id = "s1",
            stream = StreamSource.DirectHttp("https://cdn.invalid/mirror2.mp4?token=v1"),
        )
        // Exact stream match picks mirror2 even when metadata/refreshKey match mirror1.
        assertEquals(1, matchRefreshedSourceIndex(mirror2, listOf(mirror1, mirror2), runtimeMs = 0L))

        // Rotated URL + inserted source ahead: stable key matches the rotated row.
        val inserted = SourceOption("s0", "720p", "", "AAC", 800_000_000L, "Other", stream = StreamSource.DirectHttp("https://other.invalid/720"), refreshKey = "other-key")
        val rotated = mirror1.copy(id = "s1", stream = StreamSource.DirectHttp("https://cdn.invalid/mirror1.mp4?token=v2"))
        assertEquals(1, matchRefreshedSourceIndex(mirror1, listOf(inserted, rotated), runtimeMs = 0L))

        // Rotated mirror: two different streams share metadata; select the second; only its URL rotates
        // while the first stays unchanged. Unchanged sibling is excluded so index 1 matches, not index 0.
        val previous = listOf(mirror1, mirror2)
        val mirror2Rotated = mirror2.copy(stream = StreamSource.DirectHttp("https://cdn.invalid/mirror2.mp4?token=v2"))
        assertEquals(
            1,
            matchRefreshedSourceIndex(
                wanted = mirror2,
                fresh = listOf(mirror1, mirror2Rotated),
                runtimeMs = 0L,
                previous = previous,
            ),
        )
        // Reordered too: still resolves the rotated second mirror.
        assertEquals(
            0,
            matchRefreshedSourceIndex(
                wanted = mirror2,
                fresh = listOf(mirror2Rotated, mirror1),
                runtimeMs = 0L,
                previous = previous,
            ),
        )
        // If mirror2 disappears completely while mirror1 stays unchanged, fallback ranking still considers all fresh rows.
        val best4k = SourceOption("s2", "4K", "HDR10", "E-AC-3 5.1", 12_000_000_000L, "Best", stream = StreamSource.DirectHttp("https://best.invalid/4k"), refreshKey = "best-key")
        assertEquals(
            1,
            matchRefreshedSourceIndex(
                wanted = mirror2,
                fresh = listOf(mirror1, best4k),
                runtimeMs = 0L,
                previous = listOf(mirror1, mirror2, best4k),
            ),
        )
    }

    @Test
    fun joinedDualAudioAndMultiAudioHeadersKeepExplicitLanguageTagsAndBeatUnmarked4k() {
        assertEquals(setOf("en", "ja"), parseSourceLanguages("Movie.2024.1080p.DualAudio.EN.JA.mkv"))
        assertEquals(setOf("en", "ja"), parseSourceLanguages("Movie.2024.1080p.MultiAudio.EN.JA.1080p.Subs.mkv"))
        assertEquals(setOf("en"), parseSourceLanguages("Movie.2024.1080p.MultiAudio.EN.JA.Subs.mkv"))
        assertEquals(setOf("en", "ja"), parseSourceLanguages("DualAudio: EN, JA | HardSub"))
        assertEquals(setOf("fr", "en"), parseSourceLanguages("MultiAudio=FR/EN"))

        val unmarked4k = SourceOption("s0", "4K", "HDR10", "E-AC-3 5.1", 12_000_000_000L, "Addon", languages = emptySet())
        val dualAudio1080 = SourceOption(
            "s1", "1080p", "", "AAC 2.0", 4_000_000_000L, "Addon",
            languages = parseSourceLanguages("Film.1080p.DualAudio.EN.JA.mkv"),
        )
        assertEquals(1, chooseSource(listOf(unmarked4k, dualAudio1080), remembered = null, runtimeMs = 0L, originalLanguage = "ja"))
    }

    @Test
    fun adjacentFlagRunsPairStrictlyFromRunStartWithoutCrossingBoundaries() {
        // FR + UA must never pair R + U across the boundary into Russian.
        val frUa = parseSourceLanguages("2160p \uD83C\uDDEB\uD83C\uDDF7\uD83C\uDDFA\uD83C\uDDE6") // 🇫🇷🇺🇦
        assertEquals(setOf("fr", "uk"), frUa)

        val frUa4k = SourceOption("s0", "4K", "HDR10", "E-AC-3 5.1", 12_000_000_000L, "Addon", languages = frUa)
        val ru1080 = SourceOption(
            "s1", "1080p", "", "AAC 2.0", 4_000_000_000L, "Addon",
            languages = parseSourceLanguages("1080p \uD83C\uDDF7\uD83C\uDDFA"), // 🇷🇺
        )
        assertEquals(1, chooseSource(listOf(frUa4k, ru1080), remembered = null, runtimeMs = 0L, originalLanguage = "ru"))

        // Adjacent multi-flag runs pair strictly in order; unmapped pairs are consumed whole and odd leftovers ignored.
        assertEquals(setOf("en", "ru", "ja"), parseSourceLanguages("\uD83C\uDDEC\uD83C\uDDE7\uD83C\uDDF7\uD83C\uDDFA\uD83C\uDDEF\uD83C\uDDF5")) // 🇬🇧🇷🇺🇯🇵
        assertEquals(setOf("ru"), parseSourceLanguages("\uD83C\uDDE8\uD83C\uDDE6\uD83C\uDDF7\uD83C\uDDFA")) // 🇨🇦🇷🇺
        assertEquals(setOf("en", "ru"), parseSourceLanguages("\uD83C\uDDFA\uD83C\uDDF8\uD83C\uDDF7\uD83C\uDDFA")) // 🇺🇸🇷🇺 (no SR across boundary)
        assertEquals(setOf("fr"), parseSourceLanguages("\uD83C\uDDEB\uD83C\uDDF7\uD83C\uDDFA")) // 🇫🇷 + odd indicator U ignored
        assertEquals(setOf("es"), parseSourceLanguages("\uD83C\uDDE6\uD83C\uDDF7\uD83C\uDDFA")) // odd run starts with AR -> es, leftover U ignored
    }

    @Test
    fun doubledSubtitleQualifiersRejectPrecedingLanguageInExplicitAudioLists() {
        assertEquals(emptySet<String>(), parseSourceLanguages("Audio: EN.Hard.HardSub"))
        assertEquals(emptySet<String>(), parseSourceLanguages("Audio: JA.Soft.SoftSub"))
        assertEquals(emptySet<String>(), parseSourceLanguages("Audio: \uD83C\uDDEF\uD83C\uDDF5.Hard.HardSub"))
    }

    @Test
    fun fullwidthDigitsPreserveWordBoundariesForSubtitlesAndAudioTags() {
        val rusSub2 = parseSourceLanguages("2160p RUS SUB\uFF12")
        assertEquals(emptySet<String>(), rusSub2)
        val ruFlag1080 = parseSourceLanguages("1080p \uD83C\uDDF7\uD83C\uDDFA")
        assertEquals(setOf("ru"), ruFlag1080)
        assertEquals(
            1,
            chooseSource(
                listOf(
                    SourceOption("s0", "4K", "HDR10", "E-AC-3 5.1", 12_000_000_000L, "Addon", languages = rusSub2),
                    SourceOption("s1", "1080p", "", "AAC 2.0", 4_000_000_000L, "Addon", languages = ruFlag1080),
                ),
                remembered = null, runtimeMs = 0L, originalLanguage = "ru",
            ),
        )

        val rus51 = parseSourceLanguages("1080p RUS\uFF15.\uFF11")
        assertEquals(setOf("ru"), rus51)
        assertEquals(
            1,
            chooseSource(
                listOf(
                    SourceOption("s0", "4K", "HDR10", "E-AC-3 5.1", 12_000_000_000L, "Addon", languages = emptySet()),
                    SourceOption("s1", "1080p", "", "AAC 2.0", 4_000_000_000L, "Addon", languages = rus51),
                ),
                remembered = null, runtimeMs = 0L, originalLanguage = "ru",
            ),
        )
    }
}
