package com.ant1ven0m.bunkerping.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/**
 * Реальный выход туннеля по данным Cloudflare.
 *
 * `loc` — страна, которую видят сайты (для Supercell критично: RU/BY блокируются).
 * `colo` — узел Cloudflare, через который реально идёт трафик. Он может отличаться
 * от страны и даже от физического расположения: из РФ часто выходит DME (Москва),
 * и тогда трафик до игры снова проходит через российские сети и DPI.
 */
data class EgressInfo(
    val ip: String,
    val loc: String,
    val colo: String,
    val warp: String = "",
    val city: String = "",
    val asn: String = "",
    val organization: String = "",
) {
    val isSupercellBlocked: Boolean
        get() = loc.uppercase() in setOf("RU", "BY")

    /** Выход/узел в России: трафик снова пересекает российскую маршрутизацию. */
    val isRussianNode: Boolean
        get() = isSupercellBlocked || colo.uppercase() in RUSSIAN_COLOS

    fun short(): String = buildString {
        append(if (loc.isBlank()) "??" else loc.uppercase())
        if (colo.isNotBlank()) append(" · ").append(colo.uppercase())
        if (warp.isNotBlank()) append(" · warp=").append(warp)
    }

    companion object {
        /** Основные узлы Cloudflare в РФ (по коду IATA), по данным сообщества WARP. */
        val RUSSIAN_COLOS = setOf(
            "DME", "SVO", "VKO", "LED", "KJA", "SVX", "OVB", "KZN",
            "ROV", "AER", "KHV", "VVO", "UFA", "PEE", "KGD", "MMK",
        )
    }
}

object Egress {
    private data class Source(val url: String, val referer: String? = null)

    private val sources = listOf(
        // speed.cloudflare.com/meta отдаёт и страну, и узел (colo.iata), и город.
        Source("https://speed.cloudflare.com/meta", "https://speed.cloudflare.com"),
        Source("https://www.cloudflare.com/cdn-cgi/trace"),
        Source("https://1.1.1.1/cdn-cgi/trace"),
    )

    suspend fun check(timeoutMs: Int = 4_000): EgressInfo? = withContext(Dispatchers.IO) {
        val deadline = System.currentTimeMillis() + timeoutMs
        for (src in sources) {
            val remain = (deadline - System.currentTimeMillis()).toInt()
            if (remain < 400) break
            val text = runCatching { fetch(src.url, src.referer, minOf(remain, 3_000)) }.getOrNull()
                ?.takeIf { it.isNotBlank() } ?: continue
            val info = if (src.url.endsWith("/meta")) parseMeta(text) else parseTrace(text)
            if (info != null && (info.ip.isNotBlank() || info.loc.isNotBlank() || info.colo.isNotBlank())) {
                return@withContext info
            }
        }
        null
    }

    internal fun parseMeta(body: String): EgressInfo? {
        fun field(name: String): String = Regex("\"$name\"\\s*:\\s*\"([^\"]*)\"")
            .find(body)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val coloBlock = Regex("\"colo\"\\s*:\\s*\\{(.*?)\\}", RegexOption.DOT_MATCHES_ALL)
            .find(body)?.groupValues?.getOrNull(1).orEmpty()
        val iata = Regex("\"iata\"\\s*:\\s*\"([^\"]*)\"")
            .find(coloBlock)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val asn = Regex("\"asn\"\\s*:\\s*\"?([0-9A-Za-z_-]*)\"?")
            .find(body)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val ip = field("clientIp")
        val country = field("country")
        if (ip.isBlank() && country.isBlank() && iata.isBlank()) return null
        return EgressInfo(
            ip = ip,
            loc = country,
            colo = iata,
            warp = field("warp"),
            city = field("city"),
            asn = asn,
            organization = field("asOrganization"),
        )
    }

    internal fun parseTrace(body: String): EgressInfo? {
        val map = body.lineSequence()
            .mapNotNull { line ->
                val idx = line.indexOf('=')
                if (idx <= 0) null else line.substring(0, idx).trim() to line.substring(idx + 1).trim()
            }
            .toMap()
        val ip = map["ip"].orEmpty()
        val loc = map["loc"].orEmpty()
        val colo = map["colo"].orEmpty()
        if (ip.isBlank() && loc.isBlank() && colo.isBlank()) return null
        return EgressInfo(
            ip = ip,
            loc = loc,
            colo = colo,
            warp = map["warp"].orEmpty(),
        )
    }

    private fun fetch(url: String, referer: String?, timeoutMs: Int): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        return try {
            conn.requestMethod = "GET"
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("User-Agent", "BunkerPing/0.5.2")
            if (referer != null) conn.setRequestProperty("Referer", referer)
            val code = conn.responseCode
            if (code !in 200..299) return ""
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }.take(8192)
        } finally {
            conn.disconnect()
        }
    }
}
