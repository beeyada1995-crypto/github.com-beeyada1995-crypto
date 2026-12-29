package com.example.vpn

import android.net.VpnService
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.TreeMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult

data class PushConfig(
    val localIp: String = "10.8.0.2",
    val subnetMask: String = "255.255.255.0",
    val gateway: String? = null,
    val dnsServers: List<String> = listOf("1.1.1.1", "8.8.8.8"),
    val routes: List<Pair<String, String>> = emptyList(),
    val redirectGateway: Boolean = true,
    val cipher: String? = null,
    val peerId: Int? = null,
    val pingIntervalSec: Int = 10,
)

/**
 * Pure-Kotlin OpenVPN v2 protocol session supporting:
 * - Control channel hard reset (V2), ordered reassembly queue, and reliable ACK framing
 * - Forced TLSv1.2 handshake via SSLEngine (required for OpenVPN KeyMethod2 / SoftEther VPNGate)
 * - Persistent TLS receive buffer so trailing records after ServerFinished are never dropped
 * - Key Method 2 key exchange & PRF derivation
 * - PUSH_REQUEST / PUSH_REPLY configuration parsing
 * - Bidirectional P_DATA_V1/P_DATA_V2 TUN forwarding
 */
class OpenVpnProtocolSession(
    private val vpnService: VpnService,
    private val profile: OvpnProfile,
    private val username: String = "vpn",
    private val password: String = "vpn",
    private val onLog: (String) -> Unit,
    private val onStatusChange: (VpnConnectionStatus, String?) -> Unit,
    private val onTrafficUpdate: (txBytes: Long, rxBytes: Long) -> Unit,
) {
    private val running = AtomicBoolean(false)
    private val random = SecureRandom()
    private val localSessionId = ByteArray(8).also { random.nextBytes(it) }
    private var remoteSessionId: ByteArray? = null

    private var txMsgId = 0
    private var expectedRxMsgId = 0
    private val pendingAcks = mutableListOf<Int>()
    private val rxPacketQueue = TreeMap<Int, ByteArray>()
    private var tlsRxNetBuf: ByteBuffer = ByteBuffer.allocate(32_768).apply { flip() }

    private var transport: OpenVpnTransport? = null
    private var tunInterface: ParcelFileDescriptor? = null
    private var tunTxJob: Job? = null
    private var keepaliveJob: Job? = null

    private var txBytes = 0L
    private var rxBytes = 0L

    fun startBlocking(scope: CoroutineScope) {
        if (!running.compareAndSet(false, true)) return

        try {
            if (profile.hasTlsCryptOrAuth) {
                onLog("Note: Profile contains tls-auth/tls-crypt block; attempting standard TLS control channel.")
            }

            onStatusChange(VpnConnectionStatus.CONNECTING, null)
            onLog("Connecting ${profile.protocol.name} -> ${profile.remoteHost}:${profile.remotePort}")

            val activeTransport = OpenVpnTransport(
                vpnService = vpnService,
                host = profile.remoteHost,
                port = profile.remotePort,
                protocol = profile.protocol,
                onLog = onLog,
            )
            transport = activeTransport
            activeTransport.connect(timeoutMs = 10_000)
            activeTransport.setReadTimeout(2_500)

            // Step 1: Hard reset handshake
            performHardReset(activeTransport)
            onStatusChange(VpnConnectionStatus.HANDSHAKING, null)
            onLog("Control channel established (SID ${localSessionId.toHex().take(8)})")

            // Step 2: Force TLSv1.2 so OpenVPN/SoftEther uses classic KeyMethod2 (not TLS 1.3 EKM)
            val sslContext = OpenVpnTlsContext.create(profile)
            val sslEngine = sslContext.createSSLEngine(profile.remoteHost, profile.remotePort).apply {
                useClientMode = true
                enabledProtocols = if (supportedProtocols.contains("TLSv1.2")) {
                    arrayOf("TLSv1.2")
                } else {
                    supportedProtocols
                }
            }
            tlsRxNetBuf = ByteBuffer.allocate(sslEngine.session.packetBufferSize.coerceAtLeast(16_384) * 2)
            tlsRxNetBuf.flip()

            performTlsHandshake(activeTransport, sslEngine)
            onLog("TLS handshake complete (${sslEngine.session.protocol} · ${sslEngine.session.cipherSuite})")

            // Step 3: Key Method 2 exchange
            val clientRandom1 = ByteArray(32).also { random.nextBytes(it) }
            val clientRandom2 = ByteArray(32).also { random.nextBytes(it) }
            val preMaster = ByteArray(48).also { random.nextBytes(it) }
            val clientOptions = buildClientOptions()

            val km2Bytes = buildKeyMethod2Packet(preMaster, clientRandom1, clientRandom2, clientOptions)
            sendTlsAppData(activeTransport, sslEngine, km2Bytes)
            onLog("Sent KeyMethod2 (${km2Bytes.size} B), awaiting server reply…")

            val serverKm2 = readTlsAppData(activeTransport, sslEngine, timeoutMs = 15_000, label = "KeyMethod2")
                ?: error("Timed out waiting for server KeyMethod2 response (rxQueue=${rxPacketQueue.keys}, expId=$expectedRxMsgId, buf=${tlsRxNetBuf.remaining()}B)")
            val (serverRandom1, serverRandom2, serverOptions) = parseServerKeyMethod2(serverKm2)
            onLog("KeyMethod2 exchanged (${serverOptions.take(72)})")

            // Step 4: PUSH_REQUEST / PUSH_REPLY
            sendTlsAppData(activeTransport, sslEngine, "PUSH_REQUEST\u0000".toByteArray(Charsets.US_ASCII))
            onLog("Sent PUSH_REQUEST, awaiting config…")
            var pushConfig: PushConfig? = null
            val pushDeadline = System.currentTimeMillis() + 15_000
            var pushAttempt = 1
            while (running.get() && System.currentTimeMillis() < pushDeadline && pushConfig == null) {
                val msg = readTlsAppData(activeTransport, sslEngine, timeoutMs = 4_000, label = "PUSH")
                if (msg == null) {
                    if (pushAttempt < 3) {
                        pushAttempt++
                        runCatching {
                            sendTlsAppData(activeTransport, sslEngine, "PUSH_REQUEST\u0000".toByteArray(Charsets.US_ASCII))
                        }
                    }
                    continue
                }
                val segments = String(msg, Charsets.US_ASCII).split('\u0000').filter { it.isNotBlank() }
                for (text in segments) {
                    if (text.startsWith("AUTH_FAILED")) {
                        error("Server rejected credentials: $text")
                    }
                    if (text.contains("PUSH_REPLY")) {
                        pushConfig = parsePushReply(text)
                        onLog("PUSH_REPLY received -> IP ${pushConfig.localIp}, cipher ${pushConfig.cipher ?: profile.cipher}")
                        break
                    }
                }
            }
            val config = pushConfig ?: error("Did not receive PUSH_REPLY from relay")

            val effectiveCipher = (config.cipher ?: profile.cipher).uppercase()
            if (effectiveCipher.contains("BF-CBC") || effectiveCipher.contains("CHACHA")) {
                error("Cipher $effectiveCipher not supported by embedded engine. Choose an AES relay.")
            }

            val rSid = remoteSessionId ?: error("Missing remote session ID")
            val keyMaterial = OpenVpnCrypto.deriveKeyMaterial(
                cipherName = effectiveCipher,
                authName = profile.auth,
                preMaster = preMaster,
                clientRandom1 = clientRandom1,
                clientRandom2 = clientRandom2,
                serverRandom1 = serverRandom1,
                serverRandom2 = serverRandom2,
                clientSessionId = localSessionId,
                serverSessionId = rSid,
            )
            val crypto = OpenVpnCrypto(keyMaterial, peerId = config.peerId)

            // Step 5: Configure Android TUN interface
            val pfd = establishTun(config) ?: error("VpnService.Builder.establish() returned null")
            tunInterface = pfd
            activeTransport.setReadTimeout(2_000)

            onStatusChange(VpnConnectionStatus.CONNECTED, config.localIp)
            onLog("TUN interface active (${config.localIp}) · DNS ${config.dnsServers.joinToString(", ")}")

            // Step 6: Bidirectional packet forwarding
            val tunIn = FileInputStream(pfd.fileDescriptor)
            val tunOut = FileOutputStream(pfd.fileDescriptor)

            tunTxJob = scope.launch(Dispatchers.IO) {
                val readBuf = ByteArray(2048)
                while (isActive && running.get()) {
                    try {
                        val len = tunIn.read(readBuf)
                        if (len > 0) {
                            val ipPacket = readBuf.copyOfRange(0, len)
                            val enc = crypto.encryptDataPacket(ipPacket)
                            activeTransport.sendPacket(enc)
                            txBytes += len
                            onTrafficUpdate(txBytes, rxBytes)
                        }
                    } catch (_: Exception) {
                        if (running.get()) break
                    }
                }
            }

            keepaliveJob = scope.launch(Dispatchers.IO) {
                val intervalMs = (config.pingIntervalSec.coerceIn(5, 30)) * 1000L
                while (isActive && running.get()) {
                    delay(intervalMs)
                    runCatching {
                        val pingPkt = crypto.encryptDataPacket(OpenVpnCrypto.PING_PAYLOAD)
                        activeTransport.sendPacket(pingPkt)
                    }
                }
            }

            while (running.get()) {
                val raw = try {
                    activeTransport.receivePacket()
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: EOFException) {
                    error("Relay closed the TCP connection")
                }
                if (raw == null || raw.isEmpty()) continue
                val opcode = (raw[0].toInt() and 0xFF) ushr 3
                when (opcode) {
                    OpenVpnOpcodes.P_DATA_V1, OpenVpnOpcodes.P_DATA_V2 -> {
                        val decrypted = crypto.decryptDataPacket(raw) ?: continue
                        if (decrypted.contentEquals(OpenVpnCrypto.PING_PAYLOAD)) continue
                        if (decrypted.isNotEmpty()) {
                            runCatching {
                                tunOut.write(decrypted)
                                rxBytes += decrypted.size
                                onTrafficUpdate(txBytes, rxBytes)
                            }
                        }
                    }
                    OpenVpnOpcodes.P_CONTROL_V1 -> {
                        handleControlPacket(activeTransport, raw)
                    }
                    OpenVpnOpcodes.P_ACK_V1 -> {
                        // Acknowledged
                    }
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                val msg = when {
                    e is java.net.PortUnreachableException ->
                        "UDP port unreachable (${profile.remotePort}). Try a TCP relay or another server."
                    else -> e.message ?: e::class.simpleName ?: "Unknown OpenVPN error"
                }
                onLog("Engine error: $msg")
                onStatusChange(VpnConnectionStatus.ERROR, msg)
            }
        } finally {
            stop()
        }
    }

    fun stop() {
        running.set(false)
        tunTxJob?.cancel()
        keepaliveJob?.cancel()
        tunTxJob = null
        keepaliveJob = null
        runCatching { tunInterface?.close() }
        tunInterface = null
        transport?.close()
        transport = null
    }

    private fun establishTun(config: PushConfig): ParcelFileDescriptor? {
        val builder = vpnService.Builder()
            .setSession("TVShield VPN (${profile.remoteHost})")
            .setMtu(1500)

        val prefixLen = maskToPrefixLength(config.subnetMask)
        builder.addAddress(config.localIp, prefixLen)

        if (config.redirectGateway || config.routes.isEmpty()) {
            builder.addRoute("0.0.0.0", 0)
        } else {
            for ((dest, mask) in config.routes) {
                runCatching {
                    builder.addRoute(dest, maskToPrefixLength(mask))
                }
            }
        }

        for (dns in config.dnsServers.ifEmpty { listOf("1.1.1.1", "8.8.8.8") }) {
            runCatching { builder.addDnsServer(dns) }
        }
        return builder.establish()
    }

    private fun performHardReset(transport: OpenVpnTransport) {
        val resetPkt = buildControlPacket(
            opcode = OpenVpnOpcodes.P_CONTROL_HARD_RESET_CLIENT_V2,
            acks = emptyList(),
            msgId = txMsgId++,
            payload = ByteArray(0),
        )
        repeat(4) { attempt ->
            transport.sendPacket(resetPkt)
            val deadline = System.currentTimeMillis() + 2_500
            while (running.get() && System.currentTimeMillis() < deadline) {
                val pkt = try {
                    transport.receivePacket()
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: EOFException) {
                    error("Relay closed connection during reset handshake")
                } ?: continue
                val opcode = (pkt[0].toInt() and 0xFF) ushr 3
                if (opcode == OpenVpnOpcodes.P_CONTROL_HARD_RESET_SERVER_V2 ||
                    opcode == OpenVpnOpcodes.P_CONTROL_HARD_RESET_SERVER_V1
                ) {
                    val parsed = parseControlPacket(pkt) ?: continue
                    remoteSessionId = parsed.sessionId
                    expectedRxMsgId = (parsed.msgId ?: 0) + 1
                    queueAck(parsed.msgId ?: 0)
                    flushAcks(transport)
                    return
                }
            }
            if (attempt < 3) onLog("Retrying control reset (${attempt + 2}/4)…")
        }
        error("No response to OpenVPN hard reset from ${profile.remoteHost}:${profile.remotePort}")
    }

    private fun performTlsHandshake(transport: OpenVpnTransport, engine: SSLEngine) {
        engine.beginHandshake()
        val appBufSize = engine.session.applicationBufferSize.coerceAtLeast(16_384)
        val netBufSize = engine.session.packetBufferSize.coerceAtLeast(16_384)
        val emptyBuf = ByteBuffer.allocate(0)

        val deadline = System.currentTimeMillis() + 18_000
        while (running.get() && System.currentTimeMillis() < deadline) {
            when (engine.handshakeStatus) {
                SSLEngineResult.HandshakeStatus.FINISHED,
                SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING -> {
                    flushAcks(transport)
                    return
                }

                SSLEngineResult.HandshakeStatus.NEED_TASK -> {
                    var task = engine.delegatedTask
                    while (task != null) {
                        task.run()
                        task = engine.delegatedTask
                    }
                }

                SSLEngineResult.HandshakeStatus.NEED_WRAP -> {
                    val outNet = ByteBuffer.allocate(netBufSize)
                    val res = engine.wrap(emptyBuf, outNet)
                    if (res.bytesProduced() > 0) {
                        outNet.flip()
                        val data = ByteArray(outNet.remaining())
                        outNet.get(data)
                        sendControlPayload(transport, data)
                    }
                }

                SSLEngineResult.HandshakeStatus.NEED_UNWRAP -> {
                    val outApp = ByteBuffer.allocate(appBufSize)
                    val res = engine.unwrap(tlsRxNetBuf, outApp)
                    if (res.status == SSLEngineResult.Status.CLOSED) {
                        error("Server closed TLS connection during handshake")
                    }
                    if (res.status == SSLEngineResult.Status.BUFFER_UNDERFLOW) {
                        val incoming = receiveNextControlPayload(transport, 3_000) ?: continue
                        tlsRxNetBuf = appendToBuffer(tlsRxNetBuf, incoming)
                    }
                }

                else -> Unit
            }
        }
        error("TLS handshake timed out")
    }

    private fun sendTlsAppData(transport: OpenVpnTransport, engine: SSLEngine, plain: ByteArray) {
        val src = ByteBuffer.wrap(plain)
        val outNet = ByteBuffer.allocate(engine.session.packetBufferSize + plain.size + 256)
        while (src.hasRemaining()) {
            outNet.clear()
            val res = engine.wrap(src, outNet)
            if (res.status == SSLEngineResult.Status.CLOSED) {
                error("TLS engine closed while sending control data")
            }
            outNet.flip()
            if (outNet.hasRemaining()) {
                val data = ByteArray(outNet.remaining())
                outNet.get(data)
                sendControlPayload(transport, data)
            }
        }
    }

    private fun readTlsAppData(
        transport: OpenVpnTransport,
        engine: SSLEngine,
        timeoutMs: Long,
        label: String = "TLS",
    ): ByteArray? {
        val deadline = System.currentTimeMillis() + timeoutMs
        val appBuf = ByteBuffer.allocate(engine.session.applicationBufferSize.coerceAtLeast(16_384) * 2)
        val emptyBuf = ByteBuffer.allocate(0)
        val netOutBuf = ByteBuffer.allocate(engine.session.packetBufferSize.coerceAtLeast(16_384))
        var rxPackets = 0

        while (running.get() && System.currentTimeMillis() < deadline) {
            // Drain any already-buffered TLS records BEFORE waiting on the socket
            while (tlsRxNetBuf.hasRemaining()) {
                appBuf.clear()
                val res = engine.unwrap(tlsRxNetBuf, appBuf)
                if (res.handshakeStatus == SSLEngineResult.HandshakeStatus.NEED_TASK) {
                    var task = engine.delegatedTask
                    while (task != null) {
                        task.run()
                        task = engine.delegatedTask
                    }
                } else if (res.handshakeStatus == SSLEngineResult.HandshakeStatus.NEED_WRAP) {
                    netOutBuf.clear()
                    val wrapRes = engine.wrap(emptyBuf, netOutBuf)
                    if (wrapRes.bytesProduced() > 0) {
                        netOutBuf.flip()
                        val data = ByteArray(netOutBuf.remaining())
                        netOutBuf.get(data)
                        sendControlPayload(transport, data)
                    }
                }
                if (res.bytesProduced() > 0) {
                    appBuf.flip()
                    val out = ByteArray(appBuf.remaining())
                    appBuf.get(out)
                    return out
                }
                if (res.status == SSLEngineResult.Status.CLOSED) {
                    error("Server closed TLS channel")
                }
                if (res.status == SSLEngineResult.Status.BUFFER_UNDERFLOW) {
                    break
                }
            }

            val chunk = receiveNextControlPayload(transport, 2_000)
            if (chunk == null) continue
            rxPackets++
            if (rxPackets <= 3) {
                onLog("RX[$label] ${chunk.size}B (exp=$expectedRxMsgId, queue=${rxPacketQueue.keys})")
            }
            tlsRxNetBuf = appendToBuffer(tlsRxNetBuf, chunk)
        }
        onLog("RX[$label] timeout after $rxPackets chunk(s), buf=${tlsRxNetBuf.remaining()}B")
        return null
    }

    private fun appendToBuffer(existing: ByteBuffer, incoming: ByteArray): ByteBuffer {
        val needed = existing.remaining() + incoming.size
        val target = if (needed > existing.capacity()) {
            ByteBuffer.allocate(maxOf(needed, existing.capacity() * 2)).also {
                it.put(existing)
            }
        } else {
            existing.compact()
            existing
        }
        target.put(incoming)
        target.flip()
        return target
    }

    private fun sendControlPayload(transport: OpenVpnTransport, payload: ByteArray) {
        val maxChunk = if (profile.protocol == VpnProtocol.TCP) 1400 else 1100
        var offset = 0
        while (offset < payload.size) {
            val end = (offset + maxChunk).coerceAtMost(payload.size)
            val chunk = payload.copyOfRange(offset, end)
            val acks = takePendingAcks(maxCount = 4)
            val pkt = buildControlPacket(
                opcode = OpenVpnOpcodes.P_CONTROL_V1,
                acks = acks,
                msgId = txMsgId++,
                payload = chunk,
            )
            transport.sendPacket(pkt)
            offset = end
        }
        flushAcks(transport)
    }

    private fun receiveNextControlPayload(transport: OpenVpnTransport, timeoutMs: Long): ByteArray? {
        // First emit any queued in-order packet already received
        popOrderedPayload()?.let { return it }

        val deadline = System.currentTimeMillis() + timeoutMs
        while (running.get() && System.currentTimeMillis() < deadline) {
            val pkt = try {
                transport.receivePacket()
            } catch (_: SocketTimeoutException) {
                return null
            } catch (_: EOFException) {
                error("Relay closed TCP connection during control exchange")
            } ?: return null
            val payload = handleControlPacket(transport, pkt)
            if (payload != null && payload.isNotEmpty()) return payload
        }
        return null
    }

    private fun handleControlPacket(transport: OpenVpnTransport, pkt: ByteArray): ByteArray? {
        if (pkt.isEmpty()) return null
        val opcode = (pkt[0].toInt() and 0xFF) ushr 3
        if (opcode == OpenVpnOpcodes.P_ACK_V1) {
            return null
        }
        if (opcode == OpenVpnOpcodes.P_CONTROL_HARD_RESET_SERVER_V2 ||
            opcode == OpenVpnOpcodes.P_CONTROL_HARD_RESET_SERVER_V1
        ) {
            val parsed = parseControlPacket(pkt) ?: return null
            parsed.msgId?.let { queueAck(it) }
            flushAcks(transport)
            return null
        }
        if (opcode != OpenVpnOpcodes.P_CONTROL_V1) {
            onLog("RX non-control opcode=$opcode len=${pkt.size}")
            return null
        }

        val parsed = parseControlPacket(pkt) ?: return null
        val msgId = parsed.msgId ?: return null
        // Always ACK every received message ID (even duplicates)
        queueAck(msgId)
        flushAcks(transport)

        if (msgId >= expectedRxMsgId && !rxPacketQueue.containsKey(msgId)) {
            rxPacketQueue[msgId] = parsed.payload
        }
        return popOrderedPayload()
    }

    private fun popOrderedPayload(): ByteArray? {
        val out = ByteArrayOutputStream()
        while (rxPacketQueue.containsKey(expectedRxMsgId)) {
            val chunk = rxPacketQueue.remove(expectedRxMsgId) ?: break
            expectedRxMsgId++
            out.write(chunk)
        }
        return out.toByteArray().takeIf { it.isNotEmpty() }
    }

    private fun queueAck(msgId: Int) {
        synchronized(pendingAcks) {
            if (!pendingAcks.contains(msgId)) pendingAcks.add(msgId)
        }
    }

    private fun takePendingAcks(maxCount: Int): List<Int> {
        synchronized(pendingAcks) {
            if (pendingAcks.isEmpty()) return emptyList()
            val count = pendingAcks.size.coerceAtMost(maxCount)
            val slice = pendingAcks.subList(0, count).toList()
            pendingAcks.subList(0, count).clear()
            return slice
        }
    }

    private fun flushAcks(transport: OpenVpnTransport) {
        val rSid = remoteSessionId ?: return
        while (true) {
            val acks = takePendingAcks(maxCount = 4)
            if (acks.isEmpty()) return
            val buf = ByteArrayOutputStream()
            buf.write((OpenVpnOpcodes.P_ACK_V1 shl 3) and 0xFF)
            buf.write(localSessionId)
            buf.write(acks.size)
            val idBuf = ByteBuffer.allocate(4)
            acks.forEach { id ->
                idBuf.clear()
                idBuf.putInt(id)
                buf.write(idBuf.array())
            }
            buf.write(rSid)
            runCatching { transport.sendPacket(buf.toByteArray()) }
        }
    }

    private fun buildControlPacket(
        opcode: Int,
        acks: List<Int>,
        msgId: Int,
        payload: ByteArray,
    ): ByteArray {
        val buf = ByteArrayOutputStream()
        buf.write((opcode shl 3) and 0xFF)
        buf.write(localSessionId)
        buf.write(acks.size)
        val intBuf = ByteBuffer.allocate(4)
        acks.forEach { id ->
            intBuf.clear()
            intBuf.putInt(id)
            buf.write(intBuf.array())
        }
        if (acks.isNotEmpty() && remoteSessionId != null) {
            buf.write(remoteSessionId!!)
        }
        intBuf.clear()
        intBuf.putInt(msgId)
        buf.write(intBuf.array())
        buf.write(payload)
        return buf.toByteArray()
    }

    private data class ParsedControlPacket(
        val sessionId: ByteArray,
        val msgId: Int?,
        val payload: ByteArray,
    )

    private fun parseControlPacket(pkt: ByteArray): ParsedControlPacket? {
        if (pkt.size < 10) return null
        val opcode = (pkt[0].toInt() and 0xFF) ushr 3
        val sid = pkt.copyOfRange(1, 9)
        var offset = 9
        val ackCount = pkt[offset++].toInt() and 0xFF
        val ackBytes = ackCount * 4
        if (offset + ackBytes > pkt.size) return null
        offset += ackBytes
        if (ackCount > 0) {
            if (offset + 8 > pkt.size) return null
            offset += 8
        }
        if (opcode == OpenVpnOpcodes.P_ACK_V1) {
            return ParsedControlPacket(sid, null, ByteArray(0))
        }
        if (offset + 4 > pkt.size) return null
        val msgId = ByteBuffer.wrap(pkt, offset, 4).int
        offset += 4
        val payload = if (offset < pkt.size) pkt.copyOfRange(offset, pkt.size) else ByteArray(0)
        return ParsedControlPacket(sid, msgId, payload)
    }

    private fun buildClientOptions(): String {
        val protoStr = if (profile.protocol == VpnProtocol.TCP) "TCPv4_CLIENT" else "UDPv4"
        val keySize = if (profile.cipher.uppercase().contains("256")) 256 else 128
        val linkOverhead = when {
            profile.isGcm -> if (profile.protocol == VpnProtocol.TCP) 51 else 49
            profile.auth.uppercase().contains("256") -> if (profile.protocol == VpnProtocol.TCP) 71 else 69
            else -> if (profile.protocol == VpnProtocol.TCP) 59 else 57
        }
        val linkMtu = 1500 + linkOverhead
        return "V4,dev-type tun,link-mtu $linkMtu,tun-mtu 1500,proto $protoStr,cipher ${profile.cipher},auth ${profile.auth},keysize $keySize,key-method 2,tls-client"
    }

    private fun buildKeyMethod2Packet(
        preMaster: ByteArray,
        random1: ByteArray,
        random2: ByteArray,
        options: String,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0, 0, 0, 0)) // literal 0
        out.write(2) // key method 2
        out.write(preMaster)
        out.write(random1)
        out.write(random2)
        writeNullTermString(out, options)
        writeNullTermString(out, username)
        writeNullTermString(out, password)
        val peerInfo = buildString {
            append("IV_VER=2.5.10\n")
            append("IV_PLAT=android\n")
            append("IV_PROTO=2\n")
            append("IV_CIPHERS=${profile.dataCiphers.joinToString(":")}\n")
            append("IV_GUI_VER=TVShieldVPN_1.0.3\n")
        }
        writeNullTermString(out, peerInfo)
        return out.toByteArray()
    }

    private fun parseServerKeyMethod2(data: ByteArray): Triple<ByteArray, ByteArray, String> {
        require(data.size >= 69) { "Invalid server KeyMethod2 response length: ${data.size}" }
        val offset = 5
        val sRandom1 = data.copyOfRange(offset, offset + 32)
        val sRandom2 = data.copyOfRange(offset + 32, offset + 64)
        val optLen = ByteBuffer.wrap(data, offset + 64, 2).short.toInt() and 0xFFFF
        val optStart = offset + 66
        val optEnd = (optStart + optLen).coerceAtMost(data.size)
        val options = String(data.copyOfRange(optStart, optEnd), Charsets.US_ASCII).trimEnd('\u0000')
        return Triple(sRandom1, sRandom2, options)
    }

    private fun writeNullTermString(out: ByteArrayOutputStream, text: String) {
        val bytes = text.toByteArray(Charsets.US_ASCII) + byteArrayOf(0)
        out.write(ByteBuffer.allocate(2).putShort(bytes.size.toShort()).array())
        out.write(bytes)
    }

    private fun parsePushReply(reply: String): PushConfig {
        val tokens = reply.split(",").map { it.trim() }
        var localIp = "10.8.0.2"
        var subnetMask = "255.255.255.0"
        var gateway: String? = null
        val dnsServers = mutableListOf<String>()
        val routes = mutableListOf<Pair<String, String>>()
        var redirectGateway = false
        var cipher: String? = null
        var peerId: Int? = null
        var pingSec = 10

        for (tok in tokens) {
            val parts = tok.split("\\s+".toRegex())
            when (parts[0]) {
                "ifconfig" -> {
                    if (parts.size >= 3) {
                        localIp = parts[1]
                        if (parts[2].count { it == '.' } == 3 && parts[2].startsWith("255.")) {
                            subnetMask = parts[2]
                        } else {
                            gateway = parts[2]
                            subnetMask = "255.255.255.0"
                        }
                    }
                }
                "route" -> {
                    if (parts.size >= 2) {
                        val dest = parts[1]
                        val mask = parts.getOrNull(2) ?: "255.255.255.255"
                        routes.add(dest to mask)
                    }
                }
                "dhcp-option" -> {
                    if (parts.size >= 3 && parts[1].equals("DNS", ignoreCase = true)) {
                        dnsServers.add(parts[2])
                    }
                }
                "redirect-gateway" -> redirectGateway = true
                "cipher" -> if (parts.size >= 2) cipher = parts[1].uppercase()
                "peer-id" -> if (parts.size >= 2) peerId = parts[1].toIntOrNull()
                "ping" -> if (parts.size >= 2) pingSec = parts[1].toIntOrNull() ?: pingSec
            }
        }
        return PushConfig(
            localIp = localIp,
            subnetMask = subnetMask,
            gateway = gateway,
            dnsServers = dnsServers.ifEmpty { listOf("1.1.1.1", "8.8.8.8") },
            routes = routes,
            redirectGateway = redirectGateway,
            cipher = cipher,
            peerId = peerId,
            pingIntervalSec = pingSec,
        )
    }

    private fun maskToPrefixLength(mask: String): Int {
        val parts = mask.split(".").mapNotNull { it.toIntOrNull() }
        if (parts.size != 4) return 24
        var bits = 0
        for (octet in parts) {
            bits += Integer.bitCount(octet and 0xFF)
        }
        return bits.coerceIn(0, 32)
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
