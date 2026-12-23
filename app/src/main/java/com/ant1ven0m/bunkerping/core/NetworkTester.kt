package com.ant1ven0m.bunkerping.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

object NetworkTester {
    fun parseTarget(target: String): Pair<String, Int> {
        val t = target.trim()
        if (t.startsWith("[")) {
            val end = t.indexOf(']')
            if (end > 0) {
                val host = t.substring(1, end)
                val port = t.substring(end + 1).removePrefix(":").toIntOrNull() ?: 443
                return host to port
            }
        }
        val firstColon = t.indexOf(':')
        val lastColon = t.lastIndexOf(':')
        return if (firstColon > 0 && firstColon == lastColon) {
            val host = t.substring(0, lastColon)
            val port = t.substring(lastColon + 1).toIntOrNull() ?: 443
            host to port
        } else {
            t to 443
        }
    }

    suspend fun testTarget(target: String, attempts: Int = 3): PingResult =
        withContext(Dispatchers.IO) {
            val (host, port) = parseTarget(target)
            testHost(host, port, attempts)
        }

    suspend fun testHost(host: String, port: Int, attempts: Int = 3): PingResult =
        withContext(Dispatchers.IO) {
            val tcp = testTcp(host, port, attempts)
            if (tcp.ok) tcp else {
                val icmp = testIcmp(host, attempts)
                if (icmp.ok) icmp.copy(target = "$host:$port", port = port) else tcp
            }
        }

    /** Чистый TCP-замер без ICMP-fallback: нужен для выбора TCP-эндпоинта MASQUE. */
    suspend fun testTcpHost(host: String, port: Int, attempts: Int = 3): PingResult =
        withContext(Dispatchers.IO) { testTcp(host, port, attempts) }

    suspend fun testEdge(host: String, port: Int = 443, attempts: Int = 2): PingResult =
        withContext(Dispatchers.IO) {
            val icmp = testIcmp(host, attempts)
            if (icmp.ok) icmp else testTcp(host, port, attempts)
        }

    private fun result(
        target: String, host: String, port: Int, samples: List<Double>, attempts: Int,
        method: String, error: String? = null
    ): PingResult {
        if (samples.isEmpty()) {
            return PingResult(target, host, port, null, null, null, null, 100, method, error ?: "Нет ответа")
        }
        val avg = samples.average()
        val jitter = if (samples.size > 1) {
            val variance = samples.sumOf { (it - avg) * (it - avg) } / samples.size
            sqrt(variance)
        } else 0.0
        val loss = ((attempts.coerceAtLeast(samples.size) - samples.size) * 100.0 / attempts.coerceAtLeast(samples.size)).toInt()
        return PingResult(
            target = target, host = host, port = port,
            avgMs = avg, minMs = samples.minOrNull(), maxMs = samples.maxOrNull(),
            jitterMs = jitter, lossPct = loss.coerceIn(0, 100), method = method,
        )
    }

    fun testTcp(host: String, port: Int, attempts: Int = 3): PingResult {
        val target = "$host:$port"
        val samples = mutableListOf<Double>()
        var lastError: String? = null
        val addr = try {
            java.net.InetAddress.getByName(host)
        } catch (e: Exception) {
            return result(target, host, port, emptyList(), attempts, "tcp", "DNS: ${e.javaClass.simpleName}")
        }
        for (i in 0 until attempts) {
            val start = System.nanoTime()
            try {
                Socket().use { s ->
                    s.tcpNoDelay = true
                    s.connect(InetSocketAddress(addr, port), 1400)
                }
                samples.add((System.nanoTime() - start) / 1_000_000.0)
            } catch (e: Exception) {
                lastError = e.javaClass.simpleName
            }
        }
        return result(target, host, port, samples, attempts, "TCP:$port", lastError)
    }

    fun testIcmp(host: String, attempts: Int = 3): PingResult {
        val target = host
        val samples = mutableListOf<Double>()
        var error: String? = null
        try {
            val count = attempts.coerceIn(1, 5)
            val p = ProcessBuilder("/system/bin/ping", "-c", count.toString(), "-W", "1", host)
                .redirectErrorStream(true)
                .start()
            val finished = p.waitFor(6, TimeUnit.SECONDS)
            val out = p.inputStream.bufferedReader().use { it.readText() }
            if (!finished) p.destroy()
            Regex("time[=<]\\s*([0-9.]+)\\s*ms").findAll(out).forEach {
                samples.add(it.groupValues[1].toDouble())
            }
            if (samples.isEmpty()) {
                error = out.lines().firstOrNull { it.contains("unknown host", true) || it.contains("unreachable", true) }
                    ?: "ICMP недоступен"
            }
        } catch (e: Exception) {
            error = e.javaClass.simpleName
        }
        return result(target, host, 0, samples, attempts, "ICMP", error)
    }
}
