package com.velvet.core.model

import java.security.MessageDigest

/**
 * Strips or irreversibly hashes URLs, hosts, IP addresses, torrent infoHashes,
 * tracker URIs, and sensitive HTTP headers before any telemetry or log output.
 */
object TelemetryRedactor {
    private val URL_REGEX = Regex("""(?i)\b(?:https?|udp|ws|wss)://[^\s"'<>]+""")
    private val MAGNET_REGEX = Regex("""(?i)\bmagnet:\?[^\s"'<>]+""")
    private val TRACKER_OR_DHT_REGEX = Regex("""(?i)\b(?:tracker|dht):[^\s"'<>,]+""")
    private val IPV4_REGEX = Regex("""(?<![0-9])(?:\d{1,3}\.){3}\d{1,3}(?::\d{1,5})?(?![0-9])""")
    private val HEX_HASH_REGEX = Regex("""(?i)(?<![0-9a-f])[0-9a-f]{40}(?![0-9a-f])""")
    private val LOCAL_HOST_REGEX = Regex("""(?i)(?<![a-z0-9-])(?:localhost|[a-z0-9-]+(?:\.[a-z0-9-]+)*\.(?:local|lan|home|arpa|internal|localdomain))(?![a-z0-9-])""")
    private val SAFE_FIXTURE_ID_REGEX = Regex("""^[A-Za-z0-9._-]{1,64}$""")

    private val SENSITIVE_HEADER_NAMES = setOf(
        "authorization",
        "proxy-authorization",
        "cookie",
        "set-cookie",
        "x-api-key",
        "x-auth-token",
        "x-stremio-auth",
        "api-key",
    )

    fun hashToken(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.take(4).joinToString("") { "%02x".format(it) }
    }

    fun redactUrl(url: String): String = "[REDACTED_URL:${hashToken(url.trim())}]"

    fun redactHeaders(headers: Map<String, String>): Map<String, String> =
        headers.entries.associate { (key, value) ->
            val lower = key.lowercase()
            val safeValue = if (lower in SENSITIVE_HEADER_NAMES || lower.contains("token") || lower.contains("auth") || lower.contains("key")) {
                "[REDACTED_HEADER]"
            } else {
                redactText(value)
            }
            key to safeValue
        }

    fun redactText(input: String): String {
        var out = input
        out = MAGNET_REGEX.replace(out) { "[REDACTED_MAGNET:${hashToken(it.value)}]" }
        out = TRACKER_OR_DHT_REGEX.replace(out) { "[REDACTED_PEER:${hashToken(it.value)}]" }
        out = URL_REGEX.replace(out) { "[REDACTED_URL:${hashToken(it.value)}]" }
        out = IPV4_REGEX.replace(out) { "[REDACTED_IP:${hashToken(it.value)}]" }
        out = LOCAL_HOST_REGEX.replace(out) { "[REDACTED_HOST:${hashToken(it.value)}]" }
        out = HEX_HASH_REGEX.replace(out) { "[REDACTED_HASH:${hashToken(it.value)}]" }
        return out
    }

    fun sanitizeFixtureId(raw: String?): String {
        val candidate = raw?.trim().orEmpty()
        if (candidate.isEmpty()) return "fixture_unnamed"
        if (
            HEX_HASH_REGEX.containsMatchIn(candidate) ||
            IPV4_REGEX.containsMatchIn(candidate) ||
            LOCAL_HOST_REGEX.containsMatchIn(candidate) ||
            URL_REGEX.containsMatchIn(candidate)
        ) {
            return "fixture_${hashToken(candidate)}"
        }
        return if (SAFE_FIXTURE_ID_REGEX.matches(candidate)) {
            candidate
        } else {
            "fixture_${hashToken(candidate)}"
        }
    }
}
