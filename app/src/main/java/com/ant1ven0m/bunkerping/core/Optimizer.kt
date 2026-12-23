package com.ant1ven0m.bunkerping.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.UUID

object Optimizer {
    val WARP_EDGES = listOf(
        "162.159.192.1", "162.159.193.1", "162.159.195.1",
        "188.114.96.1", "188.114.97.1", "188.114.98.1", "188.114.99.1",
        "162.159.192.2",
    )
    val WARP_PORTS = listOf(880, 2408, 443, 500, 1701, 4500)

    suspend fun optimize(
        base: StoredConfig,
        profile: GameProfile,
        onProgress: (String) -> Unit = {},
    ): OptimizationResult = coroutineScope {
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
            onProgress("Проверка ${WARP_EDGES.size} WARP-эндпоинтов…")
            val edgeProbes = WARP_EDGES.map { edge ->
                async(Dispatchers.IO) {
                    edge to NetworkTester.testEdge(edge, 443, 2)
                }
            }.awaitAll()

            val rankedEdges = edgeProbes
                .filter { it.second.ok }
                .sortedBy { it.second.avgMs ?: Double.MAX_VALUE }
            val edgeOutcomes = edgeProbes.associate { it.first to it.second }
            val preferredPort = parsed.port?.takeIf { it in WARP_PORTS } ?: 880

            if (rankedEdges.isNotEmpty()) {
                rankedEdges.take(3).forEach { (edge, rtt) ->
                    val endpoint = "$edge:$preferredPort"
                    val raw = ConfigTools.withKeepalive(ConfigTools.withEndpoint(base.raw, endpoint), 15)
                    candidates.add(
                        CandidateResult(
                            endpoint = endpoint,
                            edgeHost = edge,
                            rtt = rtt,
                            rawConfig = raw,
                            name = "${base.name} · auto",
                        )
                    )
                }
                // Если в исходнике нестандартный порт, добавляем стандартные для лучшего edge.
                if (parsed.port != null && parsed.port !in WARP_PORTS) {
                    val bestEdge = rankedEdges.first().first
                    val bestRtt = rankedEdges.first().second
                    listOf(880, 2408).forEach { port ->
                        val endpoint = "$bestEdge:$port"
                        val raw = ConfigTools.withKeepalive(ConfigTools.withEndpoint(base.raw, endpoint), 15)
                        candidates.add(
                            CandidateResult(
                                endpoint = endpoint,
                                edgeHost = bestEdge,
                                rtt = bestRtt,
                                rawConfig = raw,
                                name = "${base.name} · auto",
                            )
                        )
                    }
                }
            }

            // Текущий endpoint пользователя тоже участвует в сравнении.
            if (parsed.endpoint != null && parsed.host != null && edgeOutcomes[parsed.host] != null) {
                val rtt = edgeOutcomes[parsed.host]!!
                val ep = parsed.endpoint
                if (candidates.none { it.endpoint == ep }) {
                    candidates.add(
                        CandidateResult(
                            endpoint = ep,
                            edgeHost = parsed.host,
                            rtt = rtt,
                            rawConfig = ConfigTools.withKeepalive(base.raw, 15),
                            name = "${base.name} · auto",
                        )
                    )
                }
            }

            if (candidates.isEmpty()) {
                val fallbackRtt = NetworkTester.testHost(parsed.host ?: "1.1.1.1", 443, 2)
                val ep = parsed.endpoint ?: "162.159.192.1:880"
                candidates.add(
                    CandidateResult(
                        endpoint = ep,
                        edgeHost = parsed.host ?: "162.159.192.1",
                        rtt = fallbackRtt,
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

    fun isWarpEdge(host: String): Boolean =
        host in WARP_EDGES || host.startsWith("162.159.19") || host.startsWith("162.159.20") ||
            host.startsWith("188.114.9") || host == "engage.cloudflareclient.com"
}
