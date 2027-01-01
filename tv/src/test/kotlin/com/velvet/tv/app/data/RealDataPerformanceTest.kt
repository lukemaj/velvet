package com.velvet.tv.app.data

import com.velvet.core.data.*
import com.velvet.core.data.fake.FakeVelvetDataClient
import com.velvet.core.model.*
import com.velvet.core.stremio.AddonFanOutResult
import com.velvet.feature.api.HomeRow
import com.velvet.feature.api.Section
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RealDataPerformanceTest {

    @Test
    fun coldStartSyncRunsServerAddonsLibraryAndWatchlistConcurrently() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeVelvetDataClient()
        val serverStarted = CompletableDeferred<Unit>()
        val addonsStarted = CompletableDeferred<Unit>()
        val libraryStarted = CompletableDeferred<Unit>()
        val watchlistStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var flushStarted = false

        val client = object : VelvetDataClient by fake {
            override val account: AccountRepository = object : AccountRepository by fake.account {
                override fun observeAccountState() = MutableStateFlow(Fixture.signedInAs("user-a").copy(traktConnected = true))
                override suspend fun getRemoteServerConfig(): RemoteServerConfig? {
                    serverStarted.complete(Unit); release.await(); return fake.account.getRemoteServerConfig()
                }
                override suspend fun refreshAddons(): List<AddonDescriptor> {
                    addonsStarted.complete(Unit); release.await(); return fake.account.refreshAddons()
                }
                override suspend fun flushOfflineQueue(): OfflineQueueFlushResult {
                    flushStarted = true; return fake.account.flushOfflineQueue()
                }
            }
            override val library: LibraryRepository = object : LibraryRepository by fake.library {
                override suspend fun syncWithRemote(): LibrarySyncOutcome {
                    libraryStarted.complete(Unit); release.await(); return LibrarySyncOutcome(0)
                }
            }
            override val watchlist: WatchlistRepository = object : WatchlistRepository by fake.watchlist {
                override suspend fun syncWatchlistAndLists(forceRefresh: Boolean): WatchlistSyncOutcome {
                    watchlistStarted.complete(Unit); release.await(); return WatchlistSyncOutcome(0, 0)
                }
            }
        }

        RealData(client, backgroundScope, io = dispatcher, work = dispatcher, elapsedRealtimeMs = { testScheduler.currentTime })
        runCurrent()

        assertTrue("getRemoteServerConfig started concurrently", serverStarted.isCompleted)
        assertTrue("refreshAddons started concurrently", addonsStarted.isCompleted)
        assertTrue("syncWithRemote started concurrently", libraryStarted.isCompleted)
        assertTrue("syncWatchlistAndLists started concurrently", watchlistStarted.isCompleted)
        assertEquals("flushOfflineQueue waits for concurrent sync phase", false, flushStarted)

        release.complete(Unit)
        runCurrent()
        assertEquals(true, flushStarted)
    }

    @Test
    fun catalogRowsEmitsFirstRowImmediatelyAndCoalescesSubsequentBurst() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeVelvetDataClient()
        val refs = (0 until 5).map { i -> CatalogRef("addon", "Addon", "https://addon.example/manifest.json", "movie", "cat-$i", "Catalog $i") }
        val gates = List(5) { CompletableDeferred<Unit>() }

        val client = object : VelvetDataClient by fake {
            override val account: AccountRepository = object : AccountRepository by fake.account {
                override fun observeAccountState() = MutableStateFlow(Fixture.signedInAs("user-a"))
            }
            override val catalogs: CatalogRepository = object : CatalogRepository by fake.catalogs {
                override fun observeCatalogs(): Flow<List<CatalogRef>> = flowOf(refs)
                override suspend fun loadCatalogPage(ref: CatalogRef, extra: Map<String, String>, forceRefresh: Boolean): CatalogPage {
                    val i = ref.catalogId.substringAfter("cat-").toInt()
                    gates[i].await()
                    return CatalogPage(ref, listOf(MetaPreview("tt000000$i", "movie", "Film $i")))
                }
            }
        }

        val real = RealData(client, backgroundScope, io = dispatcher, work = dispatcher, catalogCoalesceMs = 40L)
        val emissions = mutableListOf<List<String>>()
        val collector = backgroundScope.launch(dispatcher) {
            real.data.home.rows(Section.Movies).collect { rows ->
                val ids = rows.filterIsInstance<HomeRow.Posters>().map { it.id }
                if (ids.isNotEmpty()) emissions += ids
            }
        }
        runCurrent()

        // First row arrives and emits immediately without waiting for the coalesce window.
        gates[0].complete(Unit)
        runCurrent()
        assertEquals(1, emissions.size)
        assertEquals(listOf("addon|movie|cat-0"), emissions.last())

        // Remaining 4 rows arrive in a tight burst within 10ms and coalesce into one emission.
        gates[1].complete(Unit)
        advanceTimeBy(5)
        gates[2].complete(Unit)
        advanceTimeBy(5)
        gates[3].complete(Unit)
        advanceTimeBy(5)
        gates[4].complete(Unit)
        runCurrent()

        assertEquals("burst of 4 rows coalesced into a single follow-up emission", 2, emissions.size)
        assertEquals(refs.map { "addon|movie|${it.catalogId}" }, emissions.last())
        collector.cancel()
    }

    @Test
    fun detailsLoadsMetaAndLibraryInParallelAndMovieSourcesSkipMeta() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeVelvetDataClient()
        val metaStarted = CompletableDeferred<Unit>()
        val libStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var metaCalls = 0

        val client = object : VelvetDataClient by fake {
            override val account: AccountRepository = object : AccountRepository by fake.account {
                override fun observeAccountState() = MutableStateFlow(Fixture.signedInAs("user-a"))
            }
            override val meta: MetaRepository = object : MetaRepository by fake.meta {
                override suspend fun getMeta(type: String, id: String, forceRefresh: Boolean): MetaItem {
                    metaCalls++
                    metaStarted.complete(Unit)
                    release.await()
                    return MetaItem(id = id, type = type, name = "Fixture Film")
                }
            }
            override val library: LibraryRepository = object : LibraryRepository by fake.library {
                override fun observeItem(id: String): Flow<StremioLibraryItem?> = flow {
                    libStarted.complete(Unit)
                    release.await()
                    emit(null)
                }
            }
        }

        val real = RealData(client, backgroundScope, io = dispatcher, work = dispatcher)
        runCurrent()

        // Movie sources() must not call meta() at all.
        val movieSources = real.data.titles.sources("movie:tt0000001", null, null)
        assertTrue(movieSources.isNotEmpty())
        assertEquals("movie sources skipped meta()", 0, metaCalls)

        // details() starts meta() and libraryItem() concurrently.
        val detailsDeferred = async(dispatcher) { real.data.titles.details("movie:tt0000001") }
        runCurrent()
        assertTrue("meta started before library resolved", metaStarted.isCompleted)
        assertTrue("library observeItem started before meta resolved", libStarted.isCompleted)
        release.complete(Unit)
        assertTrue(detailsDeferred.await() != null)
    }

    @Test
    fun playbackReadsResumePointDeliveredWhileSourcesAreLoading() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeVelvetDataClient()
        val itemFlow = MutableStateFlow<StremioLibraryItem?>(null)
        val streamsStarted = CompletableDeferred<Unit>()
        val releaseStreams = CompletableDeferred<Unit>()
        val resumeMs = 20 * 60_000L

        val client = object : VelvetDataClient by fake {
            override val account: AccountRepository = object : AccountRepository by fake.account {
                override fun observeAccountState() = MutableStateFlow(Fixture.signedInAs("user-a"))
            }
            override val meta: MetaRepository = object : MetaRepository by fake.meta {
                override suspend fun getMeta(type: String, id: String, forceRefresh: Boolean) =
                    MetaItem(id = id, type = type, name = "Fixture Film")
            }
            override val library: LibraryRepository = object : LibraryRepository by fake.library {
                override fun observeItem(id: String): Flow<StremioLibraryItem?> = itemFlow
            }
            override val streams: StreamRepository = object : StreamRepository by fake.streams {
                override fun observeStreams(type: String, id: String) = super.observeStreams(type, id)
                override suspend fun getStreams(type: String, id: String): AddonFanOutResult<AddonStream> {
                    streamsStarted.complete(Unit)
                    releaseStreams.await()
                    return fake.streams.getStreams(type, id)
                }
            }
        }

        val real = RealData(client, backgroundScope, io = dispatcher, work = dispatcher)
        runCurrent()

        val playbackJob = async(dispatcher) { real.data.titles.playback("movie:tt0000001", null, null) }
        runCurrent()
        assertTrue("streams lookup is in flight", streamsStarted.isCompleted)

        // Sync delivers a 20-minute resume point while sources are still loading.
        itemFlow.value = StremioLibraryItem(
            id = "tt0000001",
            type = "movie",
            name = "Fixture Film",
            state = LibraryItemState(timeOffsetMs = resumeMs, durationMs = 7_200_000L, videoId = "tt0000001"),
            mtimeEpochMs = 1_000L,
        )
        releaseStreams.complete(Unit)
        runCurrent()

        val item = playbackJob.await()
        assertEquals("playback picks up resume delivered during source loading", resumeMs, item?.startPositionMs)
    }

    @Test
    fun invalidateSourcesClearsNonstandardResumeEpisodeCacheWithoutMeta() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeVelvetDataClient()
        var streamCalls = 0
        // Recognized resume episode ID (season=1, episode=2) whose wire videoId differs from the fallback "tt1234567:1:2".
        val nonstandardVideoId = "tt1234567:01:02"
        val continuing = MutableStateFlow(
            listOf(
                StremioLibraryItem(
                    id = "tt1234567",
                    type = "series",
                    name = "Series Fixture",
                    state = LibraryItemState(timeOffsetMs = 60_000L, durationMs = 2_400_000L, videoId = nonstandardVideoId),
                    mtimeEpochMs = 1_000L,
                ),
            ),
        )

        val client = object : VelvetDataClient by fake {
            override val account: AccountRepository = object : AccountRepository by fake.account {
                override fun observeAccountState() = MutableStateFlow(Fixture.signedInAs("user-a"))
            }
            override val meta: MetaRepository = object : MetaRepository by fake.meta {
                override suspend fun getMeta(type: String, id: String, forceRefresh: Boolean): MetaItem? = null
            }
            override val library: LibraryRepository = object : LibraryRepository by fake.library {
                override fun observeContinueWatching(): Flow<List<StremioLibraryItem>> = continuing
            }
            override val streams: StreamRepository = object : StreamRepository by fake.streams {
                override fun observeStreams(type: String, id: String) = super.observeStreams(type, id)
                override suspend fun getStreams(type: String, id: String): AddonFanOutResult<AddonStream> {
                    assertEquals(nonstandardVideoId, id)
                    streamCalls++
                    return AddonFanOutResult(
                        listOf(
                            AddonStream(
                                addonId = "addon", addonName = "Addon", name = "1080p",
                                description = "1080p", source = StreamSource.DirectHttp("https://cdn.invalid/$streamCalls.mkv"),
                            ),
                        ),
                    )
                }
            }
        }

        val real = RealData(client, backgroundScope, io = dispatcher, work = dispatcher)
        val cwCollector = backgroundScope.launch(dispatcher) { real.data.home.rows(Section.Home).collect {} }
        runCurrent()
        assertEquals(1 to 2, real.data.titles.cachedResumeEpisode("series:tt1234567"))

        // With metadata missing, sources() resolves via resumeVideoIds ("tt1234567:01:02") and caches under that key.
        real.data.titles.sources("series:tt1234567", 1, 2)
        assertEquals(1, streamCalls)
        real.data.titles.sources("series:tt1234567", 1, 2)
        assertEquals(1, streamCalls)

        // Direct invalidation without metadata must clear the nonstandard resume videoId entry, not only "tt1234567:1:2".
        real.data.titles.invalidateSources("series:tt1234567", 1, 2)
        real.data.titles.sources("series:tt1234567", 1, 2)
        assertEquals("invalidation without metadata refetches nonstandard resume episode ID", 2, streamCalls)
        cwCollector.cancel()
    }

    @Test
    fun seenAllBumpsOriginalLanguageVersionAtMostOncePerCatalogRow() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeVelvetDataClient()
        val langRef = CatalogRef("addon", "Addon", "https://addon.example/manifest.json", "movie", "lang-row", "With Languages")
        val plainRef = CatalogRef("addon", "Addon", "https://addon.example/manifest.json", "movie", "plain-row", "No Languages")
        val langGate = CompletableDeferred<Unit>()
        val plainGate = CompletableDeferred<Unit>()

        val client = object : VelvetDataClient by fake {
            override val account: AccountRepository = object : AccountRepository by fake.account {
                override fun observeAccountState() = MutableStateFlow(Fixture.signedInAs("user-a"))
            }
            override val catalogs: CatalogRepository = object : CatalogRepository by fake.catalogs {
                override fun observeCatalogs(): Flow<List<CatalogRef>> = flowOf(listOf(langRef, plainRef))
                override suspend fun loadCatalogPage(ref: CatalogRef, extra: Map<String, String>, forceRefresh: Boolean): CatalogPage {
                    return if (ref.catalogId == "lang-row") {
                        langGate.await()
                        CatalogPage(ref, (1..25).map { i -> MetaPreview("tt10000%02d".format(i), "movie", "Film $i", originalLanguage = "ja") })
                    } else {
                        plainGate.await()
                        CatalogPage(ref, (1..10).map { i -> MetaPreview("tt20000%02d".format(i), "movie", "Plain $i") })
                    }
                }
            }
        }

        val real = RealData(client, backgroundScope, io = dispatcher, work = dispatcher, catalogCoalesceMs = 0L)
        val collector = backgroundScope.launch(dispatcher) { real.data.home.rows(Section.Movies).collect {} }
        runCurrent()

        val versionBefore = real.titleVersionForTesting.value
        langGate.complete(Unit)
        runCurrent()
        val versionAfterLangRow = real.titleVersionForTesting.value
        assertEquals("25-item row with language metadata increments titleVersion once", versionBefore + 1, versionAfterLangRow)
        assertEquals("ja", real.data.titles.cachedOriginalLanguage("movie:tt1000001"))
        assertEquals("ja", real.data.titles.cachedOriginalLanguage("movie:tt1000025"))

        plainGate.complete(Unit)
        runCurrent()
        assertEquals("row without language metadata does not increment titleVersion", versionAfterLangRow, real.titleVersionForTesting.value)
        collector.cancel()
    }

    @Test
    fun realDataCachesEvictLeastRecentlyUsedEntriesAtBounds() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeVelvetDataClient()
        val metaCalls = HashMap<String, Int>()
        val streamCalls = HashMap<String, Int>()
        val refA = CatalogRef("addon", "Addon", "https://addon.example/manifest.json", "movie", "batch-a", "Batch A")
        val refB = CatalogRef("addon", "Addon", "https://addon.example/manifest.json", "movie", "batch-b", "Batch B")
        val gateB = CompletableDeferred<Unit>()

        val client = object : VelvetDataClient by fake {
            override val account: AccountRepository = object : AccountRepository by fake.account {
                override fun observeAccountState() = MutableStateFlow(Fixture.signedInAs("user-a"))
            }
            override val catalogs: CatalogRepository = object : CatalogRepository by fake.catalogs {
                override fun observeCatalogs(): Flow<List<CatalogRef>> = flowOf(listOf(refA, refB))
                override suspend fun loadCatalogPage(ref: CatalogRef, extra: Map<String, String>, forceRefresh: Boolean): CatalogPage {
                    return if (ref.catalogId == "batch-a") {
                        CatalogPage(ref, (1..512).map { i -> MetaPreview("tt3%06d".format(i), "movie", "Preview $i", originalLanguage = "fr") })
                    } else {
                        gateB.await()
                        CatalogPage(ref, listOf(MetaPreview("tt3000513", "movie", "Preview 513", originalLanguage = "fr")))
                    }
                }
            }
            override val meta: MetaRepository = object : MetaRepository by fake.meta {
                override suspend fun getMeta(type: String, id: String, forceRefresh: Boolean): MetaItem {
                    metaCalls[id] = (metaCalls[id] ?: 0) + 1
                    return MetaItem(id = id, type = type, name = "Meta $id")
                }
            }
            override val streams: StreamRepository = object : StreamRepository by fake.streams {
                override fun observeStreams(type: String, id: String) = super.observeStreams(type, id)
                override suspend fun getStreams(type: String, id: String): AddonFanOutResult<AddonStream> {
                    streamCalls[id] = (streamCalls[id] ?: 0) + 1
                    return AddonFanOutResult(
                        listOf(
                            AddonStream(
                                addonId = "addon", addonName = "Addon", name = "1080p",
                                description = "1080p", source = StreamSource.DirectHttp("https://cdn.invalid/$id.mkv"),
                            ),
                        ),
                    )
                }
            }
        }

        val real = RealData(client, backgroundScope, io = dispatcher, work = dispatcher, catalogCoalesceMs = 0L)
        runCurrent()

        // 1. metas LRU bound (128): touch tt4000001 before inserting 129th entry so tt4000002 is evicted.
        for (i in 1..128) real.data.titles.details("movie:tt4%06d".format(i))
        real.data.titles.details("movie:tt4000001") // cache hit -> MRU
        assertEquals(1, metaCalls["tt4000001"])
        real.data.titles.details("movie:tt4000129") // evicts LRU tt4000002
        real.data.titles.details("movie:tt4000001")
        real.data.titles.details("movie:tt4000002")
        assertEquals("MRU meta stays cached", 1, metaCalls["tt4000001"])
        assertEquals("LRU meta evicted and refetched", 2, metaCalls["tt4000002"])

        // 2. sourceCache LRU bound (64): touch tt5000001 before inserting 65th entry so tt5000002 is evicted.
        for (i in 1..64) real.data.titles.sources("movie:tt5%06d".format(i), null, null)
        real.data.titles.sources("movie:tt5000001", null, null) // cache hit -> MRU
        assertEquals(1, streamCalls["tt5000001"])
        real.data.titles.sources("movie:tt5000065", null, null) // evicts LRU tt5000002
        real.data.titles.sources("movie:tt5000001", null, null)
        real.data.titles.sources("movie:tt5000002", null, null)
        assertEquals("MRU sources stay cached", 1, streamCalls["tt5000001"])
        assertEquals("LRU sources evicted and refetched", 2, streamCalls["tt5000002"])

        // 3. previews LRU bound (512): load 512 previews, touch tt3000001, then insert 513th so tt3000002 is evicted.
        val collector = backgroundScope.launch(dispatcher) { real.data.home.rows(Section.Movies).collect {} }
        runCurrent()
        assertEquals("fr", real.data.titles.cachedOriginalLanguage("movie:tt3000001")) // touch -> MRU
        gateB.complete(Unit)
        runCurrent()
        assertEquals("MRU preview stays cached", "fr", real.data.titles.cachedOriginalLanguage("movie:tt3000001"))
        assertEquals("513th preview cached", "fr", real.data.titles.cachedOriginalLanguage("movie:tt3000513"))
        assertEquals("LRU preview evicted", null, real.data.titles.cachedOriginalLanguage("movie:tt3000002"))
        collector.cancel()
    }
}
