package com.velvet.tv.app.data

import com.velvet.core.data.*
import com.velvet.core.data.fake.FakeVelvetDataClient
import com.velvet.core.model.*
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
                override fun observeAccountState() = MutableStateFlow(Fixture.signedInAs("user-a"))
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

        RealData(client, backgroundScope, io = dispatcher, work = dispatcher)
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
                override fun observeHomeCatalogs(): Flow<List<CatalogRef>> = flowOf(refs)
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
}
