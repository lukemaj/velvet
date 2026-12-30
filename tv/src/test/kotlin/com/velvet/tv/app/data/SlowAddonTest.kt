package com.velvet.tv.app.data

import com.velvet.core.data.MetaRepository
import com.velvet.core.data.MetaUpdate
import com.velvet.core.data.StreamRepository
import com.velvet.core.data.SubtitleRepository
import com.velvet.core.data.VelvetDataClient
import com.velvet.core.model.AddonStream
import com.velvet.core.model.ExternalSubtitle
import com.velvet.core.model.LibraryItemState
import com.velvet.core.model.MetaItem
import com.velvet.core.model.StreamSource
import com.velvet.core.model.StremioLibraryItem
import com.velvet.core.model.SubtitleFormat
import com.velvet.core.model.VideoEpisode
import com.velvet.core.stremio.AddonFanOutResult
import com.velvet.core.stremio.AddonStreamBatch
import com.velvet.feature.api.PlaybackMoment
import com.velvet.feature.api.PlaybackReport
import com.velvet.feature.api.Section
import com.velvet.feature.api.SourceOption
import com.velvet.feature.api.pick
import com.velvet.feature.details.DetailsNavigator
import com.velvet.feature.details.DetailsState
import com.velvet.ui.KeyTarget
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** What the screens get while one addon answers and another, unreachable one stays silent until it times out. */
@OptIn(ExperimentalCoroutinesApi::class)
class SlowAddonTest {
    private val film = "movie:tt9000001"
    private val near = stream("near")
    private val far = stream("far")
    private val subtitle = ExternalSubtitle(id = "s", lang = "en", url = "https://subs.invalid/en.srt", addonId = "subs", format = SubtitleFormat.SRT)

    private var streamLookups = 0
    private var streams: () -> Flow<AddonStreamBatch> = { nearThenFar() }
    private var subtitles: Flow<List<ExternalSubtitle>> = flow { emit(listOf(subtitle)) }

    private fun stream(name: String) =
        AddonStream(addonId = name, addonName = name, name = "1080p", source = StreamSource.DirectHttp("https://$name.invalid/film.mkv"))

    private fun batch(complete: Boolean, vararg found: AddonStream) = AddonStreamBatch(AddonFanOutResult(found.toList()), complete)

    /** One addon answers after 100 ms, the other only just before it times out. */
    private fun nearThenFar() = flow {
        delay(100L); emit(batch(false, near))
        delay(7_900L); emit(batch(true, far, near))
    }

    private fun TestScope.realData(): RealData {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fixture = adapter(backgroundScope, dispatcher)
        val client = object : VelvetDataClient by fixture.client {
            override val streams = object : StreamRepository by fixture.client.streams {
                override fun observeStreams(type: String, id: String) = this@SlowAddonTest.streams().also { streamLookups++ }
            }
            override val subtitles = object : SubtitleRepository by fixture.client.subtitles {
                override fun observeSubtitles(type: String, id: String, extra: Map<String, String>, perAddonTimeoutMs: Long?) = this@SlowAddonTest.subtitles
            }
        }
        return RealData(client, backgroundScope, io = dispatcher, work = dispatcher).also { runCurrent() }
    }

    private fun names(sources: List<SourceOption>) = sources.map { it.addonName }

    @Test
    fun playbackStartsShortlyAfterTheFirstSourcesInsteadOfWaitingForTheSilentAddon() = runTest {
        val titles = realData().data.titles
        val item = titles.playback(film, null, null)!!
        assertEquals(listOf("near"), names(item.sources))
        assertEquals("100 ms to the first answer, then 600 ms of grace", 700L, currentTime)
        assertEquals(listOf(subtitle), item.externalSubtitles)
    }

    @Test
    fun detailsAndPlaybackShareOneLookupAndOnlyTheCompleteAnswerIsKept() = runTest {
        val titles = realData().data.titles
        val details = async { titles.observeSources(film, null, null).toList() }
        advanceTimeBy(2_000L)

        assertEquals(listOf("near"), names(titles.playback(film, null, null)!!.sources))
        assertEquals("the grace ran out while Details was open", 2_000L, currentTime)
        assertEquals(listOf(listOf("near") to false, listOf("far", "near") to true), details.await().map { names(it.sources) to it.complete })

        assertEquals(listOf("far", "near"), names(titles.playback(film, null, null)!!.sources))
        assertEquals("a complete answer needs no second lookup and no wait", 8_000L, currentTime)
        assertEquals(1, streamLookups)
    }

    @Test
    fun aPickedSourceStartsAsSoonAsItIsKnown() = runTest {
        val data = realData().data
        val found = data.titles.observeSources(film, null, null).first()
        data.sourcePicks.remember(film, found.sources.single().pick)
        assertEquals(listOf("near"), names(data.titles.playback(film, null, null)!!.sources))
        assertEquals(100L, currentTime)
    }

    @Test
    fun aLookupThatBreaksOffEndsWithWhatItFoundAndIsNotKept() = runTest {
        streams = { flow { emit(batch(false, near)); throw java.io.IOException("broken") } }
        val titles = realData().data.titles
        assertEquals(listOf("near"), names(titles.sources(film, null, null)))
        streams = { flow { emit(batch(true, far, near)) } }
        assertEquals(listOf("far", "near"), names(titles.sources(film, null, null)))
    }

    @Test
    fun invalidatedSourcesAreNotBroughtBackByALookupStillInFlight() = runTest {
        val titles = realData().data.titles
        val old = async { titles.sources(film, null, null) }
        advanceTimeBy(1_000L)
        titles.invalidateSources(film, null, null)
        old.await()
        titles.sources(film, null, null)
        assertEquals(2, streamLookups)
    }

    @Test
    fun aDeadSubtitleAddonHoldsPlaybackOnlyBriefly() = runTest {
        streams = { flow { emit(batch(true, near)) } }
        subtitles = flow { emit(listOf(subtitle)); awaitCancellation() }
        val item = realData().data.titles.playback(film, null, null)!!
        assertEquals("what did arrive is kept", listOf(subtitle), item.externalSubtitles)
        assertEquals(500L, currentTime)
    }

    @Test
    fun everyoneWhoNeedsATitleMeanwhileSharesOneLookupAndItsRefreshWins() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fixture = adapter(backgroundScope, dispatcher)
        val updates = kotlinx.coroutines.flow.MutableSharedFlow<MetaUpdate>()
        val answer = CompletableDeferred<Unit>()
        var asked = 0
        val client = object : VelvetDataClient by fixture.client {
            override val meta = object : MetaRepository by fixture.client.meta {
                override suspend fun getMeta(type: String, id: String, forceRefresh: Boolean): MetaItem {
                    asked++
                    answer.await()
                    return MetaItem(id = id, type = type, name = "Stale")
                }
                override fun observeMetaUpdates() = updates
            }
        }
        val titles = RealData(client, backgroundScope, io = dispatcher, work = dispatcher).also { runCurrent() }.data.titles

        val details = async { titles.details(film) }
        val cast = async { titles.cast(film, null, null) }
        val play = async { titles.playback(film, null, null) }
        runCurrent()
        assertEquals(1, asked)

        // The background refresh can finish before the stale copy it replaces has been handed over.
        updates.emit(MetaUpdate("user-a", MetaItem(id = "tt9000001", type = "movie", name = "Fresh"), authoritativeRefresh = true))
        runCurrent()
        answer.complete(Unit)
        assertEquals("Fresh", details.await()?.title?.name)
        assertEquals("Fresh", play.await()?.title?.name)
        cast.await()
        assertEquals(1, asked)
    }

    @Test
    fun theOpenDetailsScreenTakesOverThePreferredAddonsEpisodesAndAsksForTheirSources() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fixture = adapter(backgroundScope, dispatcher)
        val updates = kotlinx.coroutines.flow.MutableSharedFlow<MetaUpdate>()
        val askedFor = mutableListOf<String>()
        val client = object : VelvetDataClient by fixture.client {
            override val meta = object : MetaRepository by fixture.client.meta {
                override suspend fun getMeta(type: String, id: String, forceRefresh: Boolean) = MetaItem(id = id, type = type, name = "Fast")
                override fun observeMetaUpdates() = updates
            }
            override val streams = object : StreamRepository by fixture.client.streams {
                override fun observeStreams(type: String, id: String) = flow { askedFor += id; emit(batch(true, near)) }
            }
        }
        val data = RealData(client, backgroundScope, io = dispatcher, work = dispatcher).also { runCurrent() }.data
        val nav = object : DetailsNavigator {
            override fun openDetails(titleId: String) = Unit
            override fun play(titleId: String, season: Int?, episode: Int?, selectedSource: SourceOption?, sourceChosen: Boolean, previousSources: List<SourceOption>) = Unit
            override fun close(screen: KeyTarget) = Unit
            override fun message(text: String) = Unit
        }
        val screen = DetailsState("series:tt9000002", data, nav, backgroundScope)
        runCurrent()
        assertEquals("Fast", screen.details?.title?.name)
        assertEquals(emptyList<Int>(), screen.details?.seasons)
        assertEquals(listOf("tt9000002"), askedFor)

        val preferred = MetaItem(
            id = "tt9000002", type = "series", name = "Preferred",
            videos = listOf(VideoEpisode(id = "kitsu:900:1", title = "Pilot", season = 1, episode = 1)),
        )
        updates.emit(MetaUpdate("user-a", preferred, authoritativeRefresh = true))
        runCurrent()
        assertEquals("Preferred", screen.details?.title?.name)
        assertEquals(listOf("Pilot"), screen.episodes.map { it.name })
        assertEquals(1 to 1, screen.current)
        assertEquals(listOf("tt9000002", "kitsu:900:1"), askedFor)
        assertEquals(listOf("near"), names(screen.sources))
    }

    private val show = "series:tt1234567"

    private fun showMeta(name: String, vararg videos: VideoEpisode) = MetaItem(id = "tt1234567", type = "series", name = name, videos = videos.toList())

    private fun Fixture.askedForStreams(): Pair<VelvetDataClient, MutableList<String>> {
        val askedFor = mutableListOf<String>()
        return object : VelvetDataClient by client {
            override val streams = object : StreamRepository by client.streams {
                override fun observeStreams(type: String, id: String) = flow { askedFor += id; emit(batch(true, near)) }
            }
        } to askedFor
    }

    @Test
    fun aPreferredAddonThatListsNoEpisodesLeavesTheFastAddonsPlayable() = runTest {
        for (whileLoading in listOf(false, true)) {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val fixture = adapter(backgroundScope, dispatcher)
            val gate = CompletableDeferred<Unit>()
            val (streaming, askedFor) = fixture.askedForStreams()
            val client = object : VelvetDataClient by streaming {
                override val meta = object : MetaRepository by fixture.client.meta {
                    override suspend fun getMeta(type: String, id: String, forceRefresh: Boolean): MetaItem {
                        gate.await()
                        return showMeta("Fast", VideoEpisode(id = "kitsu:900:2", title = "Second", season = 1, episode = 2))
                    }
                }
            }
            val titles = RealData(client, backgroundScope, io = dispatcher, work = dispatcher).also { runCurrent() }.data.titles
            val details = async { titles.details(show) }
            runCurrent()
            suspend fun preferredAnswers() {
                fixture.metaUpdates.emit(MetaUpdate("user-a", showMeta("Preferred"), authoritativeRefresh = true))
                runCurrent()
            }
            if (whileLoading) preferredAnswers()
            gate.complete(Unit)
            details.await()
            if (!whileLoading) preferredAnswers()

            assertEquals("Preferred", titles.details(show)?.title?.name)
            assertEquals(listOf("Second"), titles.episodes(show, 1).map { it.name })
            assertEquals("kitsu:900:2", titles.playback(show, 1, 2)?.videoId)
            assertEquals(listOf("kitsu:900:2"), askedFor)
        }
    }

    @Test
    fun aPlayIsSavedUnderTheVideoItStreams() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fixture = adapter(backgroundScope, dispatcher)
        val saved = StremioLibraryItem(
            id = "tt1234567", name = "Show", type = "series", mtimeEpochMs = 1L,
            state = LibraryItemState(timeOffsetMs = 600_000L, durationMs = 3_000_000L, videoId = "tt1234567:01:02"),
        )
        fixture.library.continuing.value = listOf(saved)
        fixture.metaTransform = { showMeta("Fast") }
        val (client, askedFor) = fixture.askedForStreams()
        val data = RealData(client, backgroundScope, io = dispatcher, work = dispatcher).also { runCurrent() }.data
        val home = launch { data.home.rows(Section.Home).collect { } }
        runCurrent()

        val item = data.titles.playback(show, 1, 2)!!
        assertEquals("tt1234567:01:02", item.videoId)
        assertEquals(listOf("tt1234567:01:02"), askedFor)
        fun play(videoId: String?) = listOf(PlaybackMoment.Started, PlaybackMoment.Stopped).forEach {
            data.playback.report(PlaybackReport(show, 1, 2, it, 600_000L, 3_000_000L, videoId = videoId))
        }
        play(videoId = null)
        runCurrent()
        assertEquals(listOf("tt1234567:01:02"), fixture.library.opensAskedFor)

        // The preferred addon names the episode while it already plays under the library's id.
        fixture.metaUpdates.emit(MetaUpdate("user-a", showMeta("Preferred", VideoEpisode(id = "tt1234567:1:2", season = 1, episode = 2)), authoritativeRefresh = true))
        runCurrent()
        play(videoId = item.videoId)
        runCurrent()
        assertEquals(listOf("tt1234567:01:02", "tt1234567:01:02"), fixture.library.opensAskedFor)
        home.cancel()
    }
}
