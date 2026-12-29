package com.example.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.R
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale

enum class VpnConnectionStatus {
    DISCONNECTED,
    PREPARING,
    CONNECTING,
    HANDSHAKING,
    CONNECTED,
    DISCONNECTING,
    ERROR,
}

data class VpnRuntimeSnapshot(
    val status: VpnConnectionStatus = VpnConnectionStatus.DISCONNECTED,
    val activeServerId: String? = null,
    val activeServerName: String? = null,
    val activeCountryShort: String? = null,
    val activeProtocol: String? = null,
    val tunnelIp: String? = null,
    val errorMessage: String? = null,
    val txBytes: Long = 0L,
    val rxBytes: Long = 0L,
    val connectedSeconds: Long = 0L,
    val logs: List<String> = emptyList(),
)

/**
 * Process-wide reactive runtime state exposed to the Android TV Compose UI.
 * Keeps log buffer bounded to 60 lines to stay ultra-light on 2GB RAM TV boxes.
 * Persists the most recent crash report so diagnostics survive unexpected exits.
 */
object VpnRuntimeState {
    private const val PREFS_NAME = "tvshield_runtime_prefs"
    private const val KEY_LAST_CRASH = "last_crash_report"

    private val _state = MutableStateFlow(VpnRuntimeSnapshot())
    val state: StateFlow<VpnRuntimeSnapshot> = _state.asStateFlow()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Volatile
    private var prefs: SharedPreferences? = null

    @Volatile
    private var crashHandlerInstalled = false

    fun initCrashPersistence(context: Context) {
        val appPrefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = appPrefs

        val savedCrash = appPrefs.getString(KEY_LAST_CRASH, null)
        if (!savedCrash.isNullOrBlank()) {
            appPrefs.edit().remove(KEY_LAST_CRASH).apply()
            val lines = savedCrash.lines().filter { it.isNotBlank() }.take(12)
            _state.update { current ->
                current.copy(
                    status = VpnConnectionStatus.ERROR,
                    errorMessage = lines.firstOrNull()?.take(120) ?: "Previous crash detected",
                    logs = (current.logs + listOf("--- Last crash report ---") + lines).takeLast(60),
                )
            }
        }

        if (!crashHandlerInstalled) {
            crashHandlerInstalled = true
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                recordCrash(thread.name, throwable)
                previous?.uncaughtException(thread, throwable)
            }
        }
    }

    fun recordCrash(threadName: String, throwable: Throwable) {
        runCatching {
            val report = buildString {
                append("${throwable::class.simpleName}: ${throwable.message ?: "no message"} (thread=$threadName)\n")
                throwable.stackTrace.take(8).forEach { frame ->
                    append("  at $frame\n")
                }
                throwable.cause?.let { cause ->
                    append("Caused by: ${cause::class.simpleName}: ${cause.message}\n")
                }
            }
            prefs?.edit()?.putString(KEY_LAST_CRASH, report)?.commit()
        }
    }

    fun appendLog(message: String) {
        val line = "[${timeFmt.format(Date())}] $message"
        _state.update { current ->
            current.copy(logs = (current.logs + line).takeLast(60))
        }
    }

    fun setStatus(
        status: VpnConnectionStatus,
        serverId: String? = _state.value.activeServerId,
        serverName: String? = _state.value.activeServerName,
        countryShort: String? = _state.value.activeCountryShort,
        protocol: String? = _state.value.activeProtocol,
        tunnelIp: String? = _state.value.tunnelIp,
        errorMessage: String? = null,
    ) {
        _state.update {
            it.copy(
                status = status,
                activeServerId = serverId,
                activeServerName = serverName,
                activeCountryShort = countryShort,
                activeProtocol = protocol,
                tunnelIp = tunnelIp,
                errorMessage = errorMessage,
                connectedSeconds = if (status == VpnConnectionStatus.DISCONNECTED || status == VpnConnectionStatus.ERROR) 0L else it.connectedSeconds,
                txBytes = if (status == VpnConnectionStatus.DISCONNECTED || status == VpnConnectionStatus.ERROR) 0L else it.txBytes,
                rxBytes = if (status == VpnConnectionStatus.DISCONNECTED || status == VpnConnectionStatus.ERROR) 0L else it.rxBytes,
            )
        }
    }

    fun updateTraffic(tx: Long, rx: Long) {
        _state.update { it.copy(txBytes = tx, rxBytes = rx) }
    }

    fun tickConnectedSecond() {
        _state.update {
            if (it.status == VpnConnectionStatus.CONNECTED) {
                it.copy(connectedSeconds = it.connectedSeconds + 1L)
            } else {
                it
            }
        }
    }
}

class TvOpenVpnService : VpnService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var sessionJob: Job? = null
    private var statsJob: Job? = null
    @Volatile
    private var activeSession: OpenVpn3Session? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        VpnRuntimeState.initCrashPersistence(applicationContext)
        ensureNotificationChannel()

        when (intent?.action) {
            ACTION_DISCONNECT -> {
                disconnectTunnel()
                return START_NOT_STICKY
            }
            ACTION_CONNECT -> {
                val serverId = intent.getStringExtra(EXTRA_SERVER_ID).orEmpty()
                val serverName = intent.getStringExtra(EXTRA_SERVER_NAME).orEmpty()
                val countryShort = intent.getStringExtra(EXTRA_COUNTRY_SHORT).orEmpty()
                val ovpnBase64 = intent.getStringExtra(EXTRA_OVPN_BASE64).orEmpty()

                val fgOk = startForegroundCompat(
                    buildNotification(getString(R.string.notification_title_connecting), serverName)
                )
                if (!fgOk) {
                    VpnRuntimeState.setStatus(
                        status = VpnConnectionStatus.ERROR,
                        serverId = serverId,
                        serverName = serverName,
                        countryShort = countryShort,
                        errorMessage = "Could not start foreground VPN service",
                    )
                    stopSelf()
                    return START_NOT_STICKY
                }
                connectTunnel(serverId, serverName, countryShort, ovpnBase64)
            }
        }
        return START_NOT_STICKY
    }

    private fun connectTunnel(
        serverId: String,
        serverName: String,
        countryShort: String,
        ovpnBase64: String,
    ) {
        activeSession?.requestStop()
        statsJob?.cancel()
        sessionJob?.cancel()

        val rawConfig = try {
            val cleaned = ovpnBase64.replace("\\s+".toRegex(), "")
            String(Base64.getDecoder().decode(cleaned), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
        val parsed = rawConfig?.let { OvpnParser.parse(it) }
        if (rawConfig.isNullOrBlank() || parsed == null) {
            VpnRuntimeState.appendLog("Failed to parse .ovpn profile for $serverName")
            VpnRuntimeState.setStatus(
                status = VpnConnectionStatus.ERROR,
                serverId = serverId,
                serverName = serverName,
                countryShort = countryShort,
                errorMessage = "Invalid .ovpn configuration",
            )
            stopSelfCleanly()
            return
        }

        VpnRuntimeState.setStatus(
            status = VpnConnectionStatus.PREPARING,
            serverId = serverId,
            serverName = serverName,
            countryShort = countryShort,
            protocol = "${parsed.protocol.name} ${parsed.remotePort} · ${parsed.cipher}",
            tunnelIp = null,
            errorMessage = null,
        )
        VpnRuntimeState.appendLog("Starting OpenVPN 3 engine for $serverName (${parsed.protocol.name} ${parsed.remotePort})")

        sessionJob = serviceScope.launch {
            val loadResult = OpenVpn3NativeLoader.load()
            if (loadResult.isFailure) {
                val err = loadResult.exceptionOrNull()
                val msg = "Native OpenVPN library failed to load: ${err?.message ?: err?.javaClass?.simpleName}"
                VpnRuntimeState.appendLog(msg)
                VpnRuntimeState.setStatus(
                    status = VpnConnectionStatus.ERROR,
                    errorMessage = msg,
                )
                stopSelfCleanly()
                return@launch
            }

            val session = try {
                OpenVpn3Session(
                    vpnService = this@TvOpenVpnService,
                    rawOvpnConfig = rawConfig,
                    serverLabel = "$countryShort · $serverName",
                    onLog = { VpnRuntimeState.appendLog(it) },
                    onStatusChange = { status, info ->
                        when (status) {
                            VpnConnectionStatus.CONNECTED -> {
                                VpnRuntimeState.setStatus(
                                    status = VpnConnectionStatus.CONNECTED,
                                    tunnelIp = info,
                                    errorMessage = null,
                                )
                                updateNotification(
                                    getString(R.string.notification_title_connected),
                                    "$countryShort · $serverName (${info.orEmpty()})",
                                )
                                startStatsPolling()
                            }
                            VpnConnectionStatus.ERROR -> {
                                statsJob?.cancel()
                                VpnRuntimeState.setStatus(
                                    status = VpnConnectionStatus.ERROR,
                                    errorMessage = info,
                                )
                                stopSelfCleanly()
                            }
                            VpnConnectionStatus.DISCONNECTED -> {
                                statsJob?.cancel()
                                VpnRuntimeState.setStatus(
                                    status = VpnConnectionStatus.DISCONNECTED,
                                    tunnelIp = null,
                                    errorMessage = null,
                                )
                                stopSelfCleanly()
                            }
                            else -> {
                                VpnRuntimeState.setStatus(status = status)
                                updateNotification(getString(R.string.notification_title_connecting), serverName)
                            }
                        }
                    },
                )
            } catch (t: Throwable) {
                val msg = "Failed to initialize OpenVPN 3 session: ${t::class.simpleName}: ${t.message}"
                VpnRuntimeState.appendLog(msg)
                VpnRuntimeState.setStatus(
                    status = VpnConnectionStatus.ERROR,
                    errorMessage = msg,
                )
                stopSelfCleanly()
                return@launch
            }

            activeSession = session
            try {
                session.startBlocking()
            } catch (t: Throwable) {
                val msg = "OpenVPN 3 crashed: ${t::class.simpleName}: ${t.message}"
                VpnRuntimeState.appendLog(msg)
                VpnRuntimeState.setStatus(
                    status = VpnConnectionStatus.ERROR,
                    errorMessage = msg,
                )
                stopSelfCleanly()
            } finally {
                if (activeSession === session) {
                    activeSession = null
                }
            }
        }
    }

    private fun startStatsPolling() {
        statsJob?.cancel()
        statsJob = serviceScope.launch {
            while (true) {
                delay(1_000L)
                VpnRuntimeState.tickConnectedSecond()
                val current = activeSession
                if (current != null) {
                    val (tx, rx) = current.readTrafficBytes()
                    VpnRuntimeState.updateTraffic(tx, rx)
                }
            }
        }
    }

    private fun disconnectTunnel() {
        VpnRuntimeState.setStatus(status = VpnConnectionStatus.DISCONNECTING)
        VpnRuntimeState.appendLog("Disconnecting OpenVPN 3 tunnel…")
        statsJob?.cancel()
        val oldSession = activeSession
        activeSession = null
        oldSession?.requestStop()
        sessionJob?.cancel()
        sessionJob = null
        VpnRuntimeState.setStatus(
            status = VpnConnectionStatus.DISCONNECTED,
            tunnelIp = null,
            errorMessage = null,
        )
        VpnRuntimeState.appendLog("Tunnel closed")
        stopSelfCleanly()
    }

    private fun stopSelfCleanly() {
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        runCatching { stopSelf() }
    }

    override fun onRevoke() {
        disconnectTunnel()
        super.onRevoke()
    }

    override fun onDestroy() {
        activeSession?.requestStop()
        statsJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startForegroundCompat(notification: Notification): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (t: Throwable) {
            VpnRuntimeState.appendLog("startForeground failed: ${t::class.simpleName}: ${t.message}")
            false
        }
    }

    private fun updateNotification(title: String, text: String) {
        runCatching {
            val manager = getSystemService(NotificationManager::class.java)
            manager.notify(NOTIFICATION_ID, buildNotification(title, text))
        }
    }

    private fun buildNotification(title: String, text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val disconnectIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, TvOpenVpnService::class.java).apply { action = ACTION_DISCONNECT },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_vpn)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openIntent)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.notification_action_disconnect),
                disconnectIntent,
            )
            .build()
    }

    private fun ensureNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notification_channel_desc)
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    companion object {
        const val ACTION_CONNECT = "com.example.vpn.ACTION_CONNECT"
        const val ACTION_DISCONNECT = "com.example.vpn.ACTION_DISCONNECT"
        const val EXTRA_SERVER_ID = "extra_server_id"
        const val EXTRA_SERVER_NAME = "extra_server_name"
        const val EXTRA_COUNTRY_SHORT = "extra_country_short"
        const val EXTRA_OVPN_BASE64 = "extra_ovpn_base64"

        private const val CHANNEL_ID = "tvshield_vpn_channel"
        private const val NOTIFICATION_ID = 4096

        fun startConnect(
            context: Context,
            serverId: String,
            serverName: String,
            countryShort: String,
            ovpnBase64: String,
        ) {
            val intent = Intent(context, TvOpenVpnService::class.java).apply {
                action = ACTION_CONNECT
                putExtra(EXTRA_SERVER_ID, serverId)
                putExtra(EXTRA_SERVER_NAME, serverName)
                putExtra(EXTRA_COUNTRY_SHORT, countryShort)
                putExtra(EXTRA_OVPN_BASE64, ovpnBase64)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, TvOpenVpnService::class.java).apply {
                action = ACTION_DISCONNECT
            }
            context.startService(intent)
        }
    }
}
