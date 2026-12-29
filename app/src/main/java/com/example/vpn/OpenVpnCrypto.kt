package com.example.vpn

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

data class OpenVpnKeyMaterial(
    val cipherName: String,
    val authName: String,
    val clientCipherKey: ByteArray,
    val clientHmacKey: ByteArray,
    val serverCipherKey: ByteArray,
    val serverHmacKey: ByteArray,
    val isGcm: Boolean,
    val hmacLen: Int,
)

/**
 * Implements OpenVPN Key Method 2 PRF derivation and P_DATA_V1 / P_DATA_V2
 * symmetric framing (AES-128/256-CBC + HMAC-SHA1/SHA256, and AES-128/256-GCM).
 */
class OpenVpnCrypto(
    private val keyMaterial: OpenVpnKeyMaterial,
    private val peerId: Int?,
    private val keyId: Int = 0,
) {
    private val random = SecureRandom()
    private var txPacketId = 1

    private val hmacAlgo = when (keyMaterial.authName.uppercase()) {
        "SHA256", "SHA-256" -> "HmacSHA256"
        else -> "HmacSHA1"
    }

    fun encryptDataPacket(ipPacket: ByteArray): ByteArray {
        val pktId = txPacketId++
        return if (keyMaterial.isGcm) {
            encryptGcm(pktId, ipPacket)
        } else {
            encryptCbcHmac(pktId, ipPacket)
        }
    }

    fun decryptDataPacket(packet: ByteArray): ByteArray? {
        if (packet.isEmpty()) return null
        val opcode = (packet[0].toInt() and 0xFF) ushr 3
        val headerLen = if (opcode == OpenVpnOpcodes.P_DATA_V2) 4 else 1
        if (packet.size <= headerLen) return null

        return if (keyMaterial.isGcm) {
            decryptGcm(packet, headerLen)
        } else {
            decryptCbcHmac(packet, headerLen)
        }
    }

    private fun encryptCbcHmac(pktId: Int, payload: ByteArray): ByteArray {
        val plain = ByteBuffer.allocate(4 + payload.size)
            .putInt(pktId)
            .put(payload)
            .array()

        val iv = ByteArray(16).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyMaterial.clientCipherKey, "AES"), IvParameterSpec(iv))
        val encrypted = cipher.doFinal(plain)

        val ivAndCt = ByteArray(iv.size + encrypted.size)
        System.arraycopy(iv, 0, ivAndCt, 0, iv.size)
        System.arraycopy(encrypted, 0, ivAndCt, iv.size, encrypted.size)

        val hmac = computeHmac(keyMaterial.clientHmacKey, ivAndCt)
        val header = buildDataHeader()
        return header + hmac + ivAndCt
    }

    private fun decryptCbcHmac(packet: ByteArray, headerLen: Int): ByteArray? {
        val hmacLen = keyMaterial.hmacLen
        if (packet.size < headerLen + hmacLen + 16 + 16) return null

        val rxHmac = packet.copyOfRange(headerLen, headerLen + hmacLen)
        val iv = packet.copyOfRange(headerLen + hmacLen, headerLen + hmacLen + 16)
        val ct = packet.copyOfRange(headerLen + hmacLen + 16, packet.size)
        val ivAndCt = packet.copyOfRange(headerLen + hmacLen, packet.size)

        val expectedHmac = computeHmac(keyMaterial.serverHmacKey, ivAndCt)
        if (!MessageDigest.isEqual(rxHmac, expectedHmac)) return null

        return try {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyMaterial.serverCipherKey, "AES"), IvParameterSpec(iv))
            val plain = cipher.doFinal(ct)
            if (plain.size <= 4) null else plain.copyOfRange(4, plain.size)
        } catch (_: Exception) {
            null
        }
    }

    private fun encryptGcm(pktId: Int, payload: ByteArray): ByteArray {
        val header = buildDataHeader()
        val pktIdBytes = ByteBuffer.allocate(4).putInt(pktId).array()
        val iv = ByteArray(12)
        System.arraycopy(pktIdBytes, 0, iv, 0, 4)
        System.arraycopy(keyMaterial.clientHmacKey, 0, iv, 4, 8)

        val aad = header + pktIdBytes
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyMaterial.clientCipherKey, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        val ctWithTag = cipher.doFinal(payload)
        val ctLen = ctWithTag.size - 16
        val tag = ctWithTag.copyOfRange(ctLen, ctWithTag.size)
        val ct = ctWithTag.copyOfRange(0, ctLen)

        return header + pktIdBytes + tag + ct
    }

    private fun decryptGcm(packet: ByteArray, headerLen: Int): ByteArray? {
        if (packet.size < headerLen + 4 + 16) return null
        val header = packet.copyOfRange(0, headerLen)
        val pktIdBytes = packet.copyOfRange(headerLen, headerLen + 4)
        val tag = packet.copyOfRange(headerLen + 4, headerLen + 20)
        val ct = packet.copyOfRange(headerLen + 20, packet.size)

        val iv = ByteArray(12)
        System.arraycopy(pktIdBytes, 0, iv, 0, 4)
        System.arraycopy(keyMaterial.serverHmacKey, 0, iv, 4, 8)

        val aad = header + pktIdBytes
        val ctAndTag = ByteArray(ct.size + tag.size)
        System.arraycopy(ct, 0, ctAndTag, 0, ct.size)
        System.arraycopy(tag, 0, ctAndTag, ct.size, tag.size)

        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyMaterial.serverCipherKey, "AES"), GCMParameterSpec(128, iv))
            cipher.updateAAD(aad)
            cipher.doFinal(ctAndTag)
        } catch (_: Exception) {
            null
        }
    }

    private fun buildDataHeader(): ByteArray {
        return if (peerId != null) {
            val opByte = ((OpenVpnOpcodes.P_DATA_V2 shl 3) or (keyId and 0x07)).toByte()
            byteArrayOf(
                opByte,
                ((peerId ushr 16) and 0xFF).toByte(),
                ((peerId ushr 8) and 0xFF).toByte(),
                (peerId and 0xFF).toByte(),
            )
        } else {
            byteArrayOf(((OpenVpnOpcodes.P_DATA_V1 shl 3) or (keyId and 0x07)).toByte())
        }
    }

    private fun computeHmac(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance(hmacAlgo)
        mac.init(SecretKeySpec(key, hmacAlgo))
        return mac.doFinal(data)
    }

    companion object {
        val PING_PAYLOAD = byteArrayOf(
            0x2a, 0x18, 0x7b, 0xf3.toByte(), 0x64, 0x1e, 0xb4.toByte(), 0xcb.toByte(),
            0x07, 0xed.toByte(), 0x2d, 0x0a, 0x98.toByte(), 0x1f, 0xc7.toByte(), 0x48,
        )

        fun deriveKeyMaterial(
            cipherName: String,
            authName: String,
            preMaster: ByteArray,
            clientRandom1: ByteArray,
            clientRandom2: ByteArray,
            serverRandom1: ByteArray,
            serverRandom2: ByteArray,
            clientSessionId: ByteArray,
            serverSessionId: ByteArray,
        ): OpenVpnKeyMaterial {
            val masterSecret = openvpnPrf(
                secret = preMaster,
                label = "OpenVPN master secret".toByteArray(Charsets.US_ASCII),
                clientSeed = clientRandom1,
                serverSeed = serverRandom1,
                clientSid = ByteArray(0),
                serverSid = ByteArray(0),
                outLen = 48,
            )

            val keyBlock = openvpnPrf(
                secret = masterSecret,
                label = "OpenVPN key expansion".toByteArray(Charsets.US_ASCII),
                clientSeed = clientRandom2,
                serverSeed = serverRandom2,
                clientSid = clientSessionId,
                serverSid = serverSessionId,
                outLen = 256,
            )

            val upperCipher = cipherName.uppercase()
            val isGcm = upperCipher.contains("GCM")
            val cipherKeyLen = if (upperCipher.contains("256")) 32 else 16
            val hmacLen = when (authName.uppercase()) {
                "SHA256", "SHA-256" -> 32
                else -> 20
            }

            return OpenVpnKeyMaterial(
                cipherName = upperCipher,
                authName = authName.uppercase(),
                clientCipherKey = keyBlock.copyOfRange(0, cipherKeyLen),
                clientHmacKey = keyBlock.copyOfRange(64, 64 + 64),
                serverCipherKey = keyBlock.copyOfRange(128, 128 + cipherKeyLen),
                serverHmacKey = keyBlock.copyOfRange(192, 192 + 64),
                isGcm = isGcm,
                hmacLen = hmacLen,
            )
        }

        internal fun openvpnPrf(
            secret: ByteArray,
            label: ByteArray,
            clientSeed: ByteArray,
            serverSeed: ByteArray,
            clientSid: ByteArray,
            serverSid: ByteArray,
            outLen: Int,
        ): ByteArray {
            val half = (secret.size + 1) / 2
            val s1 = secret.copyOfRange(0, half)
            val s2 = secret.copyOfRange(secret.size - half, secret.size)

            val seed = ByteArrayOutputStream().apply {
                write(label)
                write(clientSeed)
                write(serverSeed)
                if (clientSid.isNotEmpty()) write(clientSid)
                if (serverSid.isNotEmpty()) write(serverSid)
            }.toByteArray()

            val md5Out = tlsPHash("HmacMD5", s1, seed, outLen)
            val sha1Out = tlsPHash("HmacSHA1", s2, seed, outLen)
            return ByteArray(outLen) { i -> (md5Out[i].toInt() xor sha1Out[i].toInt()).toByte() }
        }

        private fun tlsPHash(algorithm: String, secret: ByteArray, seed: ByteArray, outLen: Int): ByteArray {
            val mac = Mac.getInstance(algorithm)
            mac.init(SecretKeySpec(secret, algorithm))

            val output = ByteArrayOutputStream()
            var a = seed
            while (output.size() < outLen) {
                a = mac.doFinal(a)
                mac.reset()
                mac.update(a)
                mac.update(seed)
                output.write(mac.doFinal())
                mac.reset()
            }
            return output.toByteArray().copyOfRange(0, outLen)
        }
    }
}

object OpenVpnOpcodes {
    const val P_CONTROL_HARD_RESET_CLIENT_V1 = 1
    const val P_CONTROL_HARD_RESET_SERVER_V1 = 2
    const val P_CONTROL_SOFT_RESET_V1 = 3
    const val P_CONTROL_V1 = 4
    const val P_ACK_V1 = 5
    const val P_DATA_V1 = 6
    const val P_CONTROL_HARD_RESET_CLIENT_V2 = 7
    const val P_CONTROL_HARD_RESET_SERVER_V2 = 8
    const val P_DATA_V2 = 9
}
