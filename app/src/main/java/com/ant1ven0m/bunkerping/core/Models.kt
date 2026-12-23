package com.ant1ven0m.bunkerping.core

data class StoredConfig(
    val id: String,
    val name: String,
    val raw: String,
    val source: String,
    val createdAt: Long,
    val endpoint: String? = null,
    val kind: String = "WireGuard",
)

enum class SplitMode(val key: String, val title: String) {
    ALL("all", "Весь трафик"),
    EXCLUDE("exclude", "Исключить выбранные"),
    INCLUDE("include", "Только выбранные");

    companion object {
        fun fromKey(key: String?): SplitMode = entries.firstOrNull { it.key == key } ?: ALL
    }
}

data class ServiceStatus(
    val id: String,
    val name: String,
    val host: String,
    val port: Int = 443,
    /** true — доступен, false — нет ответа, null — ещё не проверялось/туннель не активен. */
    val ok: Boolean? = null,
    val pingMs: Double? = null,
    val error: String? = null,
)

val DEFAULT_MONITORED_SERVICES = listOf(
    ServiceStatus("telegram", "Telegram", "api.telegram.org"),
    ServiceStatus("instagram", "Instagram", "www.instagram.com"),
    ServiceStatus("youtube", "YouTube", "www.youtube.com"),
    ServiceStatus("gemini", "Gemini", "gemini.google.com"),
)

data class GameProfile(
    val id: String,
    val name: String,
    val targets: List<String>,
)

data class PingResult(
    val target: String,
    val host: String,
    val port: Int,
    val avgMs: Double?,
    val minMs: Double?,
    val maxMs: Double?,
    val jitterMs: Double?,
    val lossPct: Int,
    val method: String,
    val error: String? = null,
) {
    val ok: Boolean get() = avgMs != null
    fun short(): String = if (ok) {
        "${"%.1f".format(avgMs)} мс · джиттер ${"%.1f".format(jitterMs ?: 0.0)} · потери ${lossPct}%"
    } else "нет ответа"
}

data class CandidateResult(
    val endpoint: String,
    val edgeHost: String,
    val rtt: PingResult,
    val rawConfig: String,
    val name: String,
)

/**
 * Выбранный при автоподборе план MASQUE для игры: самый быстрый TCP-эндпоинт
 * для HTTP/2 и признак, что UDP 443 доступен и стоит сначала пробовать HTTP/3.
 */
data class MasquePlan(
    val endpointH2: String = "162.159.198.2",
    val rttMs: Double? = null,
    val preferHttp3: Boolean = false,
) {
    fun toJson(): String = org.json.JSONObject()
        .put("endpointH2", endpointH2)
        .apply { rttMs?.let { put("rttMs", it) } }
        .put("preferHttp3", preferHttp3)
        .toString()

    companion object {
        fun fromJson(json: String): MasquePlan = org.json.JSONObject(json).run {
            MasquePlan(
                endpointH2 = optString("endpointH2").ifBlank { "162.159.198.2" },
                rttMs = if (has("rttMs")) optDouble("rttMs").takeIf { !it.isNaN() } else null,
                preferHttp3 = optBoolean("preferHttp3", false),
            )
        }
    }
}

data class OptimizationResult(
    val baseName: String,
    val directPing: PingResult?,
    val candidates: List<CandidateResult>,
    val chosen: CandidateResult?,
    val chosenStored: StoredConfig?,
    val masquePlan: MasquePlan? = null,
)
