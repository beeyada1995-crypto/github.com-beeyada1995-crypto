package com.example

import com.example.vpn.OpenVpnCrypto
import com.example.vpn.OvpnParser
import com.example.vpn.VpnProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class OpenVpnEngineTest {

    private val sampleOvpn = """
        client
        dev tun
        proto tcp
        remote 203.0.113.10 1443
        resolv-retry infinite
        nobind
        cipher AES-128-CBC
        auth SHA1
        auth-user-pass
        <ca>
        -----BEGIN CERTIFICATE-----
        MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEA
        -----END CERTIFICATE-----
        </ca>
        <cert>
        -----BEGIN CERTIFICATE-----
        MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEB
        -----END CERTIFICATE-----
        </cert>
        <key>
        -----BEGIN RSA PRIVATE KEY-----
        MIIEowIBAAKCAQEA
        -----END RSA PRIVATE KEY-----
        </key>
    """.trimIndent()

    @Test
    fun parseOvpnConfig_extractsRemoteProtoCipherAndPemBlocks() {
        val profile = OvpnParser.parse(sampleOvpn)
        assertNotNull(profile)
        profile!!
        assertEquals("203.0.113.10", profile.remoteHost)
        assertEquals(1443, profile.remotePort)
        assertEquals(VpnProtocol.TCP, profile.protocol)
        assertEquals("AES-128-CBC", profile.cipher)
        assertEquals("SHA1", profile.auth)
        assertTrue(profile.requiresAuthUserPass)
        assertTrue(profile.caPem.contains("BEGIN CERTIFICATE"))
        assertTrue(profile.keyPem?.contains("RSA PRIVATE KEY") == true)
    }

    @Test
    fun parseOvpnFromBase64_decodesSuccessfully() {
        val b64 = Base64.getEncoder().encodeToString(sampleOvpn.toByteArray(Charsets.UTF_8))
        val profile = OvpnParser.parseFromBase64(b64)
        assertNotNull(profile)
        assertEquals("203.0.113.10", profile?.remoteHost)
    }

    @Test
    fun cryptoCbcHmac_roundTripsIpPayloadBetweenClientAndServer() {
        val preMaster = ByteArray(48) { (it + 1).toByte() }
        val cR1 = ByteArray(32) { (it + 10).toByte() }
        val cR2 = ByteArray(32) { (it + 20).toByte() }
        val sR1 = ByteArray(32) { (it + 30).toByte() }
        val sR2 = ByteArray(32) { (it + 40).toByte() }
        val cSid = ByteArray(8) { (it + 50).toByte() }
        val sSid = ByteArray(8) { (it + 60).toByte() }

        val clientKeys = OpenVpnCrypto.deriveKeyMaterial(
            cipherName = "AES-128-CBC",
            authName = "SHA1",
            preMaster = preMaster,
            clientRandom1 = cR1,
            clientRandom2 = cR2,
            serverRandom1 = sR1,
            serverRandom2 = sR2,
            clientSessionId = cSid,
            serverSessionId = sSid,
        )
        // Swap client/server keys to simulate the peer decrypting client ciphertext
        val serverView = clientKeys.copy(
            clientCipherKey = clientKeys.serverCipherKey,
            clientHmacKey = clientKeys.serverHmacKey,
            serverCipherKey = clientKeys.clientCipherKey,
            serverHmacKey = clientKeys.clientHmacKey,
        )

        val clientCrypto = OpenVpnCrypto(clientKeys, peerId = null)
        val serverCrypto = OpenVpnCrypto(serverView, peerId = null)

        val payload = "Hello OpenVPN Tunnel!".toByteArray(Charsets.UTF_8)
        val encrypted = clientCrypto.encryptDataPacket(payload)
        val decrypted = serverCrypto.decryptDataPacket(encrypted)
        assertNotNull(decrypted)
        assertArrayEquals(payload, decrypted)
    }

    @Test
    fun cryptoGcmDataV2_roundTripsIpPayloadBetweenClientAndServer() {
        val preMaster = ByteArray(48) { (it + 3).toByte() }
        val cR1 = ByteArray(32) { (it + 11).toByte() }
        val cR2 = ByteArray(32) { (it + 22).toByte() }
        val sR1 = ByteArray(32) { (it + 33).toByte() }
        val sR2 = ByteArray(32) { (it + 44).toByte() }
        val cSid = ByteArray(8) { (it + 55).toByte() }
        val sSid = ByteArray(8) { (it + 66).toByte() }

        val clientKeys = OpenVpnCrypto.deriveKeyMaterial(
            cipherName = "AES-256-GCM",
            authName = "SHA256",
            preMaster = preMaster,
            clientRandom1 = cR1,
            clientRandom2 = cR2,
            serverRandom1 = sR1,
            serverRandom2 = sR2,
            clientSessionId = cSid,
            serverSessionId = sSid,
        )
        val serverView = clientKeys.copy(
            clientCipherKey = clientKeys.serverCipherKey,
            clientHmacKey = clientKeys.serverHmacKey,
            serverCipherKey = clientKeys.clientCipherKey,
            serverHmacKey = clientKeys.clientHmacKey,
        )

        val clientCrypto = OpenVpnCrypto(clientKeys, peerId = 42)
        val serverCrypto = OpenVpnCrypto(serverView, peerId = 42)

        val payload = OpenVpnCrypto.PING_PAYLOAD
        val encrypted = clientCrypto.encryptDataPacket(payload)
        val decrypted = serverCrypto.decryptDataPacket(encrypted)
        assertNotNull(decrypted)
        assertArrayEquals(payload, decrypted)
    }
}
