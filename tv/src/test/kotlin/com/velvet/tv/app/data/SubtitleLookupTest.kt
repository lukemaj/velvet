package com.velvet.tv.app.data

import com.velvet.core.data.StreamRepository
import com.velvet.core.data.SubtitleRepository
import com.velvet.core.data.VelvetDataClient
import com.velvet.core.data.fake.FakeVelvetDataClient
import com.velvet.core.model.AddonStream
import com.velvet.core.model.ExternalSubtitle
import com.velvet.core.model.StreamSource
import com.velvet.core.model.SubtitleFormat
import com.velvet.core.stremio.AddonFanOutResult
import com.velvet.feature.api.mergeExternalSubtitles
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SubtitleLookupTest {

    @Test
    fun slowSubtitleAddonNeverDiscardsFastAddonsTracksInPlaybackLookup() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeVelvetDataClient()
        val fastSub = ExternalSubtitle(
            id = "fast-1",
            lang = "en",
            url = "https://fast.invalid/en.srt",
            addonId = "fast.addon",
            format = SubtitleFormat.SRT,
        )
        val slowSub = ExternalSubtitle(
            id = "slow-1",
            lang = "pl",
            url = "https://slow.invalid/pl.srt",
            addonId = "slow.addon",
            format = SubtitleFormat.SRT,
        )
        val client = object : VelvetDataClient by fake {
            override val subtitles: SubtitleRepository = object : SubtitleRepository by fake.subtitles {
                override fun observeSubtitles(
                    type: String,
                    id: String,
                    extra: Map<String, String>,
                    perAddonTimeoutMs: Long?,
                ): Flow<List<ExternalSubtitle>> = channelFlow {
                    launch {
                        delay(50L)
                        send(listOf(fastSub))
                    }
                    launch {
                        // Slower than RealData's 4 s subtitle wait budget.
                        delay(10_000L)
                        send(listOf(slowSub))
                    }
                }
            }
        }
        val real = RealData(client, backgroundScope, io = dispatcher, work = dispatcher)

        val item = real.data.titles.playback("movie:tt9000001", season = null, episode = null)
        assertNotNull(item)
        assertEquals("fast addon tracks arrive and survive slow addon timeout", listOf(fastSub), item!!.externalSubtitles)
    }

    @Test
    fun streamOwnSubtitlesMergeWithAddonLookupResults() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeVelvetDataClient()
        val streamSub = ExternalSubtitle(
            id = "inline-en",
            lang = "en",
            url = "https://stream.invalid/inline.vtt",
            format = SubtitleFormat.WEBVTT,
        )
        val addonSub = ExternalSubtitle(
            id = "addon-pl",
            lang = "pl",
            url = "https://subs.invalid/pl.srt",
            addonId = "opensubs",
            format = SubtitleFormat.SRT,
        )
        val client = object : VelvetDataClient by fake {
            override val streams: StreamRepository = object : StreamRepository by fake.streams {
                override fun observeStreams(type: String, id: String) = super.observeStreams(type, id)
                override suspend fun getStreams(type: String, id: String): AddonFanOutResult<AddonStream> =
                    AddonFanOutResult(
                        items = listOf(
                            AddonStream(
                                addonId = "stream.addon",
                                addonName = "StreamAddon",
                                name = "1080p",
                                source = StreamSource.DirectHttp(url = "https://stream.invalid/movie.mkv"),
                                subtitles = listOf(streamSub),
                            ),
                        ),
                    )
            }
            override val subtitles: SubtitleRepository = object : SubtitleRepository by fake.subtitles {
                override fun observeSubtitles(
                    type: String,
                    id: String,
                    extra: Map<String, String>,
                    perAddonTimeoutMs: Long?,
                ): Flow<List<ExternalSubtitle>> = channelFlow {
                    send(listOf(addonSub))
                }
            }
        }
        val real = RealData(client, backgroundScope, io = dispatcher, work = dispatcher)

        val item = real.data.titles.playback("movie:tt9000001", season = null, episode = null)
        assertNotNull(item)
        val source = item!!.sources.single()
        val merged = mergeExternalSubtitles(source.externalSubtitles, item.externalSubtitles)
        assertEquals(listOf("inline-en", "addon-pl"), merged.map { it.id })
        assertEquals("stream.addon", merged[0].addonId)
        assertEquals("opensubs", merged[1].addonId)
    }
}
