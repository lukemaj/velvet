package com.velvet.core.model

import java.net.URI

/**
 * Validated HTTP or HTTPS base URL for a user-configured remote Stremio streaming server.
 */
@ConsistentCopyVisibility
data class RemoteServerConfig private constructor(
    val baseUrl: String,
) {
    override fun toString(): String =
        "RemoteServerConfig(id=${TelemetryRedactor.hashToken(baseUrl)})"

    companion object {
        fun parse(raw: String): Result<RemoteServerConfig> = runCatching {
            val trimmed = raw.trim()
            require(trimmed.isNotEmpty()) { "Remote server URL must not be blank" }
            val uri = URI(trimmed)
            val scheme = uri.scheme?.lowercase()
            require(scheme == "http" || scheme == "https") {
                "Remote server URL must use http or https scheme"
            }
            require(!trimmed.substringAfter("://", "").contains("://")) {
                "Remote server URL must not contain a nested scheme"
            }
            require(!uri.rawAuthority.orEmpty().endsWith(":")) {
                "Remote server URL must not end authority with an empty port"
            }
            require(!uri.host.isNullOrBlank()) {
                "Remote server URL must include a host"
            }
            require(uri.rawUserInfo == null) {
                "Remote server URL must not embed credentials"
            }
            require(uri.rawQuery == null && uri.rawFragment == null) {
                "Remote server URL must not contain query or fragment"
            }
            val portPart = if (uri.port != -1) ":${uri.port}" else ""
            val hostPart = if (uri.host.contains(":")) "[${uri.host}]" else uri.host
            val normalizedPath = (uri.rawPath ?: "").trimEnd('/')
            RemoteServerConfig("$scheme://$hostPart$portPart$normalizedPath")
        }

        fun requireValid(raw: String): RemoteServerConfig = parse(raw).getOrThrow()
    }
}
