package com.velvet.feature.account

import com.velvet.core.model.AddonDescriptor
import com.velvet.core.model.AddonManifest
import com.velvet.core.model.ManifestResource
import com.velvet.core.model.PersonalList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AccountTextTest {
    @Test
    fun anAddonRowNeverShowsItsAddress() {
        val addon = AddonDescriptor(
            transportUrl = "https://addon.example.invalid/secret-token-123/manifest.json",
            manifest = AddonManifest(
                id = "org.example", version = "1.2.0", name = "Example", types = listOf("movie", "series"),
                resources = listOf(ManifestResource("catalog"), ManifestResource("stream"), ManifestResource("stream")),
            ),
        )
        val summary = addonSummary(addon)
        assertEquals("v1.2.0 · movie, series · catalog, stream", summary)
        assertFalse("secret-token-123" in summary)
        assertFalse("example.invalid" in summary)
    }

    @Test
    fun serverStatusSaysWhatHappenedWithoutTheAddress() {
        assertEquals("Connected. Cache 10 GB", serverStatus(true, 200, 10L * 1_073_741_824))
        assertEquals("Connected", serverStatus(true, 200, null))
        assertEquals("The server answered with HTTP 404", serverStatus(false, 404, null))
        assertEquals("No answer. Check the address and that the server is running", serverStatus(false, null, null))
    }

    @Test
    fun theLinkHostIsWhatTheViewerTypesOnTheirPhone() {
        assertEquals("link.stremio.com", linkHost("https://link.stremio.com/?code=ABCD"))
        assertEquals("link.stremio.com", linkHost("https://link.stremio.com"))
    }

    @Test
    fun aTraktListRowSaysHowManyTitlesAndWhetherItIsOnHome() {
        val list = PersonalList(id = "1", slug = "weekend", name = "Weekend", itemCount = 1, enabledOnHome = true)
        assertEquals("1 title · Shown on Home", listSummary(list))
        assertEquals("12 titles · Not on Home", listSummary(list.copy(itemCount = 12, enabledOnHome = false)))
    }
}
