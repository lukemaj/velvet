package com.velvet.tv.app.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.velvet.core.data.AccountRepository
import com.velvet.core.data.VelvetDataClient
import com.velvet.core.data.fake.FakeVelvetDataClient
import com.velvet.core.data.fake.RealCatalogs
import com.velvet.core.data.observeHomeCatalogs
import com.velvet.feature.api.HomeRow
import com.velvet.feature.api.Section
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Library's chosen catalogs over the app's own catalog client: its manifest parser, HTTP calls and expiring cache. */
@RunWith(RobolectricTestRunner::class)
class LibraryCatalogsRealClientTest {
    private val manifest = """{"id":"shelf","version":"1.0.0","name":"Shelf","types":["movie","series"],"resources":["catalog"],"catalogs":[
        {"type":"movie","id":"films","name":"Films"},
        {"type":"movie","id":"find","name":"Find","extra":[{"name":"search","isRequired":true}]},
        {"type":"series","id":"last-videos","name":"New Episodes","extra":[{"name":"lastVideosIds","isRequired":true}]},
        {"type":"series","id":"calendar-videos","name":"Calendar"},
        {"type":"movie","id":"by-genre","name":"By Genre","extra":[{"name":"genre","isRequired":true,"options":["Drama","Comedy"]},{"name":"skip"}]},
        {"type":"channel","id":"channels","name":"Channels"}]}"""
    private val server = MockWebServer()
    private val clock = AtomicLong(1_760_000_000_000L)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val asked = CopyOnWriteArrayList<String>()
    @Volatile private var filmsFail = false
    private lateinit var catalogs: RealCatalogs
    private lateinit var real: RealData

    @Before
    fun setUp() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path == "/manifest.json") return MockResponse().setBody(manifest)
                asked += path
                fun metas(vararg ids: String) =
                    MockResponse().setBody(ids.joinToString(",", """{"metas":[""", "]}") { """{"id":"$it","type":"movie","name":"Film"}""" })
                return when {
                    "/films" in path && filmsFail -> MockResponse().setResponseCode(503)
                    path == "/catalog/movie/films.json" -> metas("tt0000001", "tt0000002")
                    path == "/catalog/movie/by-genre/genre=Drama.json" -> metas("tt0000011", "tt0000012")
                    path == "/catalog/movie/by-genre/genre=Comedy.json" -> metas("tt0000012", "tt0000013")
                    else -> metas()
                }
            }
        }
        server.start()
        catalogs = RealCatalogs.of(ApplicationProvider.getApplicationContext<Context>(), listOf(server.url("/manifest.json").toString())) { clock.get() }
        val fake = FakeVelvetDataClient()
        real = RealData(
            object : VelvetDataClient by fake {
                override val account = object : AccountRepository by fake.account {
                    override fun observeAccountState() = MutableStateFlow(Fixture.signedInAs("user-a"))
                }
                override val catalogs = this@LibraryCatalogsRealClientTest.catalogs.repository
            },
            scope,
        )
    }

    @After
    fun tearDown() {
        scope.cancel()
        catalogs.close()
        server.shutdown()
    }

    private suspend fun listed() = withTimeout(10_000) { real.data.libraryCatalogs.catalogs.first { it.isNotEmpty() } }
    private suspend fun choose(name: String) = real.data.libraryCatalogs.setChosen(listed().single { it.heading.startsWith(name) }.key, true)
    private fun List<HomeRow>.grid(heading: String) = filterIsInstance<HomeRow.Grid>().firstOrNull { it.heading == heading }?.items?.map { it.id }

    @Test
    fun settingsListsEveryDeclaredMovieAndSeriesCatalogAndMarksThoseLibraryCannotBrowse() = runBlocking {
        assertEquals(
            listOf("Films · Movies" to true, "Find · Movies" to false, "New Episodes · Series" to false, "Calendar · Series" to true, "By Genre · Movies" to true),
            listed().map { it.heading to it.available },
        )
        // Home still leaves the search-only catalog out.
        assertTrue(catalogs.repository.observeHomeCatalogs().first { it.isNotEmpty() }.none { it.catalogId == "find" })
    }

    @Test
    fun aCatalogThatNeedsAGenreShowsTheTitlesOfAllItsGenresOnce() = runBlocking {
        choose("By Genre")
        val ids = listOf("movie:tt0000011", "movie:tt0000012", "movie:tt0000013")
        val rows = withTimeout(10_000) { real.data.home.rows(Section.Library).first { it.grid("By Genre · Movies")?.size == 3 } }
        assertEquals(ids, rows.grid("By Genre · Movies"))
    }

    @Test
    fun aCatalogWhoseFirstPageFailsDropsOutEvenWhenAnExpiredCopyIsCached() = runBlocking {
        choose("Films")
        withTimeout(10_000) { real.data.home.rows(Section.Library).first { it.grid("Films · Movies")?.size == 2 } }

        clock.addAndGet(24 * 60 * 60_000L)
        filmsFail = true
        asked.clear()
        val reopened = CopyOnWriteArrayList<List<HomeRow>>()
        scope.launch { real.data.home.rows(Section.Library).collect { reopened += it } }
        withTimeout(10_000) { while (asked.isEmpty() || reopened.isEmpty()) delay(10) }
        // The failed answer has gone out; leave the client time to fall back on its expired copy.
        delay(500)
        assertTrue("a failing catalog shows nothing", reopened.all { it.grid("Films · Movies") == null })
        assertEquals(listOf("/catalog/movie/films.json"), asked.distinct())
        // Its expired copy really was there to show.
        val page = catalogs.repository.loadCatalogPage(catalogs.repository.observeCatalogs().first { it.isNotEmpty() }.first { it.catalogId == "films" })
        assertEquals(2 to true, page.items.size to page.stale)
    }
}
