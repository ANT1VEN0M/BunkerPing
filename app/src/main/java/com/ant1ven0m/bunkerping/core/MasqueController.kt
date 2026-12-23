package com.ant1ven0m.bunkerping.core

import android.content.Intent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Управляет запуском [MasqueVpnService] по маршрутам MASQUE и ожиданием подключения.
 * Если сохранён [MasquePlan] автоподбора, сначала пробует самый быстрый TCP-эндпоинт
 * и (когда UDP в сети доступен) HTTP/3 — он даёт меньший пинг в играх, чем HTTP/2.
 */
object MasqueController {
    private const val CONNECT_TIMEOUT_MS = 8_000L
    private const val HTTP3_TIMEOUT_MS = 3_500L

    private data class Attempt(
        val route: MasqueRoute,
        val endpoint: String?,
    )

    /** Пробует маршруты по очереди; возвращает первый, через который MASQUE подключился. */
    suspend fun connect(
        account: MasqueAccount,
        plan: MasquePlan? = null,
        onProgress: (String) -> Unit = {},
    ): Result<MasqueRoute> = withContext(Dispatchers.IO) {
        val h3Endpoints = h3Endpoints(account)
        val routes = if (plan?.preferHttp3 == true) {
            listOf(
                MasqueRoute.HTTP3_PLAIN, MasqueRoute.HTTP3,
                MasqueRoute.HTTP2, MasqueRoute.HTTP2_OFFICIAL,
            )
        } else {
            listOf(
                MasqueRoute.HTTP2, MasqueRoute.HTTP2_OFFICIAL,
                MasqueRoute.HTTP3_PLAIN, MasqueRoute.HTTP3,
            )
        }
        val attempts = routes.flatMap { route ->
            val endpoints = when (route) {
                MasqueRoute.HTTP2 -> h2Endpoints(plan)
                MasqueRoute.HTTP2_OFFICIAL -> listOf(
                    "162.159.198.2:443",
                    "162.159.198.1:443",
                )
                else -> h3Endpoints
            }
            endpoints.map { Attempt(route, it) }
        }
        var lastError = "нет доступных маршрутов"
        for (attempt in attempts) {
            stopAndWait()
            val target = attempt.endpoint?.substringBefore(':') ?: "auto"
            onProgress("WARP MASQUE (${attempt.route.title}, $target): подключение…")
            // HTTP/3 по заблокированному UDP ждёт дольше, чем нужно для быстрого
            // перехода на надёжный HTTP/2 поверх TCP 443.
            val timeout = if (attempt.route.http2) CONNECT_TIMEOUT_MS else HTTP3_TIMEOUT_MS
            if (attempt(attempt.route, attempt.endpoint, timeout)) {
                return@withContext Result.success(attempt.route)
            }
            lastError = MasqueRuntime.lastError ?: "таймаут ${attempt.route.title}"
        }
        stopAndWait()
        Result.failure(IllegalStateException("MASQUE: $lastError"))
    }

    private fun h2Endpoints(plan: MasquePlan?): List<String> = buildList {
        // HTTP/2-маршрут маскирует SNI под российский сайт; такой TLS принимает
        // только 162.159.198.2. Старый план с другим адресом игнорируем.
        val planned = plan?.endpointH2?.trim()?.takeIf { it.isNotBlank() }
        if (planned == Optimizer.DEFAULT_MASQUE_H2) {
            add("$planned:443")
        }
        add("${Optimizer.DEFAULT_MASQUE_H2}:443")
    }.distinct()

    private fun h3Endpoints(account: MasqueAccount): List<String> = buildList {
        account.endpointV4.trim().takeIf { it.isNotBlank() }?.let { add("$it:443") }
        if (isEmpty()) {
            account.endpointV6.trim().takeIf { it.isNotBlank() }?.let { add("[$it]:443") }
        }
        if (isEmpty()) add("${Optimizer.DEFAULT_MASQUE_H2}:443")
    }.distinct().take(1)

    private suspend fun attempt(route: MasqueRoute, endpoint: String?, timeoutMs: Long): Boolean {
        val context = Core.appContext
        val intent = Intent(context, MasqueVpnService::class.java).apply {
            action = MasqueVpnService.ACTION_START
            putExtra(MasqueVpnService.EXTRA_ROUTE, route.name)
            if (!endpoint.isNullOrBlank()) putExtra(MasqueVpnService.EXTRA_ENDPOINT, endpoint)
        }
        try {
            context.startForegroundService(intent)
        } catch (e: Exception) {
            MasqueRuntime.failed(route, "не удалось запустить MASQUE-сервис: ${e.message ?: e.javaClass.simpleName}")
            return false
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            when (MasqueRuntime.phase.value) {
                MasquePhase.CONNECTED -> if (MasqueRuntime.route == route) return true
                MasquePhase.FAILED -> return false
                else -> Unit
            }
            delay(100)
        }
        val detail = MasqueRuntime.lastError?.takeIf { it.isNotBlank() }
        MasqueRuntime.failed(
            route,
            "таймаут подключения ${route.title} (${timeoutMs / 1000} с)" +
                (if (detail != null) ": $detail" else ""),
        )
        return false
    }

    /** Останавливает MASQUE-сервис и ждёт, пока TUN будет освобождён. */
    suspend fun stopAndWait() {
        if (MasqueRuntime.phase.value == MasquePhase.IDLE) return
        sendStop()
        val deadline = System.currentTimeMillis() + 2_000
        while (System.currentTimeMillis() < deadline && MasqueRuntime.phase.value != MasquePhase.IDLE) {
            delay(50)
        }
        delay(150)
    }

    /** Быстрая остановка без ожидания — для обработчиков состояния. */
    fun stopAsync() {
        sendStop()
    }

    private fun sendStop() {
        val context = Core.appContext
        val intent = Intent(context, MasqueVpnService::class.java).setAction(MasqueVpnService.ACTION_STOP)
        try {
            context.startService(intent)
        } catch (_: Exception) {
            runCatching { context.stopService(intent) }
        }
    }
}
