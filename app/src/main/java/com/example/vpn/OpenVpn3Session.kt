package com.example.vpn

import android.net.IpPrefix
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import net.openvpn.ovpn3.ClientAPI_Config
import net.openvpn.ovpn3.ClientAPI_Event
import net.openvpn.ovpn3.ClientAPI_LogInfo
import net.openvpn.ovpn3.ClientAPI_OpenVPNClient
import net.openvpn.ovpn3.ClientAPI_ProvideCreds
import net.openvpn.ovpn3.ClientAPI_StringVec
import net.openvpn.ovpn3.DnsOptions
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Loads the bundled arm64-v8a OpenVPN 3 native engine (libovpn3.so) BEFORE any
 * SWIG wrapper subclass constructor (ClientAPI_OpenVPNClient) runs.
 * Keeping this in a separate object guarantees class initialization of
 * OpenVpn3Session can never throw an uncaught UnsatisfiedLinkError.
 */
object OpenVpn3NativeLoader {
    @Volatile
    private var loaded = false

    fun load(): Result<Unit> {
        if (loaded) return Result.success(Unit)
        return synchronized(this) {
            if (loaded) {
                Result.success(Unit)
            } else {
                try {
                    System.loadLibrary("ovpn3")
                    loaded = true
                    Result.success(Unit)
                } catch (t: Throwable) {
                    Result.failure(t)
                }
            }
        }
    }
}

/**
 * Production native OpenVPN 3 Core (libovpn3.so) session bound directly to
 * Android's VpnService inside the app process (no external VPN app required).
 *
 * Precondition: Call [OpenVpn3NativeLoader.load] successfully BEFORE constructing
 * this class, because the superclass JNI constructor executes immediately.
 *
 * Every SWIG director callback catches Throwable so no Kotlin/Java exception
 * can escape across JNI into C++ (which would SIGABRT the process).
 */
class OpenVpn3Session(
    private val vpnService: VpnService,
    private val rawOvpnConfig: String,
    private val serverLabel: String,
    private val username: String = "vpn",
    private val password: String = "vpn",
    private val onLog: (String) -> Unit,
    private val onStatusChange: (VpnConnectionStatus, String?) -> Unit,
) : ClientAPI_OpenVPNClient() {

    private val fdLock = Any()
    private val nativeLock = Any()
    private var activeBuilder: VpnService.Builder? = null
    private var establishedFd: Int = -1
    private var currentTunnelIp: String? = null
    private var dnsAddedCount = 0
    private val isStopped = AtomicBoolean(false)
    private val errorReported = AtomicBoolean(false)
    private val sessionActive = AtomicBoolean(false)

    fun startBlocking() {
        sessionActive.set(true)
        try {
            onStatusChange(VpnConnectionStatus.CONNECTING, null)
            onLog("Initializing OpenVPN 3 native engine (libovpn3.so)…")

            val normalizedConfig = normalizeForVpnGate(rawOvpnConfig)
            val config = ClientAPI_Config().apply {
                content = normalizedConfig
                tlsVersionMinOverride = "tls_1_0"
                tlsCertProfileOverride = "legacy"
                googleDnsFallback = true
                connTimeout = 15
                compressionMode = "asym"
                guiVersion = "TVShieldVPN_1.1.1"
                info = true
            }

            val eval = eval_config(config)
            if (eval.error) {
                val msg = eval.message.ifBlank { "Invalid OpenVPN profile" }
                onLog("Config error: $msg")
                errorReported.set(true)
                onStatusChange(VpnConnectionStatus.ERROR, msg)
                return
            }

            val creds = ClientAPI_ProvideCreds().apply {
                this.username = this@OpenVpn3Session.username
                this.password = this@OpenVpn3Session.password
            }
            val credsStatus = provide_creds(creds)
            if (credsStatus.error) {
                val msg = credsStatus.message.ifBlank { "Failed to set OpenVPN credentials" }
                onLog("Credential error: $msg")
                errorReported.set(true)
                onStatusChange(VpnConnectionStatus.ERROR, msg)
                return
            }

            onLog("Connecting to $serverLabel via OpenVPN 3 core…")
            val result = connect()
            if (result.error && !isStopped.get() && !errorReported.get()) {
                val msg = result.message.ifBlank { result.status.ifBlank { "OpenVPN connection failed" } }
                onLog("Engine error: $msg")
                errorReported.set(true)
                onStatusChange(VpnConnectionStatus.ERROR, msg)
            }
        } catch (t: Throwable) {
            if (!isStopped.get() && !errorReported.get()) {
                val msg = "${t::class.simpleName}: ${t.message ?: "OpenVPN 3 error"}"
                onLog("Engine failure: $msg")
                errorReported.set(true)
                onStatusChange(VpnConnectionStatus.ERROR, msg)
            }
        } finally {
            sessionActive.set(false)
            closeHeldFd()
        }
    }

    fun requestStop() {
        if (isStopped.compareAndSet(false, true)) {
            synchronized(nativeLock) {
                if (sessionActive.get()) {
                    runCatching { stop() }
                }
            }
        }
    }

    fun readTrafficBytes(): Pair<Long, Long> {
        if (!sessionActive.get() || isStopped.get()) return 0L to 0L
        return synchronized(nativeLock) {
            try {
                val stats = transport_stats()
                stats.bytesOut to stats.bytesIn
            } catch (_: Throwable) {
                0L to 0L
            }
        }
    }

    override fun socket_protect(socket: Int, remote: String?, ipv6: Boolean): Boolean {
        return try {
            val ok = vpnService.protect(socket)
            if (!ok) {
                safeLog("Warning: VpnService.protect($socket) returned false")
            }
            ok
        } catch (t: Throwable) {
            safeLog("socket_protect error: ${t.message}")
            false
        }
    }

    override fun tun_builder_new(): Boolean {
        return try {
            dnsAddedCount = 0
            currentTunnelIp = null
            activeBuilder = vpnService.Builder().apply {
                setSession("TVShield VPN · $serverLabel")
            }
            true
        } catch (t: Throwable) {
            safeLog("tun_builder_new error: ${t.message}")
            false
        }
    }

    override fun tun_builder_set_layer(layer: Int): Boolean = true

    override fun tun_builder_set_remote_address(address: String?, ipv6: Boolean): Boolean = true

    override fun tun_builder_add_address(
        address: String?,
        prefixLength: Int,
        gateway: String?,
        ipv6: Boolean,
        net30: Boolean,
    ): Boolean {
        return try {
            val builder = activeBuilder ?: return false
            val addr = address?.takeIf { it.isNotBlank() } ?: return false
            builder.addAddress(addr, prefixLength)
            if (!ipv6) currentTunnelIp = addr
            true
        } catch (t: Throwable) {
            safeLog("tun_builder_add_address failed ($address/$prefixLength): ${t.message}")
            false
        }
    }

    override fun tun_builder_set_route_metric_default(metric: Int): Boolean = true

    override fun tun_builder_reroute_gw(ipv4: Boolean, ipv6: Boolean, flags: Long): Boolean {
        return try {
            val builder = activeBuilder ?: return false
            if (ipv4) {
                runCatching { builder.addRoute("0.0.0.0", 0) }
            }
            if (ipv6) {
                runCatching { builder.addRoute("::", 0) }
            }
            true
        } catch (t: Throwable) {
            safeLog("tun_builder_reroute_gw error: ${t.message}")
            false
        }
    }

    override fun tun_builder_add_route(
        address: String?,
        prefixLength: Int,
        metric: Int,
        ipv6: Boolean,
    ): Boolean {
        return try {
            val builder = activeBuilder ?: return false
            val addr = address?.takeIf { it.isNotBlank() } ?: return true
            runCatching { builder.addRoute(addr, prefixLength) }
            true
        } catch (t: Throwable) {
            safeLog("tun_builder_add_route error: ${t.message}")
            true
        }
    }

    override fun tun_builder_exclude_route(
        address: String?,
        prefixLength: Int,
        metric: Int,
        ipv6: Boolean,
    ): Boolean {
        return try {
            val builder = activeBuilder ?: return false
            val addr = address?.takeIf { it.isNotBlank() } ?: return true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                runCatching {
                    builder.excludeRoute(IpPrefix(InetAddress.getByName(addr), prefixLength))
                }
            }
            true
        } catch (t: Throwable) {
            safeLog("tun_builder_exclude_route error: ${t.message}")
            true
        }
    }

    override fun tun_builder_set_dns_options(dnsOptions: DnsOptions?): Boolean {
        return try {
            val builder = activeBuilder ?: return false
            if (dnsOptions != null) {
                val servers = dnsOptions.servers
                if (servers != null) {
                    for (entry in servers.values) {
                        val addrs = entry?.addresses ?: continue
                        for (dnsAddr in addrs) {
                            val ip = dnsAddr?.address?.trim()
                            if (!ip.isNullOrEmpty()) {
                                runCatching {
                                    builder.addDnsServer(ip)
                                    dnsAddedCount++
                                }
                            }
                        }
                    }
                }
                val domains = dnsOptions.search_domains
                if (domains != null) {
                    for (domain in domains) {
                        val name = domain?.domain?.trim()
                        if (!name.isNullOrEmpty()) {
                            runCatching { builder.addSearchDomain(name) }
                        }
                    }
                }
            }
            true
        } catch (t: Throwable) {
            safeLog("DNS option parse note: ${t.message}")
            true
        }
    }

    override fun tun_builder_set_mtu(mtu: Int): Boolean {
        return try {
            val builder = activeBuilder ?: return false
            val safeMtu = if (mtu in 1280..1500) mtu else 1500
            builder.setMtu(safeMtu)
            true
        } catch (t: Throwable) {
            safeLog("tun_builder_set_mtu error: ${t.message}")
            true
        }
    }

    override fun tun_builder_set_session_name(name: String?): Boolean {
        return try {
            if (!name.isNullOrBlank()) {
                activeBuilder?.setSession(name)
            }
            true
        } catch (_: Throwable) {
            true
        }
    }

    override fun tun_builder_set_allow_local_dns(allow: Boolean): Boolean = true

    override fun tun_builder_get_local_networks(ipv6: Boolean): ClientAPI_StringVec {
        return ClientAPI_StringVec()
    }

    override fun tun_builder_establish(): Int {
        return try {
            val builder = activeBuilder ?: return -1
            if (dnsAddedCount == 0) {
                runCatching { builder.addDnsServer("1.1.1.1") }
                runCatching { builder.addDnsServer("8.8.8.8") }
            }
            val pfd: ParcelFileDescriptor = builder.establish() ?: run {
                safeLog("VpnService.Builder.establish() returned null")
                return -1
            }
            val fd = pfd.detachFd()
            synchronized(fdLock) {
                establishedFd = fd
            }
            safeLog("TUN established (fd=$fd, ip=${currentTunnelIp ?: "assigned"})")
            fd
        } catch (t: Throwable) {
            safeLog("tun_builder_establish error: ${t.message}")
            -1
        }
    }

    override fun tun_builder_persist(): Boolean = true

    override fun tun_builder_teardown(disconnect: Boolean) {
        try {
            closeHeldFd()
            activeBuilder = null
        } catch (t: Throwable) {
            safeLog("tun_builder_teardown error: ${t.message}")
        }
    }

    override fun event(ev: ClientAPI_Event?) {
        try {
            val event = ev ?: return
            val name = event.name.orEmpty().uppercase()
            val info = event.info.orEmpty().trim()
            safeLog(if (info.isNotEmpty()) "[$name] $info" else "[$name]")

            when {
                event.fatal || (event.error && name !in NON_FATAL_ERROR_EVENTS) -> {
                    if (!isStopped.get()) {
                        errorReported.set(true)
                        val msg = info.ifBlank { name.ifBlank { "OpenVPN error" } }
                        onStatusChange(VpnConnectionStatus.ERROR, msg)
                    }
                }
                name == "CONNECTED" -> {
                    val vpnIp = synchronized(nativeLock) {
                        runCatching { connection_info().vpnIp4 }
                            .getOrNull()
                            ?.takeIf { it.isNotBlank() }
                    } ?: currentTunnelIp
                    onStatusChange(VpnConnectionStatus.CONNECTED, vpnIp)
                }
                name == "WAIT" || name == "RESOLVE" || name == "CONNECTING" || name == "RECONNECTING" -> {
                    onStatusChange(VpnConnectionStatus.CONNECTING, null)
                }
                name == "AUTH" || name == "GET_CONFIG" || name == "ASSIGN_IP" || name == "ADD_ROUTES" -> {
                    onStatusChange(VpnConnectionStatus.HANDSHAKING, null)
                }
                name == "DISCONNECTED" -> {
                    if (!errorReported.get()) {
                        onStatusChange(VpnConnectionStatus.DISCONNECTED, null)
                    }
                }
            }
        } catch (t: Throwable) {
            safeLog("event callback error: ${t.message}")
        }
    }

    override fun log(info: ClientAPI_LogInfo?) {
        try {
            val text = info?.text?.trim().orEmpty()
            if (text.isNotEmpty()) {
                safeLog(text.take(180))
            }
        } catch (_: Throwable) {
            // Never let logging throw back across JNI.
        }
    }

    override fun pause_on_connection_timeout(): Boolean = false

    private fun safeLog(message: String) {
        runCatching { onLog(message) }
    }

    private fun closeHeldFd() {
        val fd = synchronized(fdLock) {
            val current = establishedFd
            establishedFd = -1
            current
        }
        if (fd >= 0) {
            runCatching { ParcelFileDescriptor.adoptFd(fd).close() }
        }
    }

    private fun normalizeForVpnGate(raw: String): String {
        val cleaned = raw.replace("\r\n", "\n").replace("\r", "\n").trim()
        val sb = StringBuilder(cleaned)
        // Ensure OpenVPN 3 allows older AES-CBC relays used heavily by VPNGate/SoftEther
        if (!cleaned.contains("data-ciphers-fallback", ignoreCase = true)) {
            sb.append("\ndata-ciphers-fallback AES-128-CBC\n")
        }
        if (!cleaned.contains("setenv CLIENT_CERT", ignoreCase = true) && !cleaned.contains("<cert>", ignoreCase = true)) {
            sb.append("setenv CLIENT_CERT 0\n")
        }
        return sb.toString()
    }

    companion object {
        private val NON_FATAL_ERROR_EVENTS = setOf("CONNECTION_TIMEOUT", "NETWORK_EOF_ERROR")
    }
}
