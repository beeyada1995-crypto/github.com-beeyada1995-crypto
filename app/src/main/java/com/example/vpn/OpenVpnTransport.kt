package com.example.vpn

import android.net.VpnService
import android.os.ParcelFileDescriptor
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Low-level TCP/UDP OpenVPN packet transport protected via VpnService.protect()
 * so encapsulated tunnel packets bypass the TUN interface and never loop.
 *
 * Explicitly binds sockets to an ephemeral local port BEFORE calling protect()
 * so Android 14 / OEM kernels (Xiaomi HyperOS, Rockchip RK3518, etc.) always
 * have a valid underlying file descriptor when applying fwmark protection.
 */
class OpenVpnTransport(
    private val vpnService: VpnService,
    private val host: String,
    private val port: Int,
    private val protocol: VpnProtocol,
    private val onLog: (String) -> Unit = {},
) {
    private var tcpSocket: Socket? = null
    private var tcpIn: DataInputStream? = null
    private var tcpOut: DataOutputStream? = null
    private var udpSocket: DatagramSocket? = null
    private var remoteAddr: InetAddress? = null

    fun connect(timeoutMs: Int = 10_000) {
        val addr = InetAddress.getByName(host)
        remoteAddr = addr

        if (protocol == VpnProtocol.TCP) {
            val socket = Socket()
            socket.reuseAddress = true
            // Allocate the native socket FD before calling VpnService.protect()
            socket.bind(InetSocketAddress(0))

            if (!protectWithRetry {
                    vpnService.protect(socket) || runCatching {
                        val pfd = ParcelFileDescriptor.fromSocket(socket)
                        val ok = vpnService.protect(pfd.fd)
                        pfd.detachFd()
                        ok
                    }.getOrDefault(false)
                }
            ) {
                val needsPrepare = VpnService.prepare(vpnService) != null
                onLog("protect(TCP) failed (needsVpnConsent=$needsPrepare)")
                runCatching { socket.close() }
                error(
                    if (needsPrepare) {
                        "VPN permission required. Tap Connect again to allow VPN access."
                    } else {
                        "Android refused to protect TCP socket. Disable any other active VPN and retry."
                    }
                )
            }

            socket.tcpNoDelay = true
            socket.soTimeout = timeoutMs
            socket.connect(InetSocketAddress(addr, port), timeoutMs)
            tcpSocket = socket
            tcpIn = DataInputStream(socket.getInputStream())
            tcpOut = DataOutputStream(socket.getOutputStream())
        } else {
            val socket = DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(0))
            }

            if (!protectWithRetry {
                    vpnService.protect(socket) || runCatching {
                        val pfd = ParcelFileDescriptor.fromDatagramSocket(socket)
                        val ok = vpnService.protect(pfd.fd)
                        pfd.detachFd()
                        ok
                    }.getOrDefault(false)
                }
            ) {
                val needsPrepare = VpnService.prepare(vpnService) != null
                onLog("protect(UDP) failed (needsVpnConsent=$needsPrepare)")
                runCatching { socket.close() }
                error(
                    if (needsPrepare) {
                        "VPN permission required. Tap Connect again to allow VPN access."
                    } else {
                        "Android refused to protect UDP socket. Disable any other active VPN and retry."
                    }
                )
            }

            socket.soTimeout = timeoutMs
            socket.connect(addr, port)
            udpSocket = socket
        }
    }

    private fun protectWithRetry(attempt: () -> Boolean): Boolean {
        repeat(4) { idx ->
            if (attempt()) return true
            if (idx < 3) {
                try {
                    Thread.sleep(150L)
                } catch (_: InterruptedException) {
                    return false
                }
            }
        }
        return false
    }

    fun setReadTimeout(timeoutMs: Int) {
        tcpSocket?.soTimeout = timeoutMs
        udpSocket?.soTimeout = timeoutMs
    }

    @Synchronized
    fun sendPacket(data: ByteArray) {
        if (protocol == VpnProtocol.TCP) {
            val out = tcpOut ?: return
            out.writeShort(data.size)
            out.write(data)
            out.flush()
        } else {
            val socket = udpSocket ?: return
            val addr = remoteAddr ?: return
            socket.send(DatagramPacket(data, data.size, addr, port))
        }
    }

    fun receivePacket(): ByteArray? {
        return if (protocol == VpnProtocol.TCP) {
            val input = tcpIn ?: return null
            val len = input.readUnsignedShort()
            if (len <= 0 || len > 65_535) return null
            val buf = ByteArray(len)
            input.readFully(buf)
            buf
        } else {
            val socket = udpSocket ?: return null
            val buf = ByteArray(4096)
            val pkt = DatagramPacket(buf, buf.size)
            socket.receive(pkt)
            buf.copyOfRange(0, pkt.length)
        }
    }

    fun close() {
        runCatching { tcpSocket?.close() }
        runCatching { udpSocket?.close() }
        tcpSocket = null
        tcpIn = null
        tcpOut = null
        udpSocket = null
    }
}
