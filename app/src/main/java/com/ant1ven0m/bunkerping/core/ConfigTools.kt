package com.ant1ven0m.bunkerping.core

import com.wgtunnel.parser.AmneziaConfigNormalizer
import com.wgtunnel.parser.AmneziaPresets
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
    private val awgManagedKeys = setOf("jc", "jmin", "jmax", "s1", "s2", "s3", "s4", "h1", "h2", "h3", "h4")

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

    /**
     * Вставляет IncludedApplications / ExcludedApplications в [Interface].
     * wgtunnel передаёт их в VpnService.Builder и реально режет трафик по приложениям.
     */
    fun applySplitTunnel(
        raw: String,
        mode: SplitMode,
        packages: Set<String>,
        selfPackage: String? = null,
    ): String {
        val clean = raw.trim().replace("\r\n", "\n").replace("\r", "\n") + "\n"
        if (mode == SplitMode.ALL || packages.isEmpty()) return clean
        val valid = packages.filter { it.matches(Regex("[A-Za-z0-9_.]+")) }.toMutableSet()
        if (mode == SplitMode.INCLUDE && !selfPackage.isNullOrBlank() &&
            selfPackage.matches(Regex("[A-Za-z0-9_.]+"))
        ) {
            valid.add(selfPackage)
        }
        if (mode == SplitMode.EXCLUDE && !selfPackage.isNullOrBlank()) valid.remove(selfPackage)
        if (valid.isEmpty()) return clean
        val key = if (mode == SplitMode.INCLUDE) "IncludedApplications" else "ExcludedApplications"
        val line = "$key = ${valid.sorted().joinToString(", ")}"
        val lines = clean.lines().toMutableList()
        lines.removeAll { it.trim().matches(Regex("(?i)(IncludedApplications|ExcludedApplications)\\s*=.*")) }
        val ifaceIdx = lines.indexOfFirst { it.trim().equals("[Interface]", ignoreCase = true) }
        if (ifaceIdx < 0) return clean
        val peerIdx = lines.indexOfFirst { it.trim().equals("[Peer]", ignoreCase = true) }
            .let { if (it < 0) lines.size else it }
        lines.add(peerIdx, line)
        return lines.joinToString("\n").trimEnd() + "\n"
    }

    fun isAmneziaRaw(raw: String): Boolean = runCatching {
        val iface = Config.parseQuickString(raw.trim()).`interface`
        iface.i1 != null || iface.i2 != null || iface.i3 != null ||
            iface.i4 != null || iface.i5 != null || iface.jC != null
    }.getOrDefault(false)

    /**
     * Добавляет к обычному WARP/WireGuard-конфигу параметры AmneziaWG 2.0:
     * QUIC-имитацию I1 и junk-пакеты. Сервер Cloudflare WARP принимает такие
     * пакеты, а DPI в мобильных сетях часто пропускает их как QUIC.
     */
    fun withAmneziaObfuscation(raw: String): String =
        applyAmnezia(raw, AmneziaPresets.Mimic.QUIC.i1, replaceExisting = false)

    /**
     * Заменяет I1 (и junk-параметры) на указанную маску, даже если конфиг уже
     * содержит AmneziaWG-поля. Нужно для ротации QUIC-маски с российским SNI
     * в существующих WARP-конфигах.
     */
    fun withAmneziaMask(raw: String, i1Spec: String): String =
        applyAmnezia(raw, i1Spec, replaceExisting = true)

    private fun applyAmnezia(raw: String, i1Spec: String, replaceExisting: Boolean): String {
        val clean = raw.trim().replace("\r\n", "\n").replace("\r", "\n")
        if (!replaceExisting && isAmneziaRaw(clean) && runCatching {
                Config.parseQuickString(clean).`interface`.i1?.isNotBlank() == true
            }.getOrDefault(false)
        ) return clean
        val lines = clean.lines().toMutableList()
        val initialInterface = lines.indexOfFirst { it.trim().equals("[Interface]", ignoreCase = true) }
        if (initialInterface < 0) return clean
        val initialPeer = lines.indexOfFirst { it.trim().equals("[Peer]", ignoreCase = true) }
            .let { if (it < 0) lines.size else it }
        val toRemove = mutableListOf<Int>()
        for (i in initialInterface + 1 until initialPeer) {
            val key = lines[i].substringBefore('=').trim().lowercase()
            if (key in awgManagedKeys || key == "i1" || key == "i2" || key == "i3" || key == "i4" || key == "i5") {
                toRemove.add(i)
            }
        }
        toRemove.sortedDescending().forEach { lines.removeAt(it) }
        val ifaceIndex = lines.indexOfFirst { it.trim().equals("[Interface]", ignoreCase = true) }
        val block = listOf(
            "Jc = 4",
            "Jmin = 40",
            "Jmax = 70",
            "S1 = 0",
            "S2 = 0",
            "S3 = 0",
            "S4 = 0",
            "H1 = 1",
            "H2 = 2",
            "H3 = 3",
            "H4 = 4",
            "I1 = $i1Spec",
        )
        lines.addAll(ifaceIndex + 1, block)
        return lines.joinToString("\n").trim() + "\n"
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
