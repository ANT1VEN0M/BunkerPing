package com.ant1ven0m.bunkerping.core

import android.content.Intent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Управляет запуском [MasqueVpnService] по маршрутам MASQUE и ожиданием подключения.
 */
object MasqueController {
    private const val CONNECT_TIMEOUT_MS = 8_000L

    /** Пробует маршруты по очереди; возвращает первый, через который MASQUE подключился. */
    suspend fun connect(
        account: MasqueAccount,
        onProgress: (String) -> Unit = {},
    ): Result<MasqueRoute> = withContext(Dispatchers.IO) {
        var lastError = "нет доступных маршрутов"
        for (route in MasqueRoute.entries) {
            stopAndWait()
            onProgress("WARP MASQUE (${route.title}): подключение…")
            if (attempt(route)) {
                return@withContext Result.success(route)
            }
            lastError = MasqueRuntime.lastError ?: "таймаут ${route.title}"
        }
        stopAndWait()
        Result.failure(IllegalStateException("MASQUE: $lastError"))
    }

    private suspend fun attempt(route: MasqueRoute): Boolean {
        val context = Core.appContext
        val intent = Intent(context, MasqueVpnService::class.java).apply {
            action = MasqueVpnService.ACTION_START
            putExtra(MasqueVpnService.EXTRA_ROUTE, route.name)
        }
        try {
            context.startForegroundService(intent)
        } catch (e: Exception) {
            MasqueRuntime.failed(route, "не удалось запустить MASQUE-сервис: ${e.message ?: e.javaClass.simpleName}")
            return false
        }
        val deadline = System.currentTimeMillis() + CONNECT_TIMEOUT_MS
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
            "таймаут подключения ${route.title} (${CONNECT_TIMEOUT_MS / 1000} с)" +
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
