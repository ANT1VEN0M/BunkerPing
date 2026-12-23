package com.ant1ven0m.bunkerping.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class MasquePhase { IDLE, CONNECTING, CONNECTED, FAILED }

/**
 * Общее состояние MASQUE-туннеля: его обновляет [MasqueVpnService] и [MasqueTunnel],
 * а [Core] и [MasqueController] читают из тех же потоков.
 */
object MasqueRuntime {
    private val _phase = MutableStateFlow(MasquePhase.IDLE)
    val phase: StateFlow<MasquePhase> = _phase.asStateFlow()

    private val _stats = MutableStateFlow(0L to 0L)
    val stats: StateFlow<Pair<Long, Long>> = _stats.asStateFlow()

    @Volatile
    var route: MasqueRoute? = null
        private set

    @Volatile
    var lastError: String? = null
        private set

    internal fun connecting(route: MasqueRoute) {
        this.route = route
        lastError = null
        _stats.value = 0L to 0L
        _phase.value = MasquePhase.CONNECTING
    }

    internal fun connected(route: MasqueRoute) {
        this.route = route
        lastError = null
        _phase.value = MasquePhase.CONNECTED
    }

    /** Соединение было установлено, но оборвалось: ядро переподключается, не считаем это финальной ошибкой. */
    internal fun reconnecting(route: MasqueRoute, error: String?) {
        this.route = route
        lastError = error?.takeIf { it.isNotBlank() }
        _phase.value = MasquePhase.CONNECTING
    }

    /** Запоминает последнюю ошибку попытки, не меняя фазу (ядро продолжает ретраи). */
    internal fun noteError(route: MasqueRoute, error: String?) {
        this.route = route
        lastError = error?.takeIf { it.isNotBlank() }
    }

    internal fun failed(route: MasqueRoute?, error: String?) {
        if (route != null) this.route = route
        lastError = error?.takeIf { it.isNotBlank() } ?: "неизвестная ошибка"
        _phase.value = MasquePhase.FAILED
    }

    internal fun idle() {
        route = null
        _stats.value = 0L to 0L
        _phase.value = MasquePhase.IDLE
    }

    internal fun stats(rx: Long, tx: Long) {
        _stats.value = rx to tx
    }
}
