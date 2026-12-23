package com.ant1ven0m.bunkerping.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import javax.net.ssl.SSLException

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

        val endpoints = WarpProbe.PRIORITY_ENDPOINTS.take(6)
        val rawIsAmnezia = ConfigTools.isAmneziaRaw(cfg.raw)
        if (!rawIsAmnezia) {
            lines.add("")
            lines.add("UDP WireGuard (handshake):")
            lines.addAll(probeLines(parsed, endpoints))
        }
        val awgRaw = if (rawIsAmnezia) cfg.raw else ConfigTools.withAmneziaObfuscation(cfg.raw)
        val awgParsed = runCatching { ConfigTools.parse(awgRaw) }.getOrNull()
        if (awgParsed != null) {
            lines.add("")
            lines.add("UDP AmneziaWG (QUIC I1 + junk):")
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

    private suspend fun probeLines(parsed: ParsedConfigInfo, endpoints: List<String>): List<String> {
        val outcomes = WarpProbe.probeEndpoints(
            parsed = parsed,
            endpoints = endpoints,
            timeoutMs = 1200,
            parallelism = endpoints.size.coerceAtLeast(1),
            stopOnFirstSuccess = false,
        )
        return endpoints.map { ep ->
            val o = outcomes.firstOrNull { it.endpoint == ep }
            if (o?.ok == true && o.rttMs != null) {
                "  $ep — OK ${"%.0f".format(o.rttMs)} мс"
            } else {
                "  $ep — ${o?.error ?: "нет ответа"}"
            }
        }
    }
}
