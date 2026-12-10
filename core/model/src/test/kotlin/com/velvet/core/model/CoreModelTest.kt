package com.velvet.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreModelTest {
    @Test
    fun directHttpAcceptsHttpAndHttpsAndRedactsToString() {
        val source = StreamSource.DirectHttp(
            url = "https://cdn.example.test/video.mp4?token=secret",
            requestHeaders = mapOf("Authorization" to "Bearer super-secret"),
        )
        assertTrue(source.toString().contains("[REDACTED_URL:"))
        assertFalse(source.toString().contains("cdn.example.test"))
        assertFalse(source.toString().contains("super-secret"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun directHttpRejectsMagnetSchemeSoLocalTorrentsAreUnrepresentable() {
        StreamSource.DirectHttp(url = "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567")
    }

    @Test(expected = IllegalArgumentException::class)
    fun directHttpRejectsFileScheme() {
        StreamSource.DirectHttp(url = "file:///sdcard/movie.mkv")
    }

    @Test
    fun remoteServerConfigNormalizesTrailingSlashAndRedactsToString() {
        val config = RemoteServerConfig.requireValid("http://192.0.2.10:11470///")
        assertEquals("http://192.0.2.10:11470", config.baseUrl)
        assertFalse(config.toString().contains("192.0.2.10"))
    }

    @Test
    fun remoteServerConfigRejectsInvalidSchemesAndCredentials() {
        assertTrue(RemoteServerConfig.parse("ftp://example.test:11470").isFailure)
        assertTrue(RemoteServerConfig.parse("http://user:pass@example.test:11470").isFailure)
        assertTrue(RemoteServerConfig.parse("http://example.test:11470?token=1").isFailure)
        assertTrue(RemoteServerConfig.parse("http://http://example.test:11470").isFailure)
        assertTrue(RemoteServerConfig.parse("http://https://example.test:11470").isFailure)
        assertTrue(RemoteServerConfig.parse("http://example.test:").isFailure)
        assertTrue(RemoteServerConfig.parse("   ").isFailure)
    }

    @Test
    fun telemetryRedactorStripsUrlsIpsHashesTrackersAndSensitiveHeaders() {
        val raw = "Failed http://192.0.2.5:11470/0123456789abcdef0123456789abcdef01234567/0 " +
            "from 192.0.2.5 with dht:0123456789abcdef0123456789abcdef01234567 " +
            "and tracker:udp://t.example:80/announce"
        val redacted = TelemetryRedactor.redactText(raw)
        assertFalse(redacted.contains("192.0.2.5"))
        assertFalse(redacted.contains("0123456789abcdef0123456789abcdef01234567"))
        assertFalse(redacted.contains("t.example"))
        assertTrue(redacted.contains("[REDACTED_URL:"))
        assertTrue(redacted.contains("[REDACTED_IP:"))
        assertTrue(redacted.contains("[REDACTED_PEER:"))

        val headers = TelemetryRedactor.redactHeaders(
            mapOf(
                "Authorization" to "Bearer abc",
                "X-Api-Key" to "secret-key",
                "User-Agent" to "Velvet/0.1",
            ),
        )
        assertEquals("[REDACTED_HEADER]", headers["Authorization"])
        assertEquals("[REDACTED_HEADER]", headers["X-Api-Key"])
        assertEquals("Velvet/0.1", headers["User-Agent"])

        assertEquals("pass_a1_mp4", TelemetryRedactor.sanitizeFixtureId("pass_a1_mp4"))
        assertTrue(
            TelemetryRedactor.sanitizeFixtureId("0123456789abcdef0123456789abcdef01234567")
                .startsWith("fixture_"),
        )
        val prefixedHash = "prefix_0123456789abcdef0123456789abcdef01234567"
        assertTrue(TelemetryRedactor.sanitizeFixtureId(prefixedHash).startsWith("fixture_"))
        assertFalse(TelemetryRedactor.sanitizeFixtureId(prefixedHash).contains("0123456789abcdef0123456789abcdef01234567"))
        assertFalse(TelemetryRedactor.redactText("id=$prefixedHash").contains("0123456789abcdef0123456789abcdef01234567"))
        assertTrue(TelemetryRedactor.sanitizeFixtureId("ip_192.0.2.1").startsWith("fixture_"))
        assertFalse(TelemetryRedactor.redactText("host=ip_192.0.2.1").contains("192.0.2.1"))
        assertTrue(TelemetryRedactor.sanitizeFixtureId("example.local").startsWith("fixture_"))
        assertFalse(TelemetryRedactor.sanitizeFixtureId("example.local").contains("example.local"))
        assertFalse(TelemetryRedactor.redactText("server=nas.home").contains("nas.home"))
        assertTrue(TelemetryRedactor.sanitizeFixtureId("localhost").startsWith("fixture_"))
        assertTrue(
            TelemetryRedactor.sanitizeFixtureId("My Private Movie Title (2026)")
                .startsWith("fixture_"),
        )
    }
}
