package com.ant1ven0m.bunkerping.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import java.security.cert.X509Certificate

/**
 * Диагностика WARP для показа пользователю: DNS, TLS/HTTP до API регистрации,
 * доступность MASQUE по TCP 443, связь через активный VPN и UDP handshake
 * (обычный WG / AmneziaWG) по приоритетным endpoint'ам.
 * Приватные ключи и содержимое конфига в отчёт не попадают.
 */
object WarpDiagnostics {
    private val API_HOSTS = listOf("api.devices.cloudflare.com", "api.cloudflareclient.com")
    private const val OFFICIAL_MASQUE_SNI = "consumer-masque.cloudflareclient.com"

    /**
     * Проверка MASQUE — только доступность TCP/TLS. Движок сам пинит ключ
     * сервера и не проверяет цепочку CA/имя хоста, поэтому для диагностики
     * достаточно рукопожатия без валидации сертификата.
     */
    private val reachabilityTls: SSLSocketFactory by lazy {
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(trustAll), null)
        }.socketFactory
    }

    suspend fun run(selected: StoredConfig?): String = withContext(Dispatchers.IO) {
        val lines = mutableListOf<String>()
        lines.add("DNS API WARP:")
        API_HOSTS.forEach { host -> lines.add("  $host: ${checkDns(host)}") }
        lines.add("HTTPS API WARP:")
        API_HOSTS.forEach { host -> lines.add("  $host: ${checkHttps(host)}") }

        lines.add("TCP/TLS для MASQUE (443):")
        lines.add("  162.159.198.2 (офиц. SNI): ${checkMasqueTls("162.159.198.2", OFFICIAL_MASQUE_SNI)}")
        lines.add("  162.159.198.2 (RU SNI): ${checkMasqueTls("162.159.198.2", "yandex.ru")}")
        lines.add("  162.159.198.1 (офиц. SNI): ${checkMasqueTls("162.159.198.1", OFFICIAL_MASQUE_SNI)}")

        val hasMasque = runCatching { Core.store.loadMasqueAccount() }.getOrNull() != null
        lines.add("MASQUE-аккаунт: ${if (hasMasque) "сохранён" else "нет (создастся при подключении)"}")
        runCatching { Core.store.loadMasquePlan() }.getOrNull()?.let { plan ->
            val rtt = plan.rttMs?.let { " · ${"%.1f".format(it)} мс" }.orEmpty()
            val mode = if (plan.preferHttp3) "HTTP/3 → HTTP/2" else "HTTP/2"
            lines.add("MASQUE-план: $mode · ${plan.endpointH2}$rtt")
        }

        val vpnUp = Core.isVpnUp()
        lines.add("")
        val egress = Egress.check(3_500)
        if (egress != null) {
            lines.add("Выход в интернет (Cloudflare trace): ${egress.short()}")
            if (egress.isSupercellBlocked) {
                lines.add("  Внимание: регион ${egress.loc.uppercase()} — Supercell (Clash of Clans, Clash Royale, Brawl Stars и др.) блокирует РФ/РБ.")
                lines.add("  Для входа нужен зарубежный выход: импортируйте WireGuard/AmneziaWG-конфиг сервера вне РФ (VPS).")
            }
        } else {
            lines.add("Выход в интернет (Cloudflare trace): нет данных")
        }
        if (vpnUp) {
            val active = Core.activeName.value ?: "VPN"
            lines.add("Связь через активный VPN ($active):")
            lines.add("  DNS game.clashofclans.com: ${checkDns("game.clashofclans.com")}")
            lines.add("  DNS id.supercell.com: ${checkDns("id.supercell.com")}")
            lines.add("  HTTPS cp.cloudflare.com/204: ${checkHttpsUrl("https://cp.cloudflare.com/generate_204")}")
            lines.add("  TCP game.clashofclans.com:9339: ${checkTcp("game.clashofclans.com", 9339)}")
            lines.add("  TCP id.supercell.com:443: ${checkTcp("id.supercell.com", 443)}")
            lines.add("  HTTPS ff.garena.com: ${checkHttpsUrl("https://ff.garena.com/")}")
        } else {
            lines.add("VPN выключен: сквозная проверка через туннель не выполнялась.")
        }

        val cfg = selected
        if (cfg == null) {
            lines.add("")
            lines.add("UDP-проверка: выберите WARP-конфиг (создайте «WARP бесплатно»).")
            return@withContext lines.joinToString("\n")
        }
        val parsed = runCatching { ConfigTools.parse(cfg.raw) }.getOrNull()
        if (parsed == null || parsed.host == null || !WarpProbe.isWarpHost(parsed.host)) {
            lines.add("")
            lines.add("UDP-проверка: выбранный конфиг не является WARP.")
            return@withContext lines.joinToString("\n")
        }

        // Разнообразная выборка: разные хосты /24, порты (включая нестандартные) и IPv6.
        val endpoints = WarpProbe.diagnosticsEndpoints(parsed.endpoint, 64)
        val rawIsAmnezia = ConfigTools.isAmneziaRaw(cfg.raw)
        val via = if (vpnUp) " через VPN" else ""
        if (!rawIsAmnezia) {
            lines.add("")
            lines.add("UDP WireGuard$via (handshake, ${endpoints.size} адресов):")
            lines.addAll(probeLines(parsed, endpoints))
        }
        val awgRaw = ConfigTools.withAmneziaMask(cfg.raw, WarpMasks.randomRuQuicI1())
        val awgParsed = runCatching { ConfigTools.parse(awgRaw) }.getOrNull()
        if (awgParsed != null) {
            lines.add("")
            lines.add("UDP AmneziaWG$via (QUIC RU SNI + junk, ${endpoints.size} адресов):")
            lines.addAll(probeLines(awgParsed, endpoints))
        }
        lines.add("")
        val ep = parsed.endpoint?.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
        lines.add("Выбран конфиг: ${cfg.name} (${cfg.kind})$ep")
        lines.joinToString("\n")
    }

    private fun checkDns(host: String): String = try {
        val ips = InetAddress.getAllByName(host).mapNotNull { it.hostAddress }.distinct()
        if (ips.isEmpty()) "не найден" else "OK (${ips.take(3).joinToString(", ")})"
    } catch (e: Exception) {
        "ошибка: ${e.javaClass.simpleName}"
    }

    private fun checkHttps(host: String): String =
        checkHttpsUrl("https://$host/v0a2158/reg")

    private fun checkTcp(host: String, port: Int): String {
        val started = System.nanoTime()
        return try {
            java.net.Socket().use { s ->
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(host, port), 3_000)
            }
            val ms = (System.nanoTime() - started) / 1_000_000.0
            "OK, ${"%.0f".format(ms)} мс"
        } catch (e: Exception) {
            when (e) {
                is UnknownHostException -> "DNS не нашёл хост"
                is SocketTimeoutException -> "таймаут соединения"
                else -> ConfigTools.formatError(e)
            }
        }
    }

    private fun checkHttpsUrl(url: String): String {
        var conn: HttpURLConnection? = null
        val started = System.nanoTime()
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = 5_000
                readTimeout = 5_000
                setRequestProperty("User-Agent", "okhttp/3.12.1")
            }
            val code = conn.responseCode
            val ms = (System.nanoTime() - started) / 1_000_000.0
            "OK, HTTP $code, ${"%.0f".format(ms)} мс"
        } catch (e: Exception) {
            when (e) {
                is UnknownHostException -> "DNS не нашёл хост"
                is SocketTimeoutException -> "таймаут соединения"
                is SSLException -> "ошибка TLS (${e.javaClass.simpleName})"
                is ConnectException -> "соединение отклонено"
                else -> ConfigTools.formatError(e)
            }
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Проверяет TCP + TLS до MASQUE-эндпоинта Cloudflare с заданным SNI.
     * Если этот путь проходит, MASQUE сможет подключиться даже при полной
     * блокировке UDP.
     */
    private fun checkMasqueTls(host: String, sni: String): String {
        var socket: SSLSocket? = null
        val started = System.nanoTime()
        return try {
            val raw = reachabilityTls.createSocket()
            socket = (raw as SSLSocket).apply {
                connect(InetSocketAddress(host, 443), 4_000)
                soTimeout = 4_000
                sslParameters = sslParameters.apply {
                    serverNames = listOf(SNIHostName(sni))
                }
            }
            socket.startHandshake()
            val ms = (System.nanoTime() - started) / 1_000_000.0
            "OK, ${socket.session.protocol}, ${"%.0f".format(ms)} мс"
        } catch (e: Exception) {
            when (e) {
                is UnknownHostException -> "DNS не нашёл $host"
                is SocketTimeoutException -> "таймаут соединения"
                is SSLException -> "ошибка TLS (${e.javaClass.simpleName})"
                is ConnectException -> "соединение отклонено"
                else -> ConfigTools.formatError(e)
            }
        } finally {
            runCatching { socket?.close() }
        }
    }

    private suspend fun probeLines(parsed: ParsedConfigInfo, endpoints: List<String>): List<String> {
        val outcomes = WarpProbe.probeEndpoints(
            parsed = parsed,
            endpoints = endpoints,
            timeoutMs = 900,
            parallelism = 32,
            stopOnFirstSuccess = false,
        )
        val ok = outcomes.filter { it.ok }.sortedBy { it.rttMs ?: Double.MAX_VALUE }
        val failures = outcomes.filter { !it.ok }
            .groupingBy { WarpProbe.errorLabel(it.error) }
            .eachCount()
            .entries
            .sortedByDescending { it.value }
        val summary = buildString {
            append("  Проверено ${outcomes.size}: OK ${ok.size}")
            if (failures.isNotEmpty()) {
                append("; ")
                append(failures.joinToString(", ") { "${it.key}: ${it.value}" })
            }
        }
        val out = mutableListOf(summary)
        ok.take(8).forEach { o ->
            out.add("  OK ${o.endpoint} — ${"%.0f".format(o.rttMs ?: 0.0)} мс")
        }
        if (ok.size > 8) out.add("  … ещё ${ok.size - 8} рабочих")
        if (ok.isEmpty()) {
            out.add("  Примеры: " + outcomes.take(4).joinToString("; ") {
                "${it.endpoint} — ${WarpProbe.errorLabel(it.error)}"
            })
        }
        return out
    }
}
