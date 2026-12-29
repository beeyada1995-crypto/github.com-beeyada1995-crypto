package com.example.data

enum class ServerSortMode {
    LATENCY,
    SPEED,
    SCORE,
}

data class VpnServer(
    val id: String,
    val hostName: String,
    val ip: String,
    val score: Long,
    val reportedPingMs: Int,
    val measuredLatencyMs: Int?,
    val speedMbps: Double,
    val countryLong: String,
    val countryShort: String,
    val numSessions: Int,
    val uptimeMs: Long,
    val operator: String,
    val protocolLabel: String,
    val port: Int,
    val cipher: String,
    val ovpnBase64: String,
) {
    val effectivePingMs: Int
        get() = measuredLatencyMs ?: reportedPingMs.takeIf { it > 0 } ?: Int.MAX_VALUE

    val displayPing: String
        get() = when {
            measuredLatencyMs != null && measuredLatencyMs > 0 -> "${measuredLatencyMs} ms"
            reportedPingMs > 0 -> "${reportedPingMs} ms"
            else -> "—"
        }

    val isMeasuredUnreachable: Boolean
        get() = measuredLatencyMs == -1
}

data class PublicIpInfo(
    val ip: String = "—",
    val country: String = "",
    val city: String = "",
    val isp: String = "",
    val isLoading: Boolean = false,
    val error: String? = null,
)
