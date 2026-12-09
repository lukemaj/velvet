package com.velvet.tv.app.data

import com.velvet.core.data.MetaRepository
import com.velvet.core.data.VelvetDataClient
import com.velvet.core.data.fake.FakeVelvetDataClient
import com.velvet.core.model.MetaItem
import com.velvet.core.model.VideoEpisode
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class KitsuPlaybackSkipTest {

    @Test
    fun realDataPlaybackPopulatesKitsuIdAndEpisodeFromVideoId() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeVelvetDataClient()
        val animeMeta = MetaItem(
            id = "kitsu:100",
            type = "series",
            name = "Fixture Anime",
            videos = listOf(
                VideoEpisode(id = "kitsu:100:5", season = 1, episode = 5, title = "Episode 5"),
                VideoEpisode(id = "kitsu:200:3", season = 2, episode = 3, title = "Season 2 Ep 3"),
            ),
        )
        val client = object : VelvetDataClient by fake {
            override val meta: MetaRepository = object : MetaRepository by fake.meta {
                override suspend fun getMeta(type: String, id: String, forceRefresh: Boolean): MetaItem? =
                    if (id == "kitsu:100") animeMeta else fake.meta.getMeta(type, id, forceRefresh)
            }
        }
        val real = RealData(client, backgroundScope, io = dispatcher, work = dispatcher)

        val s1e5 = real.data.titles.playback("series:kitsu:100", season = 1, episode = 5)
        assertNotNull(s1e5)
        assertNull(s1e5!!.imdbId)
        assertNull(s1e5.malId)
        assertEquals(100L, s1e5.kitsuId)
        assertEquals(5, s1e5.kitsuEpisode)

        // Multi-season Kitsu addon with a distinct Kitsu id per season on video.id.
        val s2e3 = real.data.titles.playback("series:kitsu:100", season = 2, episode = 3)
        assertNotNull(s2e3)
        assertEquals(200L, s2e3!!.kitsuId)
        assertEquals(3, s2e3.kitsuEpisode)

        // When the addon's episode list lacks season 2 ep 4, do not fall back to season 1's Kitsu id (100).
        val s2e4 = real.data.titles.playback("series:kitsu:100", season = 2, episode = 4)
        assertNotNull(s2e4)
        assertNull(s2e4!!.kitsuId)
        assertNull(s2e4.kitsuEpisode)
    }
}
