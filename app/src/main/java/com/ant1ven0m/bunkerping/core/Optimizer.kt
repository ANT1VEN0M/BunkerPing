package com.ant1ven0m.bunkerping.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

object Optimizer {
    val WARP_EDGES: List<String> get() = WarpProbe.WARP_EDGES
    val WARP_PORTS: List<Int> get() = WarpProbe.WARP_PORTS

    suspend fun optimize(
        base: StoredConfig,
        profile: GameProfile,
        onProgress: (String) -> Unit = {},
    ): OptimizationResult = withContext(Dispatchers.Default) {
        val parsed = ConfigTools.parse(base.raw)

        onProgress("Замер маршрута до цели ${profile.targets.firstOrNull() ?: "—"}…")
        val directPing = profile.targets.firstOrNull()?.let { NetworkTester.testTarget(it, 3) }

        val isWarp = parsed.host != null && isWarpEdge(parsed.host)
        val candidates = mutableListOf<CandidateResult>()

        if (!isWarp) {
            // Свой сервер (VPS, AmneziaWG, корпоративный WG): эндпоинт менять нельзя,
            // иначе ключи и обфускация перестанут совпадать с сервером.
            onProgress("Проверка сервера ${parsed.endpoint ?: "—"}…")
            val host = parsed.host ?: ""
            val port = parsed.port ?: 51820
            val rtt = if (host.isNotBlank()) NetworkTester.testHost(host, port, 3)
            else PingResult(parsed.endpoint ?: "—", host, port, null, null, null, null, 100, "—", "Endpoint не указан")
            val raw = ConfigTools.withKeepalive(base.raw, 15)
            candidates.add(
                CandidateResult(
                    endpoint = parsed.endpoint ?: "—",
                    edgeHost = host,
                    rtt = rtt,
                    rawConfig = raw,
                    name = "${base.name} · auto",
                )
            )
        } else {
            val endpoints = WarpProbe.candidateEndpoints(parsed.endpoint)
            onProgress("Проверка WARP настоящим рукопожатием: ${endpoints.size} вариантов…")
            val outcomes = WarpProbe.probeEndpoints(
                parsed = parsed,
                endpoints = endpoints,
                timeoutMs = 1100,
                parallelism = 8,
                stopOnFirstSuccess = false,
                onProgress = { checked, total ->
                    onProgress("Проверка WARP (handshake): $checked/$total…")
                },
            )
            val working = outcomes.filter { it.ok }.sortedBy { it.rttMs ?: Double.MAX_VALUE }
            working.take(4).forEach { o ->
                val endpoint = o.endpoint
                val raw = ConfigTools.withKeepalive(ConfigTools.withEndpoint(base.raw, endpoint), 15)
                val rtt = PingResult(
                    target = endpoint,
                    host = o.host,
                    port = o.port,
                    avgMs = o.rttMs,
                    minMs = o.rttMs,
                    maxMs = o.rttMs,
                    jitterMs = 0.0,
                    lossPct = 0,
                    method = "WG-handshake",
                )
                candidates.add(
                    CandidateResult(
                        endpoint = endpoint,
                        edgeHost = o.host,
                        rtt = rtt,
                        rawConfig = raw,
                        name = "${base.name} · auto",
                    )
                )
            }
            if (candidates.isEmpty()) {
                val ep = parsed.endpoint ?: "162.159.195.1:2408"
                val host = parsed.host ?: "162.159.195.1"
                val port = parsed.port ?: 2408
                val failed = outcomes.firstOrNull { it.endpoint == ep }
                candidates.add(
                    CandidateResult(
                        endpoint = ep,
                        edgeHost = host,
                        rtt = PingResult(
                            target = ep, host = host, port = port,
                            avgMs = null, minMs = null, maxMs = null, jitterMs = null,
                            lossPct = 100, method = "WG-handshake",
                            error = failed?.error ?: "нет ответа",
                        ),
                        rawConfig = ConfigTools.withKeepalive(base.raw, 15),
                        name = "${base.name} · auto",
                    )
                )
            }
        }

        val sorted = candidates.sortedWith(
            compareBy<CandidateResult>({ if (it.rtt.ok) 0 else 1 }, { it.rtt.avgMs ?: Double.MAX_VALUE })
        )
        val chosen = sorted.firstOrNull { it.rtt.ok }
        val chosenStored = chosen?.let {
            StoredConfig(
                id = UUID.randomUUID().toString(),
                name = "${base.name} · ${it.endpoint}",
                raw = it.rawConfig,
                source = "auto",
                createdAt = System.currentTimeMillis(),
                endpoint = it.endpoint,
                kind = ConfigTools.configKind(it.rawConfig),
            )
        }
        OptimizationResult(
            baseName = base.name,
            directPing = directPing,
            candidates = sorted,
            chosen = chosen,
            chosenStored = chosenStored,
        )
    }

    fun isWarpEdge(host: String): Boolean = WarpProbe.isWarpHost(host)
}
