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
 * Production native OpenVPN 3 Core (libovpn3.so) session bound directly to
 * Android's VpnService inside the app process (no external VPN app required).
 *
 * Uses legacy TLS/cert profile overrides so free VPNGate / SoftEther relays
 * using 1024-bit RSA, SHA1, AES-128-CBC, or LZO connect reliably on Android 14.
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

    private var activeBuilder: VpnService.Builder? = null
    private var establishedFd: Int = -1
    private var currentTunnelIp: String? = null
    private var dnsAddedCount = 0
    private val isStopped = AtomicBoolean(false)
    private val errorReported = AtomicBoolean(false)

    fun startBlocking() {
        ensureNativeLoaded()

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
                guiVersion = "TVShieldVPN_1.1.0"
                info = true
            }

            val eval = eval_config(config)
            if (eval.error) {
                val msg = eval.message.ifBlank { "Invalid OpenVPN profile" }
                onLog("Config error: $msg")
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
                onStatusChange(VpnConnectionStatus.ERROR, msg)
                return
            }

            onLog("Connecting to $serverLabel via OpenVPN 3 core…")
            val result = connect()
            if (result.error && !isStopped.get() && !errorReported.get()) {
                val msg = result.message.ifBlank { result.status.ifBlank { "OpenVPN connection failed" } }
                onLog("Engine error: $msg")
                onStatusChange(VpnConnectionStatus.ERROR, msg)
            }
        } catch (e: UnsatisfiedLinkError) {
            val msg = "Native OpenVPN library (arm64-v8a) failed to load: ${e.message}"
            onLog(msg)
            onStatusChange(VpnConnectionStatus.ERROR, msg)
        } catch (e: Exception) {
            if (!isStopped.get() && !errorReported.get()) {
                val msg = e.message ?: e::class.simpleName ?: "OpenVPN 3 error"
                onLog("Engine error: $msg")
                onStatusChange(VpnConnectionStatus.ERROR, msg)
            }
        } finally {
            closeHeldFd()
        }
    }

    fun requestStop() {
        if (isStopped.compareAndSet(false, true)) {
            runCatching { stop() }
        }
    }

    fun readTrafficBytes(): Pair<Long, Long> {
        return try {
            val stats = transport_stats()
            stats.bytesOut to stats.bytesIn
        } catch (_: Exception) {
            0L to 0L
        }
    }

    override fun socket_protect(socket: Int, remote: String?, ipv6: Boolean): Boolean {
        val ok = vpnService.protect(socket)
        if (!ok) {
            onLog("Warning: VpnService.protect($socket) returned false")
        }
        return ok
    }

    override fun tun_builder_new(): Boolean {
        dnsAddedCount = 0
        currentTunnelIp = null
        activeBuilder = vpnService.Builder().apply {
            setSession("TVShield VPN · $serverLabel")
        }
        return true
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
        val builder = activeBuilder ?: return false
        val addr = address?.takeIf { it.isNotBlank() } ?: return false
        return runCatching {
            builder.addAddress(addr, prefixLength)
            if (!ipv6) currentTunnelIp = addr
            true
        }.getOrElse {
            onLog("tun_builder_add_address failed ($addr/$prefixLength): ${it.message}")
            false
        }
    }

    override fun tun_builder_set_route_metric_default(metric: Int): Boolean = true

    override fun tun_builder_reroute_gw(ipv4: Boolean, ipv6: Boolean, flags: Long): Boolean {
        val builder = activeBuilder ?: return false
        if (ipv4) {
            runCatching { builder.addRoute("0.0.0.0", 0) }
        }
        if (ipv6) {
            runCatching { builder.addRoute("::", 0) }
        }
        return true
    }

    override fun tun_builder_add_route(
        address: String?,
        prefixLength: Int,
        metric: Int,
        ipv6: Boolean,
    ): Boolean {
        val builder = activeBuilder ?: return false
        val addr = address?.takeIf { it.isNotBlank() } ?: return true
        runCatching { builder.addRoute(addr, prefixLength) }
        return true
    }

    override fun tun_builder_exclude_route(
        address: String?,
        prefixLength: Int,
        metric: Int,
        ipv6: Boolean,
    ): Boolean {
        val builder = activeBuilder ?: return false
        val addr = address?.takeIf { it.isNotBlank() } ?: return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                builder.excludeRoute(IpPrefix(InetAddress.getByName(addr), prefixLength))
            }
        }
        return true
    }

    override fun tun_builder_set_dns_options(dnsOptions: DnsOptions?): Boolean {
        val builder = activeBuilder ?: return false
        if (dnsOptions != null) {
            runCatching {
                val servers = dnsOptions.servers
                for (entry in servers.values) {
                    val addrs = entry.addresses ?: continue
                    for (dnsAddr in addrs) {
                        val ip = dnsAddr.address?.trim()
                        if (!ip.isNullOrEmpty()) {
                            runCatching {
                                builder.addDnsServer(ip)
                                dnsAddedCount++
                            }
                        }
                    }
                }
                val domains = dnsOptions.search_domains
                if (domains != null) {
                    for (domain in domains) {
                        val name = domain.domain?.trim()
                        if (!name.isNullOrEmpty()) {
                            runCatching { builder.addSearchDomain(name) }
                        }
                    }
                }
            }.onFailure {
                onLog("DNS option parse note: ${it.message}")
            }
        }
        return true
    }

    override fun tun_builder_set_mtu(mtu: Int): Boolean {
        val builder = activeBuilder ?: return false
        val safeMtu = if (mtu in 1280..1500) mtu else 1500
        builder.setMtu(safeMtu)
        return true
    }

    override fun tun_builder_set_session_name(name: String?): Boolean {
        if (!name.isNullOrBlank()) {
            activeBuilder?.setSession(name)
        }
        return true
    }

    override fun tun_builder_set_allow_local_dns(allow: Boolean): Boolean = true

    override fun tun_builder_get_local_networks(ipv6: Boolean): ClientAPI_StringVec {
        return ClientAPI_StringVec()
    }

    override fun tun_builder_establish(): Int {
        val builder = activeBuilder ?: return -1
        if (dnsAddedCount == 0) {
            runCatching { builder.addDnsServer("1.1.1.1") }
            runCatching { builder.addDnsServer("8.8.8.8") }
        }
        val pfd: ParcelFileDescriptor = builder.establish() ?: run {
            onLog("VpnService.Builder.establish() returned null")
            return -1
        }
        establishedFd = pfd.detachFd()
        onLog("TUN established (fd=$establishedFd, ip=${currentTunnelIp ?: "assigned"})")
        return establishedFd
    }

    override fun tun_builder_persist(): Boolean = true

    override fun tun_builder_teardown(disconnect: Boolean) {
        closeHeldFd()
        activeBuilder = null
    }

    override fun event(ev: ClientAPI_Event?) {
        val event = ev ?: return
        val name = event.name.orEmpty().uppercase()
        val info = event.info.orEmpty().trim()
        onLog(if (info.isNotEmpty()) "[$name] $info" else "[$name]")

        when {
            event.fatal || (event.error && name !in NON_FATAL_ERROR_EVENTS) -> {
                if (!isStopped.get()) {
                    errorReported.set(true)
                    val msg = info.ifBlank { name.ifBlank { "OpenVPN error" } }
                    onStatusChange(VpnConnectionStatus.ERROR, msg)
                }
            }
            name == "CONNECTED" -> {
                val vpnIp = runCatching { connection_info().vpnIp4 }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?: currentTunnelIp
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
    }

    override fun log(info: ClientAPI_LogInfo?) {
        val text = info?.text?.trim().orEmpty()
        if (text.isNotEmpty()) {
            onLog(text.take(180))
        }
    }

    override fun pause_on_connection_timeout(): Boolean = false

    private fun closeHeldFd() {
        val fd = establishedFd
        establishedFd = -1
        if (fd >= 0) {
            runCatching { ParcelFileDescriptor.adoptFd(fd).close() }
        }
    }

    private fun normalizeForVpnGate(raw: String): String {
        val sb = StringBuilder(raw.trim())
        // Ensure OpenVPN 3 allows older AES-CBC relays used heavily by VPNGate/SoftEther
        if (!raw.contains("data-ciphers-fallback", ignoreCase = true)) {
            sb.append("\ndata-ciphers-fallback AES-128-CBC\n")
        }
        if (!raw.contains("setenv CLIENT_CERT", ignoreCase = true) && !raw.contains("<cert>", ignoreCase = true)) {
            sb.append("setenv CLIENT_CERT 0\n")
        }
        return sb.toString()
    }

    companion object {
        private val NON_FATAL_ERROR_EVENTS = setOf("CONNECTION_TIMEOUT", "NETWORK_EOF_ERROR")
        @Volatile
        private var nativeLoaded = false

        private fun ensureNativeLoaded() {
            if (!nativeLoaded) {
                synchronized(this) {
                    if (!nativeLoaded) {
                        System.loadLibrary("ovpn3")
                        nativeLoaded = true
                    }
                }
            }
        }
    }
}
