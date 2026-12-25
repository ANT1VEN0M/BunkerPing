package com.ant1ven0m.bunkerping.core

/**
 * Запоминает удачные маршруты для конкретной сети и профиля игры.
 * При следующем подключении сначала проверяется сохранённый endpoint: если он
 * всё ещё даёт низкий пинг и хороший выход, полный скан не нужен.
 *
 * Формат хранения простой (строки через таб), чтобы не зависеть от Android JSON
 * и легко шифроваться в SecureStore.
 */
class RouteBook(
    private val entries: MutableList<Entry> = mutableListOf(),
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
) {
    data class Entry(
        val network: String,
        val profileId: String,
        val endpoint: String,
        val scoreMs: Double,
        val okAt: Long,
    )

    fun top(network: String, profileId: String, limit: Int = 2): List<String> {
        val now = nowProvider()
        return entries.asSequence()
            .filter { it.network == network && it.profileId == profileId && now - it.okAt < TTL_MS }
            .sortedWith(compareBy<Entry> { it.scoreMs }.thenByDescending { it.okAt })
            .map { it.endpoint }
            .distinct()
            .take(limit.coerceAtLeast(1))
            .toList()
    }

    fun remember(network: String, profileId: String, endpoint: String, scoreMs: Double) {
        if (endpoint.isBlank()) return
        val now = nowProvider()
        entries.removeAll {
            it.network == network && it.profileId == profileId && it.endpoint == endpoint
        }
        entries.add(Entry(network, profileId, endpoint, scoreMs, now))
        trim(now)
    }

    fun forget(network: String, profileId: String, endpoint: String) {
        entries.removeAll {
            it.network == network && it.profileId == profileId && it.endpoint == endpoint
        }
    }

    private fun trim(now: Long) {
        entries.removeAll { now - it.okAt >= TTL_MS }
        val keys = entries.groupBy { it.network to it.profileId }
        keys.forEach { (key, list) ->
            if (list.size > MAX_PER_PROFILE) {
                val keep = list.sortedBy { it.scoreMs }.take(MAX_PER_PROFILE).toSet()
                entries.removeAll { it.network == key.first && it.profileId == key.second && it !in keep }
            }
        }
        while (entries.size > MAX_TOTAL) {
            val oldest = entries.minByOrNull { it.okAt } ?: break
            entries.remove(oldest)
        }
    }

    fun encode(): String = entries.joinToString("\n") { e ->
        listOf(
            e.network.replace('\t', ' ').replace('\n', ' '),
            e.profileId.replace('\t', ' ').replace('\n', ' '),
            e.endpoint.replace('\t', ' ').replace('\n', ' '),
            e.scoreMs.toString(),
            e.okAt.toString(),
        ).joinToString("\t")
    }

    companion object {
        const val TTL_MS = 3L * 24 * 3600 * 1000
        const val MAX_PER_PROFILE = 4
        const val MAX_TOTAL = 48

        fun decode(text: String): RouteBook {
            val out = mutableListOf<Entry>()
            text.lineSequence().forEach { line ->
                val parts = line.split('\t')
                if (parts.size != 5) return@forEach
                val score = parts[3].toDoubleOrNull() ?: return@forEach
                val at = parts[4].toLongOrNull() ?: return@forEach
                if (parts[0].isNotBlank() && parts[1].isNotBlank() && parts[2].isNotBlank()) {
                    out.add(Entry(parts[0], parts[1], parts[2], score, at))
                }
            }
            return RouteBook(out.toMutableList())
        }
    }
}
