package com.example.data

import android.content.Context
import com.example.vpn.OvpnParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

class VpnGateRepository(context: Context) {

    private val prefs = context.getSharedPreferences("tvshield_prefs", Context.MODE_PRIVATE)

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(18, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    suspend fun fetchServers(): Result<List<VpnServer>> = withContext(Dispatchers.IO) {
        val urls = listOf(
            "https://www.vpngate.net/api/iphone/",
            "http://www.vpngate.net/api/iphone/",
        )
        var lastError: Throwable? = null
        for (url in urls) {
            try {
                val request = Request.Builder()
                    .url(url)
                    .header("User-Agent", "TVShieldVPN-AndroidTV/1.0")
                    .build()
                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        error("VPNGate HTTP ${response.code}")
                    }
                    val body = response.body?.string().orEmpty()
                    val servers = parseVpnGateCsv(body)
                    if (servers.isNotEmpty()) {
                        return@withContext Result.success(servers)
                    } else {
                        error("VPNGate returned empty server list")
                    }
                }
            } catch (e: Throwable) {
                lastError = e
            }
        }
        Result.failure(lastError ?: IllegalStateException("Unable to reach VPNGate"))
    }

    /**
     * Parses VPNGate CSV feed (skipping comment/header/footer lines) and extracts
     * OpenVPN metadata from each row's Base64-encoded .ovpn config.
     */
    fun parseVpnGateCsv(csv: String): List<VpnServer> {
        val results = mutableListOf<VpnServer>()
        for (rawLine in csv.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("*") || line.startsWith("#")) continue
            val cols = line.split(",")
            if (cols.size < 15) continue

            val hostName = cols[0].trim()
            val ip = cols[1].trim()
            val score = cols[2].trim().toLongOrNull() ?: 0L
            val ping = cols[3].trim().toIntOrNull() ?: -1
            val speedBps = cols[4].trim().toDoubleOrNull() ?: 0.0
            val countryLong = cols[5].trim().ifEmpty { "Unknown" }
            val countryShort = cols[6].trim().uppercase().ifEmpty { "XX" }
            val numSessions = cols[7].trim().toIntOrNull() ?: 0
            val uptimeMs = cols[8].trim().toLongOrNull() ?: 0L
            val operator = cols[12].trim()
            val ovpnBase64 = cols[14].trim()

            if (ip.isEmpty() || ovpnBase64.length < 40) continue

            val parsedOvpn = OvpnParser.parseFromBase64(ovpnBase64) ?: continue

            val id = "${ip}_${parsedOvpn.protocol.name}_${parsedOvpn.remotePort}"
            results.add(
                VpnServer(
                    id = id,
                    hostName = hostName,
                    ip = ip,
                    score = score,
                    reportedPingMs = ping,
                    measuredLatencyMs = null,
                    speedMbps = speedBps / 1_000_000.0,
                    countryLong = countryLong,
                    countryShort = countryShort,
                    numSessions = numSessions,
                    uptimeMs = uptimeMs,
                    operator = operator,
                    protocolLabel = parsedOvpn.protocol.name,
                    port = parsedOvpn.remotePort,
                    cipher = parsedOvpn.cipher,
                    ovpnBase64 = ovpnBase64,
                )
            )
            // Keep memory footprint lean on 2GB RAM TV boxes
            if (results.size >= 100) break
        }
        return results
    }

    /**
     * Performs bounded-concurrency TCP connect latency probes on TCP relays
     * to measure real RTT without falsely flagging UDP relays as unreachable.
     */
    suspend fun measureLatencies(
        servers: List<VpnServer>,
        onBatchUpdate: (Map<String, Int>) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val semaphore = Semaphore(8)
        val targets = servers.filter { it.protocolLabel.equals("TCP", ignoreCase = true) }.take(60)
        if (targets.isEmpty()) return@withContext
        val results = mutableMapOf<String, Int>()
        coroutineScope {
            targets.map { server ->
                async {
                    semaphore.withPermit {
                        val rtt = probeTcpRtt(server.ip, server.port, timeoutMs = 1_500)
                        synchronized(results) {
                            results[server.id] = rtt
                            if (results.size % 4 == 0 || results.size == targets.size) {
                                onBatchUpdate(results.toMap())
                            }
                        }
                    }
                }
            }.awaitAll()
        }
        if (results.isNotEmpty()) {
            onBatchUpdate(results.toMap())
        }
    }

    private fun probeTcpRtt(host: String, port: Int, timeoutMs: Int): Int {
        val startNs = System.nanoTime()
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
            }
            ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceAtLeast(1)
        } catch (_: Exception) {
            -1
        }
    }

    suspend fun fetchPublicIp(): PublicIpInfo = withContext(Dispatchers.IO) {
        // Primary: ipinfo.io JSON (returns IP, city, country)
        try {
            val req = Request.Builder()
                .url("https://ipinfo.io/json")
                .header("User-Agent", "TVShieldVPN-AndroidTV/1.0")
                .build()
            httpClient.newCall(req).execute().use { res ->
                if (res.isSuccessful) {
                    val json = JSONObject(res.body?.string().orEmpty())
                    val ip = json.optString("ip", "")
                    if (ip.isNotBlank()) {
                        return@withContext PublicIpInfo(
                            ip = ip,
                            country = json.optString("country", ""),
                            city = json.optString("city", ""),
                            isp = json.optString("org", "").substringAfter(" ", json.optString("org", "")),
                        )
                    }
                }
            }
        } catch (_: Exception) {
            // Fall through to secondary endpoint
        }

        // Fallback: ipify JSON
        return@withContext try {
            val req = Request.Builder()
                .url("https://api.ipify.org?format=json")
                .build()
            httpClient.newCall(req).execute().use { res ->
                if (!res.isSuccessful) error("IP lookup HTTP ${res.code}")
                val json = JSONObject(res.body?.string().orEmpty())
                PublicIpInfo(ip = json.optString("ip", "—"))
            }
        } catch (e: Exception) {
            PublicIpInfo(ip = "Unavailable", error = e.message)
        }
    }

    fun getLastSelectedServerId(): String? = prefs.getString(KEY_LAST_SERVER_ID, null)

    fun saveLastSelectedServerId(id: String) {
        prefs.edit().putString(KEY_LAST_SERVER_ID, id).apply()
    }

    fun getSavedSortMode(): ServerSortMode {
        val raw = prefs.getString(KEY_SORT_MODE, ServerSortMode.LATENCY.name)
        return runCatching { ServerSortMode.valueOf(raw ?: ServerSortMode.LATENCY.name) }
            .getOrDefault(ServerSortMode.LATENCY)
    }

    fun saveSortMode(mode: ServerSortMode) {
        prefs.edit().putString(KEY_SORT_MODE, mode.name).apply()
    }

    companion object {
        private const val KEY_LAST_SERVER_ID = "last_server_id"
        private const val KEY_SORT_MODE = "sort_mode"
    }
}
