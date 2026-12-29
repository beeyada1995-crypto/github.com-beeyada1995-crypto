package com.example.vpn

import android.net.VpnService
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.SecureRandom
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
 * - Control channel hard reset (V2) & reliable ACK framing
 * - Non-blocking TLSv1.2 handshake via SSLEngine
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
    private val rxControlBuffer = ByteArrayOutputStream()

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

            // Step 2: TLSv1.2 handshake inside P_CONTROL_V1
            val sslContext = OpenVpnTlsContext.create(profile)
            val sslEngine = sslContext.createSSLEngine(profile.remoteHost, profile.remotePort).apply {
                useClientMode = true
                val preferred = supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }
                if (preferred.isNotEmpty()) {
                    enabledProtocols = preferred.toTypedArray()
                }
            }
            performTlsHandshake(activeTransport, sslEngine)
            onLog("TLS handshake complete (${sslEngine.session.cipherSuite})")

            // Step 3: Key Method 2 exchange
            val clientRandom1 = ByteArray(32).also { random.nextBytes(it) }
            val clientRandom2 = ByteArray(32).also { random.nextBytes(it) }
            val preMaster = ByteArray(48).also { random.nextBytes(it) }
            val clientOptions = buildClientOptions()

            val km2Bytes = buildKeyMethod2Packet(preMaster, clientRandom1, clientRandom2, clientOptions)
            sendTlsAppData(activeTransport, sslEngine, km2Bytes)
            val serverKm2 = readTlsAppData(activeTransport, sslEngine, timeoutMs = 12_000)
                ?: error("Timed out waiting for server KeyMethod2 response")
            val (serverRandom1, serverRandom2, serverOptions) = parseServerKeyMethod2(serverKm2)
            onLog("KeyMethod2 exchanged (${serverOptions.take(64)})")

            // Step 4: PUSH_REQUEST / PUSH_REPLY
            sendTlsAppData(activeTransport, sslEngine, "PUSH_REQUEST\u0000".toByteArray(Charsets.US_ASCII))
            var pushConfig: PushConfig? = null
            val pushDeadline = System.currentTimeMillis() + 12_000
            while (running.get() && System.currentTimeMillis() < pushDeadline && pushConfig == null) {
                val msg = readTlsAppData(activeTransport, sslEngine, timeoutMs = 4_000) ?: continue
                val text = String(msg, Charsets.US_ASCII).trimEnd('\u0000')
                if (text.startsWith("AUTH_FAILED")) {
                    error("Server rejected credentials: $text")
                }
                if (text.contains("PUSH_REPLY")) {
                    pushConfig = parsePushReply(text)
                    onLog("PUSH_REPLY received -> IP ${pushConfig.localIp}, cipher ${pushConfig.cipher ?: profile.cipher}")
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
                    kotlinx.coroutines.delay(intervalMs)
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
                val msg = e.message ?: e::class.simpleName ?: "Unknown OpenVPN error"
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
                } ?: continue
                val opcode = (pkt[0].toInt() and 0xFF) ushr 3
                if (opcode == OpenVpnOpcodes.P_CONTROL_HARD_RESET_SERVER_V2 ||
                    opcode == OpenVpnOpcodes.P_CONTROL_HARD_RESET_SERVER_V1
                ) {
                    val parsed = parseControlPacket(pkt) ?: continue
                    remoteSessionId = parsed.sessionId
                    expectedRxMsgId = (parsed.msgId ?: 0) + 1
                    pendingAcks.add(parsed.msgId ?: 0)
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
        val appBufSize = engine.session.applicationBufferSize
        val netBufSize = engine.session.packetBufferSize
        val emptyBuf = ByteBuffer.allocate(0)
        var rxNetBuf = ByteBuffer.allocate(netBufSize * 2)
        rxNetBuf.flip()

        val deadline = System.currentTimeMillis() + 18_000
        while (running.get() && System.currentTimeMillis() < deadline) {
            when (engine.handshakeStatus) {
                SSLEngineResult.HandshakeStatus.FINISHED,
                SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING -> return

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
                    val res = engine.unwrap(rxNetBuf, outApp)
                    if (res.status == SSLEngineResult.Status.BUFFER_UNDERFLOW) {
                        val incoming = receiveNextControlPayload(transport, 3_000)
                            ?: continue
                        rxNetBuf = appendToBuffer(rxNetBuf, incoming)
                    }
                }

                else -> Unit
            }
        }
        error("TLS handshake timed out")
    }

    private fun sendTlsAppData(transport: OpenVpnTransport, engine: SSLEngine, plain: ByteArray) {
        val src = ByteBuffer.wrap(plain)
        val outNet = ByteBuffer.allocate(engine.session.packetBufferSize + plain.size)
        while (src.hasRemaining()) {
            outNet.clear()
            engine.wrap(src, outNet)
            outNet.flip()
            if (outNet.hasRemaining()) {
                val data = ByteArray(outNet.remaining())
                outNet.get(data)
                sendControlPayload(transport, data)
            }
        }
    }

    private fun readTlsAppData(transport: OpenVpnTransport, engine: SSLEngine, timeoutMs: Long): ByteArray? {
        val deadline = System.currentTimeMillis() + timeoutMs
        val appBuf = ByteBuffer.allocate(engine.session.applicationBufferSize * 2)
        var netBuf = ByteBuffer.allocate(engine.session.packetBufferSize * 2)
        netBuf.flip()

        while (running.get() && System.currentTimeMillis() < deadline) {
            if (netBuf.hasRemaining()) {
                appBuf.clear()
                val res = engine.unwrap(netBuf, appBuf)
                if (res.bytesProduced() > 0) {
                    appBuf.flip()
                    val out = ByteArray(appBuf.remaining())
                    appBuf.get(out)
                    return out
                }
            }
            val chunk = receiveNextControlPayload(transport, 2_000) ?: continue
            netBuf = appendToBuffer(netBuf, chunk)
        }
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
            val acks = synchronized(pendingAcks) {
                val copy = pendingAcks.toList()
                pendingAcks.clear()
                copy
            }
            val pkt = buildControlPacket(
                opcode = OpenVpnOpcodes.P_CONTROL_V1,
                acks = acks,
                msgId = txMsgId++,
                payload = chunk,
            )
            transport.sendPacket(pkt)
            offset = end
        }
    }

    private fun receiveNextControlPayload(transport: OpenVpnTransport, timeoutMs: Long): ByteArray? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (running.get() && System.currentTimeMillis() < deadline) {
            val pkt = try {
                transport.receivePacket()
            } catch (_: SocketTimeoutException) {
                return null
            } ?: return null
            val payload = handleControlPacket(transport, pkt)
            if (payload != null && payload.isNotEmpty()) return payload
        }
        return null
    }

    private fun handleControlPacket(transport: OpenVpnTransport, pkt: ByteArray): ByteArray? {
        if (pkt.isEmpty()) return null
        val opcode = (pkt[0].toInt() and 0xFF) ushr 3
        if (opcode == OpenVpnOpcodes.P_ACK_V1) return null
        if (opcode != OpenVpnOpcodes.P_CONTROL_V1 &&
            opcode != OpenVpnOpcodes.P_CONTROL_HARD_RESET_SERVER_V2
        ) {
            return null
        }

        val parsed = parseControlPacket(pkt) ?: return null
        val msgId = parsed.msgId
        if (msgId != null) {
            synchronized(pendingAcks) {
                if (!pendingAcks.contains(msgId)) pendingAcks.add(msgId)
            }
            flushAcks(transport)
            if (msgId >= expectedRxMsgId) {
                expectedRxMsgId = msgId + 1
                rxControlBuffer.write(parsed.payload)
                val out = rxControlBuffer.toByteArray()
                rxControlBuffer.reset()
                return out
            }
        }
        return null
    }

    private fun flushAcks(transport: OpenVpnTransport) {
        val rSid = remoteSessionId ?: return
        val acks = synchronized(pendingAcks) {
            if (pendingAcks.isEmpty()) return
            val copy = pendingAcks.toList()
            pendingAcks.clear()
            copy
        }
        val buf = ByteArrayOutputStream()
        buf.write((OpenVpnOpcodes.P_ACK_V1 shl 3) and 0xFF)
        buf.write(localSessionId)
        buf.write(acks.size.coerceAtMost(255))
        val idBuf = ByteBuffer.allocate(4)
        acks.take(255).forEach { id ->
            idBuf.clear()
            idBuf.putInt(id)
            buf.write(idBuf.array())
        }
        buf.write(rSid)
        runCatching { transport.sendPacket(buf.toByteArray()) }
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
        val trimmedAcks = acks.take(4)
        buf.write(trimmedAcks.size)
        val intBuf = ByteBuffer.allocate(4)
        trimmedAcks.forEach { id ->
            intBuf.clear()
            intBuf.putInt(id)
            buf.write(intBuf.array())
        }
        if (trimmedAcks.isNotEmpty() && remoteSessionId != null) {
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
        return "V4,dev-type tun,link-mtu 1559,tun-mtu 1500,proto $protoStr,cipher ${profile.cipher},auth ${profile.auth},keysize $keySize,key-method 2,tls-client"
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
