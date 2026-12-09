package com.velvet.tv.app.data

import com.velvet.core.model.AddonStream
import com.velvet.core.model.RemoteServerConfig
import com.velvet.core.model.StreamSource
import com.velvet.core.stremio.AddonFanOutResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RealDataStreamRefreshTest {
    @Test
    fun invalidateAndRefreshSourcesBypassExpiredCachedDirectUrl() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val fixture = adapter(backgroundScope, dispatcher)
        var token = "expired-1"
        val client = object : com.velvet.core.data.VelvetDataClient by fixture.client {
            override val streams = object : com.velvet.core.data.StreamRepository {
                override suspend fun getStreams(type: String, id: String): AddonFanOutResult<AddonStream> =
                    AddonFanOutResult(
                        listOf(
                            AddonStream(
                                addonId = "direct",
                                addonName = "Direct",
                                name = "1080p",
                                source = StreamSource.DirectHttp("https://cdn.invalid/video.mp4?token=$token"),
                            ),
                        ),
                    )

                override suspend fun resolveStreamUrl(source: StreamSource, serverConfig: RemoteServerConfig?): String =
                    (source as StreamSource.DirectHttp).url
            }
        }
        val real = RealData(client, backgroundScope, io = dispatcher, work = dispatcher, local = LocalData { true }, owner = fixture.owner)

        val initial = real.data.titles.sources("movie:tt9000001", null, null)
        assertEquals("https://cdn.invalid/video.mp4?token=expired-1", (initial.single().stream as StreamSource.DirectHttp).url)

        // Addon rotates the signed URL; cached read still serves old value until invalidated/refreshed.
        token = "fresh-2"
        val cached = real.data.titles.sources("movie:tt9000001", null, null)
        assertEquals("https://cdn.invalid/video.mp4?token=expired-1", (cached.single().stream as StreamSource.DirectHttp).url)

        // Invalidating after a failed play makes reopening / playback fetch the fresh URL.
        real.data.titles.invalidateSources("movie:tt9000001", null, null)
        val afterInvalidate = real.data.titles.playback("movie:tt9000001", null, null)!!.sources
        assertEquals("https://cdn.invalid/video.mp4?token=fresh-2", (afterInvalidate.single().stream as StreamSource.DirectHttp).url)

        // Refreshing directly on retry re-fetches even when a URL is already cached.
        token = "fresh-3"
        val afterRefresh = real.data.titles.refreshSources("movie:tt9000001", null, null)
        assertEquals("https://cdn.invalid/video.mp4?token=fresh-3", (afterRefresh.single().stream as StreamSource.DirectHttp).url)
    }
}
