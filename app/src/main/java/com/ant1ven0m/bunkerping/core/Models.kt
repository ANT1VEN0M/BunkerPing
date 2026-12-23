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

data class OptimizationResult(
    val baseName: String,
    val directPing: PingResult?,
    val candidates: List<CandidateResult>,
    val chosen: CandidateResult?,
    val chosenStored: StoredConfig?,
)
