package com.example.vpn

import java.util.Base64

enum class VpnProtocol {
    UDP,
    TCP,
}

data class OvpnProfile(
    val remoteHost: String,
    val remotePort: Int,
    val protocol: VpnProtocol,
    val cipher: String,
    val dataCiphers: List<String>,
    val auth: String,
    val keyDirection: Int?,
    val requiresAuthUserPass: Boolean,
    val caPem: String,
    val certPem: String?,
    val keyPem: String?,
    val tlsAuthPem: String?,
    val tlsCryptPem: String?,
    val rawConfig: String,
) {
    val isGcm: Boolean
        get() = cipher.uppercase().contains("GCM")

    val hasTlsCryptOrAuth: Boolean
        get() = !tlsAuthPem.isNullOrBlank() || !tlsCryptPem.isNullOrBlank()
}

object OvpnParser {

    fun parseFromBase64(base64Config: String): OvpnProfile? {
        return try {
            val cleaned = base64Config.replace("\\s+".toRegex(), "")
            val decoded = String(Base64.getDecoder().decode(cleaned), Charsets.UTF_8)
            parse(decoded)
        } catch (_: Exception) {
            null
        }
    }

    fun parse(rawConfig: String): OvpnProfile? {
        var remoteHost: String? = null
        var remotePort = 1194
        var protocol = VpnProtocol.UDP
        var cipher = "AES-128-CBC"
        val dataCiphers = mutableListOf<String>()
        var auth = "SHA1"
        var keyDirection: Int? = null
        var requiresAuth = false

        val lines = rawConfig.lineSequence().map { it.trim() }.toList()
        var inInlineBlock = false

        for (line in lines) {
            if (line.startsWith("<") && !line.startsWith("</") && line.endsWith(">")) {
                inInlineBlock = true
                continue
            }
            if (line.startsWith("</") && line.endsWith(">")) {
                inInlineBlock = false
                continue
            }
            if (inInlineBlock || line.isEmpty() || line.startsWith("#") || line.startsWith(";")) {
                continue
            }

            val parts = line.split("\\s+".toRegex())
            when (parts[0].lowercase()) {
                "proto" -> {
                    if (parts.size >= 2) {
                        protocol = if (parts[1].lowercase().startsWith("tcp")) {
                            VpnProtocol.TCP
                        } else {
                            VpnProtocol.UDP
                        }
                    }
                }
                "remote" -> {
                    if (remoteHost == null && parts.size >= 2) {
                        remoteHost = parts[1]
                        if (parts.size >= 3) {
                            remotePort = parts[2].toIntOrNull() ?: remotePort
                        }
                        if (parts.size >= 4) {
                            protocol = if (parts[3].lowercase().startsWith("tcp")) {
                                VpnProtocol.TCP
                            } else {
                                VpnProtocol.UDP
                            }
                        }
                    }
                }
                "cipher" -> {
                    if (parts.size >= 2) cipher = parts[1].uppercase()
                }
                "data-ciphers" -> {
                    if (parts.size >= 2) {
                        dataCiphers.addAll(
                            parts[1].split(":").map { it.trim().uppercase() }.filter { it.isNotEmpty() }
                        )
                    }
                }
                "auth" -> {
                    if (parts.size >= 2) auth = parts[1].uppercase()
                }
                "key-direction" -> {
                    if (parts.size >= 2) keyDirection = parts[1].toIntOrNull()
                }
                "auth-user-pass" -> {
                    requiresAuth = true
                }
            }
        }

        val caPem = extractInlineBlock(rawConfig, "ca") ?: return null
        val host = remoteHost ?: return null

        val effectiveCipher = if (cipher.isNotBlank()) cipher else dataCiphers.firstOrNull() ?: "AES-128-CBC"

        return OvpnProfile(
            remoteHost = host,
            remotePort = remotePort,
            protocol = protocol,
            cipher = effectiveCipher,
            dataCiphers = if (dataCiphers.isNotEmpty()) dataCiphers else listOf(effectiveCipher),
            auth = auth,
            keyDirection = keyDirection,
            requiresAuthUserPass = requiresAuth,
            caPem = caPem,
            certPem = extractInlineBlock(rawConfig, "cert"),
            keyPem = extractInlineBlock(rawConfig, "key"),
            tlsAuthPem = extractInlineBlock(rawConfig, "tls-auth"),
            tlsCryptPem = extractInlineBlock(rawConfig, "tls-crypt"),
            rawConfig = rawConfig,
        )
    }

    private fun extractInlineBlock(config: String, tag: String): String? {
        val openTag = "<$tag>"
        val closeTag = "</$tag>"
        val start = config.indexOf(openTag, ignoreCase = true)
        if (start == -1) return null
        val end = config.indexOf(closeTag, startIndex = start + openTag.length, ignoreCase = true)
        if (end == -1) return null
        return config.substring(start + openTag.length, end).trim().takeIf { it.isNotEmpty() }
    }
}
