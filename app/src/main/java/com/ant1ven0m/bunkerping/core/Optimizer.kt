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
        account: MasqueAccount? = null,
        onProgress: (String) -> Unit = {},
    ): OptimizationResult = withContext(Dispatchers.Default) {
        val parsed = ConfigTools.parse(base.raw)
        val baseRoot = base.name.substringBefore(" · ").ifBlank { base.name }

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
            val raw = ConfigTools.withKeepalive(base.raw, 10)
            candidates.add(
                CandidateResult(
                    endpoint = parsed.endpoint ?: "—",
                    edgeHost = host,
                    rtt = rtt,
                    rawConfig = raw,
                    name = "$baseRoot · auto",
                )
            )
        } else {
            val endpoints = WarpProbe.candidateEndpoints(parsed.endpoint).take(192)
            val rawIsAmnezia = ConfigTools.isAmneziaRaw(base.raw)
            val awgRaw = if (rawIsAmnezia) base.raw else ConfigTools.withAmneziaObfuscation(base.raw)
            val awgParsed = if (rawIsAmnezia) parsed else ConfigTools.parse(awgRaw)

            suspend fun outcomesFor(parsedInfo: ParsedConfigInfo, label: String): List<WarpProbe.Outcome> {
                return WarpProbe.probeEndpoints(
                    parsed = parsedInfo,
                    endpoints = endpoints,
                    timeoutMs = 750,
                    parallelism = 32,
                    stopOnFirstSuccess = false,
                    onProgress = { checked, total ->
                        onProgress("Проверка $label (handshake): $checked/$total…")
                    },
                )
            }

            // Сначала проверяем обычный WG, а при отсутствии ответов — AmneziaWG-вариант.
            var activeRaw = base.raw
            var method = "WG-handshake"
            var outcomes: List<WarpProbe.Outcome>
            if (rawIsAmnezia) {
                onProgress("Проверка AmneziaWG (handshake): ${endpoints.size} вариантов…")
                outcomes = outcomesFor(parsed, "AmneziaWG")
                method = "AmneziaWG-handshake"
            } else {
                onProgress("Проверка WARP WG (handshake): ${endpoints.size} вариантов…")
                outcomes = outcomesFor(parsed, "WG")
                if (outcomes.none { it.ok }) {
                    onProgress("Обычный WG не ответил, проверяем AmneziaWG (QUIC I1)…")
                    val awgOutcomes = outcomesFor(awgParsed, "AmneziaWG")
                    if (awgOutcomes.any { it.ok }) {
                        outcomes = awgOutcomes
                        activeRaw = awgRaw
                        method = "AmneziaWG-handshake"
                    } else {
                        outcomes = outcomes + awgOutcomes
                    }
                }
            }

            val working = outcomes.filter { it.ok }.sortedBy { it.rttMs ?: Double.MAX_VALUE }
            // Оставляем только эндпоинты в узком «низком» коридоре от лучшего RTT,
            // чтобы автоподбор не выбрал случайно медленный маршрут.
            val bestRtt = working.firstOrNull()?.rttMs ?: Double.MAX_VALUE
            val lowPing = working.filter { o ->
                val rtt = o.rttMs ?: Double.MAX_VALUE
                rtt - bestRtt <= LOW_PING_BAND_MS
            }
            lowPing.take(6).forEach { o ->
                val endpoint = o.endpoint
                val raw = ConfigTools.withKeepalive(ConfigTools.withEndpoint(activeRaw, endpoint), 10)
                val rtt = PingResult(
                    target = endpoint,
                    host = o.host,
                    port = o.port,
                    avgMs = o.rttMs,
                    minMs = o.rttMs,
                    maxMs = o.rttMs,
                    jitterMs = 0.0,
                    lossPct = 0,
                    method = method,
                )
                candidates.add(
                    CandidateResult(
                        endpoint = endpoint,
                        edgeHost = o.host,
                        rtt = rtt,
                        rawConfig = raw,
                        name = "$baseRoot · auto",
                    )
                )
            }
            if (candidates.isEmpty()) {
                val ep = parsed.endpoint ?: "188.114.96.1:880"
                val host = parsed.host ?: "188.114.96.1"
                val port = parsed.port ?: 880
                val failed = outcomes.firstOrNull { it.endpoint == ep } ?: outcomes.firstOrNull { !it.ok }
                candidates.add(
                    CandidateResult(
                        endpoint = ep,
                        edgeHost = host,
                        rtt = PingResult(
                            target = ep, host = host, port = port,
                            avgMs = null, minMs = null, maxMs = null, jitterMs = null,
                            lossPct = 100, method = method,
                            error = failed?.error ?: "нет ответа",
                        ),
                        rawConfig = ConfigTools.withKeepalive(ConfigTools.withEndpoint(activeRaw, ep), 10),
                        name = "$baseRoot · auto",
                    )
                )
            }
        }

        // Даже если UDP WARP заблокирован, подбор должен выбрать лучший путь MASQUE
        // для игры: измеряем TCP 443 до эндпоинтов и запоминаем предпочтение HTTP/3,
        // когда UDP в сети работает.
        val masquePlan = if (isWarp) {
            // HTTP/3 (QUIC поверх UDP 443) имеет смысл, только когда UDP в сети
            // действительно открыт хотя бы на нескольких эндпоинтах. Если ответил
            // один адрес из сотни, надёжнее сразу идти HTTP/2 поверх TCP 443.
            buildMasquePlan(
                preferHttp3 = candidates.count { it.rtt.ok } >= 3,
                onProgress = onProgress,
            )
        } else {
            null
        }

        val sorted = candidates.sortedWith(
            compareBy<CandidateResult>({ if (it.rtt.ok) 0 else 1 }, { it.rtt.avgMs ?: Double.MAX_VALUE })
        )
        val chosen = sorted.firstOrNull { it.rtt.ok }
        val chosenStored = chosen?.let {
            StoredConfig(
                id = UUID.randomUUID().toString(),
                name = "$baseRoot · ${it.endpoint}",
                raw = it.rawConfig,
                source = "auto",
                createdAt = System.currentTimeMillis(),
                endpoint = it.endpoint,
                kind = ConfigTools.configKind(it.rawConfig),
            )
        }
        OptimizationResult(
            baseName = baseRoot,
            directPing = directPing,
            candidates = sorted,
            chosen = chosen,
            chosenStored = chosenStored,
            masquePlan = masquePlan,
        )
    }

    /**
     * Эндпоинт для HTTP/2. Маскировочный SNI (под российский сайт) принимает
     * только 162.159.198.2; 162.159.198.1 отвечает лишь на официальный SNI.
     */
    internal fun masqueH2Candidates(): List<String> = listOf(DEFAULT_MASQUE_H2)

    private suspend fun buildMasquePlan(
        preferHttp3: Boolean,
        onProgress: (String) -> Unit,
    ): MasquePlan {
        val hosts = masqueH2Candidates()
        onProgress("Автоподбор MASQUE (TCP 443): ${hosts.joinToString(", ")}…")
        val measured = hosts.map { host ->
            host to NetworkTester.testTcpHost(host, 443, 3)
        }
        val best = measured
            .filter { it.second.ok }
            .minByOrNull { it.second.avgMs ?: Double.MAX_VALUE }
        return MasquePlan(
            endpointH2 = best?.first ?: DEFAULT_MASQUE_H2,
            rttMs = best?.second?.avgMs,
            preferHttp3 = preferHttp3,
        )
    }

    fun isWarpEdge(host: String): Boolean = WarpProbe.isWarpHost(host)

    const val DEFAULT_MASQUE_H2 = "162.159.198.2"
    private const val LOW_PING_BAND_MS = 25.0
}
