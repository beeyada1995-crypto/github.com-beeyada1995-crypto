package com.example

import com.example.vpn.OvpnParser
import com.example.vpn.VpnProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
    fun parseOvpnConfig_returnsNullWithoutCaOrRemote() {
        val invalid = """
            client
            dev tun
            proto udp
        """.trimIndent()
        assertNull(OvpnParser.parse(invalid))
    }
}
