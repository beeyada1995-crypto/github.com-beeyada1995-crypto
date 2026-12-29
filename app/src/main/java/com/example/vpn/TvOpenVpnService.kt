package com.example.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.R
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

enum class VpnConnectionStatus {
    DISCONNECTED,
    PREPARING,
    CONNECTING,
    HANDSHAKING,
    CONNECTED,
    DISCONNECTING,
    ERROR,
}

data class VpnConnectCandidate(
    val serverId: String,
    val serverName: String,
    val countryShort: String,
    val ovpnBase64: String,
)

/**
 * In-memory failover queue so switching or auto-retrying relays never hits
 * Android's Binder Intent size limit (~1MB). Also tracks recently failed
 * relays so repeated Connect taps skip dead servers first.
 */
object VpnFailoverQueue {
    private const val FAILED_COOLDOWN_MS = 3 * 60 * 1_000L

    @Volatile
    private var candidates: List<VpnConnectCandidate> = emptyList()
    private val failedTimestamps = ConcurrentHashMap<String, Long>()

    fun setCandidates(items: List<VpnConnectCandidate>) {
        candidates = items.take(6)
    }

    fun consumeCandidatesOrFallback(primary: VpnConnectCandidate): List<VpnConnectCandidate> {
        val current = candidates
        candidates = emptyList()
        return if (current.isNotEmpty() && current.first().serverId == primary.serverId) {
            current
        } else {
            listOf(primary)
        }
    }

    fun markFailed(serverId: String) {
        failedTimestamps[serverId] = System.currentTimeMillis()
    }

    fun clearFailed(serverId: String) {
        failedTimestamps.remove(serverId)
    }

    fun isRecentlyFailed(serverId: String): Boolean {
        val ts = failedTimestamps[serverId] ?: return false
        if (System.currentTimeMillis() - ts > FAILED_COOLDOWN_MS) {
            failedTimestamps.remove(serverId)
            return false
        }
        return true
    }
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
    private val attemptSeq = AtomicLong(0L)
    private val sessionMutex = Mutex()
    private var orchestratorJob: Job? = null
    private var statsJob: Job? = null

    @Volatile
    private var activeSession: OpenVpn3Session? = null

    @Volatile
    private var activeSessionDone: CountDownLatch? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        VpnRuntimeState.initCrashPersistence(applicationContext)
        ensureNotificationChannel()

        when (intent?.action) {
            ACTION_DISCONNECT -> {
                disconnectTunnel()
                return START_NOT_STICKY
            }
            ACTION_CONNECT -> {
                val primary = VpnConnectCandidate(
                    serverId = intent.getStringExtra(EXTRA_SERVER_ID).orEmpty(),
                    serverName = intent.getStringExtra(EXTRA_SERVER_NAME).orEmpty(),
                    countryShort = intent.getStringExtra(EXTRA_COUNTRY_SHORT).orEmpty(),
                    ovpnBase64 = intent.getStringExtra(EXTRA_OVPN_BASE64).orEmpty(),
                )
                val queue = VpnFailoverQueue.consumeCandidatesOrFallback(primary)

                val fgOk = startForegroundCompat(
                    buildNotification(getString(R.string.notification_title_connecting), primary.serverName)
                )
                if (!fgOk) {
                    VpnRuntimeState.setStatus(
                        status = VpnConnectionStatus.ERROR,
                        serverId = primary.serverId,
                        serverName = primary.serverName,
                        countryShort = primary.countryShort,
                        errorMessage = "Could not start foreground VPN service",
                    )
                    stopSelf()
                    return START_NOT_STICKY
                }
                connectQueue(queue)
            }
        }
        return START_NOT_STICKY
    }

    /**
     * Serializes all native OpenVPN 3 sessions behind [sessionMutex] and guards
     * callbacks by [attemptSeq], preventing concurrent libovpn3.so access,
     * use-after-free SIGSEGV crashes, and stale DISCONNECTED events when switching servers.
     */
    private fun connectQueue(queue: List<VpnConnectCandidate>) {
        val myAttemptId = attemptSeq.incrementAndGet()
        statsJob?.cancel()
        val sessionToStop = activeSession
        orchestratorJob?.cancel()

        val first = queue.firstOrNull() ?: run {
            stopSelfCleanly()
            return
        }
        VpnRuntimeState.setStatus(
            status = VpnConnectionStatus.PREPARING,
            serverId = first.serverId,
            serverName = first.serverName,
            countryShort = first.countryShort,
            tunnelIp = null,
            errorMessage = null,
        )

        orchestratorJob = serviceScope.launch {
            sessionToStop?.requestStop()
            sessionMutex.withLock {
                if (myAttemptId != attemptSeq.get()) return@withLock

                // Wait for any previous native OpenVPN 3 thread to fully exit before starting a new one.
                awaitActiveSessionExit()
                if (myAttemptId != attemptSeq.get()) return@withLock

                val loadResult = OpenVpn3NativeLoader.load()
                if (loadResult.isFailure) {
                    val err = loadResult.exceptionOrNull()
                    val msg = "Native OpenVPN library failed to load: ${err?.message ?: err?.javaClass?.simpleName}"
                    VpnRuntimeState.appendLog(msg)
                    VpnRuntimeState.setStatus(status = VpnConnectionStatus.ERROR, errorMessage = msg)
                    stopSelfCleanly()
                    return@withLock
                }

                var lastError: String? = null
                for ((index, candidate) in queue.withIndex()) {
                    if (myAttemptId != attemptSeq.get()) return@withLock

                    val outcome = runSingleCandidate(
                        attemptId = myAttemptId,
                        candidate = candidate,
                        attemptIndex = index + 1,
                        totalAttempts = queue.size,
                    )

                    if (myAttemptId != attemptSeq.get()) return@withLock

                    if (outcome.connectedAtLeastOnce) {
                        // Session connected and later ended normally (or user disconnected).
                        if (outcome.errorMessage != null) {
                            VpnRuntimeState.setStatus(
                                status = VpnConnectionStatus.ERROR,
                                errorMessage = outcome.errorMessage,
                            )
                        } else {
                            VpnRuntimeState.setStatus(
                                status = VpnConnectionStatus.DISCONNECTED,
                                tunnelIp = null,
                                errorMessage = null,
                            )
                        }
                        stopSelfCleanly()
                        return@withLock
                    }

                    lastError = outcome.errorMessage ?: "Connection failed"
                    VpnFailoverQueue.markFailed(candidate.serverId)

                    val hasNext = index < queue.lastIndex
                    if (hasNext) {
                        val next = queue[index + 1]
                        VpnRuntimeState.appendLog(
                            "Relay ${candidate.serverName} failed ($lastError) → trying ${next.serverName} (${index + 2}/${queue.size})…"
                        )
                        delay(350L)
                    }
                }

                if (myAttemptId == attemptSeq.get()) {
                    statsJob?.cancel()
                    VpnRuntimeState.setStatus(
                        status = VpnConnectionStatus.ERROR,
                        errorMessage = lastError ?: "No reachable OpenVPN relay found",
                    )
                    stopSelfCleanly()
                }
            }
        }
    }

    private data class CandidateOutcome(
        val connectedAtLeastOnce: Boolean,
        val errorMessage: String?,
    )

    private fun runSingleCandidate(
        attemptId: Long,
        candidate: VpnConnectCandidate,
        attemptIndex: Int,
        totalAttempts: Int,
    ): CandidateOutcome {
        val rawConfig = try {
            val cleaned = candidate.ovpnBase64.replace("\\s+".toRegex(), "")
            String(Base64.getDecoder().decode(cleaned), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
        val parsed = rawConfig?.let { OvpnParser.parse(it) }
        if (rawConfig.isNullOrBlank() || parsed == null) {
            VpnRuntimeState.appendLog("Invalid .ovpn profile for ${candidate.serverName}")
            return CandidateOutcome(connectedAtLeastOnce = false, errorMessage = "Invalid .ovpn configuration")
        }

        VpnRuntimeState.setStatus(
            status = VpnConnectionStatus.PREPARING,
            serverId = candidate.serverId,
            serverName = candidate.serverName,
            countryShort = candidate.countryShort,
            protocol = "${parsed.protocol.name} ${parsed.remotePort} · ${parsed.cipher}",
            tunnelIp = null,
            errorMessage = null,
        )
        updateNotification(
            getString(R.string.notification_title_connecting),
            "${candidate.countryShort} · ${candidate.serverName} ($attemptIndex/$totalAttempts)",
        )
        VpnRuntimeState.appendLog(
            "Starting OpenVPN 3 [$attemptIndex/$totalAttempts] for ${candidate.serverName} (${parsed.protocol.name} ${parsed.remotePort})"
        )

        var everConnected = false
        var candidateError: String? = null

        val session = try {
            OpenVpn3Session(
                vpnService = this@TvOpenVpnService,
                rawOvpnConfig = rawConfig,
                serverLabel = "${candidate.countryShort} · ${candidate.serverName}",
                onLog = { msg ->
                    if (attemptId == attemptSeq.get()) {
                        VpnRuntimeState.appendLog(msg)
                    }
                },
                onStatusChange = { status, info ->
                    if (attemptId != attemptSeq.get()) return@OpenVpn3Session
                    when (status) {
                        VpnConnectionStatus.CONNECTED -> {
                            everConnected = true
                            VpnFailoverQueue.clearFailed(candidate.serverId)
                            VpnRuntimeState.setStatus(
                                status = VpnConnectionStatus.CONNECTED,
                                serverId = candidate.serverId,
                                serverName = candidate.serverName,
                                countryShort = candidate.countryShort,
                                protocol = "${parsed.protocol.name} ${parsed.remotePort} · ${parsed.cipher}",
                                tunnelIp = info,
                                errorMessage = null,
                            )
                            updateNotification(
                                getString(R.string.notification_title_connected),
                                "${candidate.countryShort} · ${candidate.serverName} (${info.orEmpty()})",
                            )
                            startStatsPolling(attemptId)
                        }
                        VpnConnectionStatus.ERROR -> {
                            statsJob?.cancel()
                            candidateError = info
                        }
                        VpnConnectionStatus.DISCONNECTED -> {
                            statsJob?.cancel()
                        }
                        else -> {
                            VpnRuntimeState.setStatus(
                                status = status,
                                serverId = candidate.serverId,
                                serverName = candidate.serverName,
                                countryShort = candidate.countryShort,
                                protocol = "${parsed.protocol.name} ${parsed.remotePort} · ${parsed.cipher}",
                            )
                        }
                    }
                },
            )
        } catch (t: Throwable) {
            val msg = "Init failed: ${t::class.simpleName}: ${t.message}"
            VpnRuntimeState.appendLog(msg)
            return CandidateOutcome(connectedAtLeastOnce = false, errorMessage = msg)
        }

        val doneLatch = CountDownLatch(1)
        activeSession = session
        activeSessionDone = doneLatch

        val worker = Thread(
            {
                try {
                    session.startBlocking()
                } catch (t: Throwable) {
                    candidateError = "${t::class.simpleName}: ${t.message}"
                    if (attemptId == attemptSeq.get()) {
                        VpnRuntimeState.appendLog("OpenVPN 3 crashed: $candidateError")
                    }
                } finally {
                    if (activeSession === session) {
                        activeSession = null
                    }
                    doneLatch.countDown()
                }
            },
            "ovpn3-session-$attemptId-$attemptIndex",
        ).apply { isDaemon = true }

        worker.start()

        // Block inside the orchestrator until this candidate's native loop exits.
        // If a new server is requested, attemptSeq increments and requestStop() unblocks it.
        while (!doneLatch.await(300L, TimeUnit.MILLISECONDS)) {
            if (attemptId != attemptSeq.get()) {
                session.requestStop()
                doneLatch.await(3_500L, TimeUnit.MILLISECONDS)
                break
            }
        }

        statsJob?.cancel()
        if (activeSessionDone === doneLatch) {
            activeSessionDone = null
        }

        return CandidateOutcome(
            connectedAtLeastOnce = everConnected,
            errorMessage = candidateError,
        )
    }

    private fun awaitActiveSessionExit() {
        val oldSession = activeSession
        val oldLatch = activeSessionDone
        if (oldSession != null) {
            oldSession.requestStop()
        }
        if (oldLatch != null) {
            runCatching { oldLatch.await(3_500L, TimeUnit.MILLISECONDS) }
        }
        activeSession = null
        activeSessionDone = null
    }

    private fun startStatsPolling(attemptId: Long) {
        statsJob?.cancel()
        statsJob = serviceScope.launch {
            while (attemptId == attemptSeq.get()) {
                delay(1_000L)
                if (attemptId != attemptSeq.get()) break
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
        attemptSeq.incrementAndGet()
        VpnRuntimeState.setStatus(status = VpnConnectionStatus.DISCONNECTING)
        VpnRuntimeState.appendLog("Disconnecting OpenVPN 3 tunnel…")
        statsJob?.cancel()
        val oldSession = activeSession
        orchestratorJob?.cancel()
        orchestratorJob = null
        serviceScope.launch {
            oldSession?.requestStop()
            sessionMutex.withLock {
                awaitActiveSessionExit()
            }
            VpnRuntimeState.setStatus(
                status = VpnConnectionStatus.DISCONNECTED,
                tunnelIp = null,
                errorMessage = null,
            )
            VpnRuntimeState.appendLog("Tunnel closed")
            stopSelfCleanly()
        }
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
        attemptSeq.incrementAndGet()
        val oldSession = activeSession
        if (oldSession != null) {
            Thread({ oldSession.requestStop() }, "ovpn3-destroy-stop").apply {
                isDaemon = true
                start()
            }
        }
        statsJob?.cancel()
        orchestratorJob?.cancel()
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
            failoverCandidates: List<VpnConnectCandidate> = emptyList(),
        ) {
            if (failoverCandidates.isNotEmpty()) {
                VpnFailoverQueue.setCandidates(failoverCandidates)
            }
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
