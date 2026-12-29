package com.example.vpn

import android.net.VpnService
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
 */
class OpenVpnTransport(
    private val vpnService: VpnService,
    private val host: String,
    private val port: Int,
    private val protocol: VpnProtocol,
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
            check(vpnService.protect(socket)) { "Failed to protect OpenVPN TCP socket" }
            socket.tcpNoDelay = true
            socket.soTimeout = timeoutMs
            socket.connect(InetSocketAddress(addr, port), timeoutMs)
            tcpSocket = socket
            tcpIn = DataInputStream(socket.getInputStream())
            tcpOut = DataOutputStream(socket.getOutputStream())
        } else {
            val socket = DatagramSocket()
            check(vpnService.protect(socket)) { "Failed to protect OpenVPN UDP socket" }
            socket.soTimeout = timeoutMs
            socket.connect(addr, port)
            udpSocket = socket
        }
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
