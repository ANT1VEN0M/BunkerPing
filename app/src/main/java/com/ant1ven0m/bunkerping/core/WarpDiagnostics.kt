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
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Диагностика WARP для показа пользователю: DNS, TLS/HTTP до API регистрации
 * и UDP handshake (обычный WG / AmneziaWG) по приоритетным endpoint'ам.
 * Приватные ключи и содержимое конфига в отчёт не попадают.
 */
object WarpDiagnostics {
    private val API_HOSTS = listOf("api.devices.cloudflare.com", "api.cloudflareclient.com")

    suspend fun run(selected: StoredConfig?): String = withContext(Dispatchers.IO) {
        val lines = mutableListOf<String>()
        lines.add("DNS API WARP:")
        API_HOSTS.forEach { host -> lines.add("  $host: ${checkDns(host)}") }
        lines.add("HTTPS API WARP:")
        API_HOSTS.forEach { host -> lines.add("  $host: ${checkHttps(host)}") }

        lines.add("TCP/TLS для MASQUE (443, SNI yandex.ru):")
        listOf("162.159.198.2", "162.159.198.1").forEach { host ->
            lines.add("  $host: ${checkMasqueTls(host)}")
        }
        val hasMasque = runCatching { Core.store.loadMasqueAccount() }.getOrNull() != null
        lines.add("MASQUE-аккаунт: ${if (hasMasque) "сохранён" else "нет (создастся при подключении)"}")
        runCatching { Core.store.loadMasquePlan() }.getOrNull()?.let { plan ->
            val rtt = plan.rttMs?.let { " · ${"%.1f".format(it)} мс" }.orEmpty()
            val mode = if (plan.preferHttp3) "HTTP/3 → HTTP/2" else "HTTP/2"
            lines.add("MASQUE-план: $mode · ${plan.endpointH2}$rtt")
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
        if (!rawIsAmnezia) {
            lines.add("")
            lines.add("UDP WireGuard (handshake, ${endpoints.size} адресов):")
            lines.addAll(probeLines(parsed, endpoints))
        }
        val awgRaw = ConfigTools.withAmneziaMask(cfg.raw, WarpMasks.randomRuQuicI1())
        val awgParsed = runCatching { ConfigTools.parse(awgRaw) }.getOrNull()
        if (awgParsed != null) {
            lines.add("")
            lines.add("UDP AmneziaWG (QUIC RU SNI + junk, ${endpoints.size} адресов):")
            lines.addAll(probeLines(awgParsed, endpoints))
        }
        lines.add("")
        lines.add("Выбран конфиг: ${cfg.name} (${cfg.kind})")
        lines.joinToString("\n")
    }

    private fun checkDns(host: String): String = try {
        val ips = InetAddress.getAllByName(host).mapNotNull { it.hostAddress }.distinct()
        if (ips.isEmpty()) "не найден" else "OK (${ips.take(3).joinToString(", ")})"
    } catch (e: Exception) {
        "ошибка: ${e.javaClass.simpleName}"
    }

    private fun checkHttps(host: String): String {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("https://$host/v0a2158/reg").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5_000
                readTimeout = 5_000
                setRequestProperty("User-Agent", "okhttp/3.12.1")
            }
            val code = conn.responseCode
            "TLS OK, HTTP $code"
        } catch (e: Exception) {
            when (e) {
                is UnknownHostException -> "DNS не нашёл $host"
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
     * Проверяет TCP + TLS до MASQUE-эндпоинта Cloudflare с маскировочным SNI.
     * Если этот путь проходит, MASQUE сможет подключиться даже при полной блокировке UDP.
     */
    private fun checkMasqueTls(host: String): String {
        var socket: SSLSocket? = null
        val started = System.nanoTime()
        return try {
            val raw = SSLSocketFactory.getDefault().createSocket()
            socket = (raw as SSLSocket).apply {
                connect(InetSocketAddress(host, 443), 4_000)
                soTimeout = 4_000
                sslParameters = sslParameters.apply {
                    serverNames = listOf(SNIHostName("yandex.ru"))
                }
            }
            socket.startHandshake()
            val ms = (System.nanoTime() - started) / 1_000_000.0
            "OK, ${socket.session.protocol}, ${"%.1f".format(ms)} мс"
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
