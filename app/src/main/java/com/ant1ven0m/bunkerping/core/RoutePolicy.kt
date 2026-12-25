package com.ant1ven0m.bunkerping.core

/**
 * Оценка маршрута по реальному пингу через туннель и фактическому выходу Cloudflare.
 *
 * Раньше выбирался маршрут с минимальным handshake RTT до edge, но это ничего не говорит
 * о пути до игры: один и тот же edge может выходить через Москву (DME) или Франкфурт (FRA).
 * Поэтому итоговый балл = пинг до цели + джиттер/потери + штраф за плохой выход.
 */
data class RouteEvaluation(
    val ping: PingResult?,
    val egress: EgressInfo?,
    val scoreMs: Double,
    val penaltyMs: Double,
    val acceptable: Boolean,
    val summary: String,
)

object RoutePolicy {
    /** Маршрут считается хорошим, если итоговый балл не выше этого порога. */
    const val ACCEPT_SCORE_MS = 65.0
    const val GOOD_PING_MS = 70.0
    const val HIGH_PING_MS = 85.0
    const val NO_PING_SCORE_MS = 9_999.0

    /**
     * Штраф за выход/узел, который заведомо портит игру:
     * - Supercell блокирует RU/BY по стране выхода;
     * - Roblox и Supercell плохо ходят через российские узлы (DME и др.);
     * - для остальных игр российский узел тоже нежелателен, но менее критичен.
     */
    fun routePenaltyMs(profileId: String?, egress: EgressInfo?): Double {
        if (egress == null) return 0.0
        val loc = egress.loc.uppercase()
        val colo = egress.colo.uppercase()
        val blocked = loc == "RU" || loc == "BY"
        val ruNode = colo in EgressInfo.RUSSIAN_COLOS
        val supercell = GameRouting.isSupercellProfile(profileId)
        val roblox = profileId == "roblox"
        return when {
            supercell && blocked -> 250.0
            supercell && ruNode -> 120.0
            roblox && (blocked || ruNode) -> 60.0
            ruNode -> 25.0
            blocked -> 20.0
            else -> 0.0
        }
    }

    /** Пинг с учётом стабильности: джиттер и потери важнее случайного минимума. */
    fun effectivePingMs(ping: PingResult?): Double? {
        val avg = ping?.takeIf { it.ok }?.avgMs ?: return null
        val jitter = ping.jitterMs ?: 0.0
        val loss = (ping.lossPct ?: 0).coerceIn(0, 100)
        return avg + jitter * 0.5 + loss * 1.0
    }

    fun scoreMs(ping: PingResult?, egress: EgressInfo?, profileId: String?): Double {
        val effective = effectivePingMs(ping) ?: return NO_PING_SCORE_MS
        return effective + routePenaltyMs(profileId, egress)
    }

    fun evaluate(ping: PingResult?, egress: EgressInfo?, profileId: String?): RouteEvaluation {
        val penalty = routePenaltyMs(profileId, egress)
        val score = scoreMs(ping, egress, profileId)
        val acceptable = score <= ACCEPT_SCORE_MS
        return RouteEvaluation(
            ping = ping,
            egress = egress,
            scoreMs = score,
            penaltyMs = penalty,
            acceptable = acceptable,
            summary = summary(ping, egress, penalty),
        )
    }

    fun better(a: RouteEvaluation?, b: RouteEvaluation?): Boolean {
        if (a == null) return b != null
        if (b == null) return false
        return a.scoreMs < b.scoreMs
    }

    fun summary(ping: PingResult?, egress: EgressInfo?, penaltyMs: Double): String = buildString {
        val ms = ping?.takeIf { it.ok }?.avgMs
        if (ms != null) {
            append("%.0f мс".format(ms))
            ping.jitterMs?.let { if (it >= 1.0) append(" · джиттер %.0f".format(it)) }
            if (ping.lossPct > 0) append(" · потери ${ping.lossPct}%")
        } else {
            append("нет пинга")
        }
        if (egress != null) append(" · выход ").append(egress.short())
        if (penaltyMs > 0) append(" · штраф +%.0f".format(penaltyMs))
    }
}
