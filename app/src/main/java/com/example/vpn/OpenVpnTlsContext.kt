package com.example.vpn

import java.io.ByteArrayInputStream
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Builds a TLSv1.2 SSLContext from inline PEM blocks inside an .ovpn configuration.
 * Supports both PKCS#8 ("PRIVATE KEY") and OpenSSL PKCS#1 ("RSA PRIVATE KEY") formats
 * commonly shipped by VPNGate servers.
 */
object OpenVpnTlsContext {

    fun create(profile: OvpnProfile): SSLContext {
        val cf = CertificateFactory.getInstance("X.509")

        val caCerts = parseCertificates(cf, profile.caPem)
        require(caCerts.isNotEmpty()) { "No valid CA certificate found in .ovpn profile" }

        val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            caCerts.forEachIndexed { idx, cert ->
                setCertificateEntry("ca_$idx", cert)
            }
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(trustStore)
        }
        val baseTrustManager = tmf.trustManagers.filterIsInstance<X509TrustManager>().first()

        // Verify server certificate chains directly against the profile's embedded CA(s).
        val pinnedTrustManagers = arrayOf<javax.net.ssl.TrustManager>(
            object : X509TrustManager {
                override fun getAcceptedIssuers(): Array<X509Certificate> = baseTrustManager.acceptedIssuers
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
                    baseTrustManager.checkClientTrusted(chain, authType)
                }
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                    baseTrustManager.checkServerTrusted(chain, authType)
                }
            }
        )

        val keyManagers: Array<KeyManager>? = if (!profile.certPem.isNullOrBlank() && !profile.keyPem.isNullOrBlank()) {
            val clientCerts = parseCertificates(cf, profile.certPem)
            val privateKey = parsePrivateKey(profile.keyPem)
            val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                setKeyEntry("client", privateKey, charArrayOf(), clientCerts.toTypedArray())
            }
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(keyStore, charArrayOf())
            }
            kmf.keyManagers
        } else {
            null
        }

        return SSLContext.getInstance("TLSv1.2").apply {
            init(keyManagers, pinnedTrustManagers, SecureRandom())
        }
    }

    private fun parseCertificates(cf: CertificateFactory, pem: String): List<X509Certificate> {
        val result = mutableListOf<X509Certificate>()
        val regex = Regex("-----BEGIN CERTIFICATE-----(.*?)-----END CERTIFICATE-----", RegexOption.DOT_MATCHES_ALL)
        for (match in regex.findAll(pem)) {
            val b64 = match.groupValues[1].replace("\\s+".toRegex(), "")
            val der = Base64.getDecoder().decode(b64)
            val cert = cf.generateCertificate(ByteArrayInputStream(der)) as X509Certificate
            result.add(cert)
        }
        return result
    }

    private fun parsePrivateKey(pem: String): PrivateKey {
        val pkcs8Regex = Regex("-----BEGIN PRIVATE KEY-----(.*?)-----END PRIVATE KEY-----", RegexOption.DOT_MATCHES_ALL)
        val pkcs1Regex = Regex("-----BEGIN RSA PRIVATE KEY-----(.*?)-----END RSA PRIVATE KEY-----", RegexOption.DOT_MATCHES_ALL)

        val pkcs8Match = pkcs8Regex.find(pem)
        if (pkcs8Match != null) {
            val der = Base64.getDecoder().decode(pkcs8Match.groupValues[1].replace("\\s+".toRegex(), ""))
            return KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(der))
        }

        val pkcs1Match = pkcs1Regex.find(pem)
        if (pkcs1Match != null) {
            val pkcs1Bytes = Base64.getDecoder().decode(pkcs1Match.groupValues[1].replace("\\s+".toRegex(), ""))
            val pkcs8Bytes = wrapPkcs1InPkcs8(pkcs1Bytes)
            return KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(pkcs8Bytes))
        }

        throw IllegalArgumentException("Unsupported private key format in .ovpn profile")
    }

    /**
     * Wraps an ASN.1 RSAPrivateKey (PKCS#1) inside a PrivateKeyInfo (PKCS#8) envelope.
     */
    private fun wrapPkcs1InPkcs8(pkcs1: ByteArray): ByteArray {
        // AlgorithmIdentifier: rsaEncryption (1.2.840.113549.1.1.1), NULL
        val algId = byteArrayOf(
            0x30, 0x0d,
            0x06, 0x09, 0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(), 0x0d, 0x01, 0x01, 0x01,
            0x05, 0x00,
        )
        val version = byteArrayOf(0x02, 0x01, 0x00)
        val octetHeader = byteArrayOf(0x04) + encodeAsn1Length(pkcs1.size)
        val body = version + algId + octetHeader + pkcs1
        return byteArrayOf(0x30) + encodeAsn1Length(body.size) + body
    }

    private fun encodeAsn1Length(len: Int): ByteArray {
        if (len < 0x80) return byteArrayOf(len.toByte())
        val bytes = mutableListOf<Byte>()
        var v = len
        while (v > 0) {
            bytes.add(0, (v and 0xFF).toByte())
            v = v ushr 8
        }
        return byteArrayOf((0x80 or bytes.size).toByte()) + bytes.toByteArray()
    }
}
