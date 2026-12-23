package com.ant1ven0m.bunkerping.core

import com.wgtunnel.parser.AmneziaConfigNormalizer
import com.wgtunnel.parser.Config

data class ParsedConfigInfo(
    val config: Config,
    val name: String,
    val endpoint: String?,
    val host: String?,
    val port: Int?,
    val kind: String,
    val mtu: Int?,
)

object ConfigTools {
    private val endpointRegex = Regex("(?im)^(\\s*Endpoint\\s*=\\s*).*$")
    private val keepaliveRegex = Regex("(?im)^(\\s*PersistentKeepalive\\s*=\\s*).*$")
    private val mtuRegex = Regex("(?im)^(\\s*MTU\\s*=\\s*).*$")

    fun parse(raw: String): ParsedConfigInfo {
        val parsed = Config.parseQuickString(raw.trim())
        val config = AmneziaConfigNormalizer.ensureAmneziaCompatibility(parsed)
        config.validate()
        val iface = config.`interface`
        val peer = config.peers.firstOrNull()
        val endpoint = peer?.endpoint?.trim()?.takeIf { it.isNotEmpty() }
        val (host, portText) = endpoint?.let { splitEndpoint(it) } ?: (null to null)
        val kind = when {
            iface.i1 != null || iface.i2 != null || iface.jC != null || iface.s1 != null || iface.h1 != null -> "AmneziaWG"
            endpoint?.contains("162.159.") == true || endpoint?.contains("188.114.") == true -> "WARP"
            else -> "WireGuard"
        }
        val name = config.name?.takeIf { it.isNotBlank() }
            ?: config.headerComments.firstOrNull { it.contains("Name", ignoreCase = true) }
                ?.substringAfter("=")?.trim()?.takeIf { it.isNotBlank() }
            ?: "Конфиг"
        return ParsedConfigInfo(
            config = config,
            name = name,
            endpoint = endpoint,
            host = host,
            port = portText?.toIntOrNull(),
            kind = kind,
            mtu = iface.mtu,
        )
    }

    fun describe(raw: String): Result<ParsedConfigInfo> = try {
        Result.success(parse(raw))
    } catch (e: Exception) {
        Result.failure(IllegalArgumentException(formatError(e)))
    }

    fun formatError(e: Throwable): String {
        val msg = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
        return msg.replace(Regex("(?i)(privatekey|publickey|presharedkey)\\s*=\\s*\\S+"), "$1 = ***")
    }

    fun splitEndpoint(endpoint: String): Pair<String, String>? {
        val e = endpoint.trim().removeSurrounding("\"")
        if (e.startsWith("[")) {
            val idx = e.indexOf(']')
            if (idx > 0) {
                val host = e.substring(1, idx)
                val port = e.substring(idx + 1).removePrefix(":").ifBlank { "51820" }
                return host to port
            }
        }
        val idx = e.lastIndexOf(':')
        return if (idx > 0 && e.indexOf(':') == idx) {
            e.substring(0, idx) to e.substring(idx + 1)
        } else {
            e to "51820"
        }
    }

    fun withEndpoint(raw: String, endpoint: String): String {
        val clean = raw.trim()
        return if (endpointRegex.containsMatchIn(clean)) {
            endpointRegex.replace(clean) { m -> m.groupValues[1] + endpoint }
        } else {
            "$clean\nEndpoint = $endpoint\n"
        }
    }

    fun withKeepalive(raw: String, seconds: Int): String {
        val clean = raw.trim()
        return if (keepaliveRegex.containsMatchIn(clean)) {
            keepaliveRegex.replace(clean) { m -> m.groupValues[1] + seconds }
        } else {
            "$clean\nPersistentKeepalive = $seconds\n"
        }
    }

    fun withMtu(raw: String, mtu: Int): String {
        val clean = raw.trim()
        return if (mtuRegex.containsMatchIn(clean)) {
            mtuRegex.replace(clean) { m -> m.groupValues[1] + mtu }
        } else if (Regex("(?im)^\\s*\\[Interface]\\s*$").containsMatchIn(clean)) {
            clean.replace(Regex("(?im)^\\s*\\[Interface]\\s*$")) { m -> m.value + "\nMTU = $mtu" }
        } else {
            "$clean\nMTU = $mtu\n"
        }
    }

    fun configKind(raw: String): String = runCatching { parse(raw).kind }.getOrDefault("WireGuard")

    fun configEndpoint(raw: String): String? = runCatching { parse(raw).endpoint }.getOrNull()
}
