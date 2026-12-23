package com.ant1ven0m.bunkerping.core

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import com.ant1ven0m.bunkerping.BunkerPingApp
import com.ant1ven0m.bunkerping.MainActivity
import com.ant1ven0m.bunkerping.R

/**
 * Собственный VpnService для MASQUE-туннеля: поднимает TUN-интерфейс и передаёт его
 * fd ядру libmasque.so, а также исключает сокеты ядра из VPN через [protect].
 * Работает в отдельном от wgtunnel сервисе, поэтому перед запуском UDP-туннель
 * wgtunnel останавливается.
 */
class MasqueVpnService : VpnService() {
    private var tunnel: MasqueTunnel? = null
    private var tun: ParcelFileDescriptor? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                teardown()
                stopForegroundCompat()
                MasqueRuntime.idle()
                stopSelf()
            }
            ACTION_START -> {
                startForegroundNotification()
                val routeName = intent.getStringExtra(EXTRA_ROUTE)
                val route = runCatching { MasqueRoute.valueOf(routeName ?: "") }.getOrNull()
                val account = runCatching { Core.store.loadMasqueAccount() }.getOrNull()
                val endpoint = intent.getStringExtra(EXTRA_ENDPOINT)
                if (route == null) {
                    MasqueRuntime.failed(null, "неизвестный маршрут MASQUE")
                } else if (account == null) {
                    MasqueRuntime.failed(route, "нет данных MASQUE-аккаунта")
                } else {
                    startRoute(route, account, endpoint)
                }
            }
            else -> {
                teardown()
                stopForegroundCompat()
                MasqueRuntime.idle()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun startRoute(route: MasqueRoute, account: MasqueAccount, endpointOverride: String?) {
        teardown()
        val established = try {
            val builder = Builder()
                .setSession("BunkerPing")
                .setMtu(MTU)
                .addAddress(account.addressV4, 32)
                .addRoute("0.0.0.0", 0)
                .addDnsServer("1.1.1.1")
            if (account.addressV6.isNotBlank()) {
                runCatching {
                    builder.addAddress(account.addressV6, 128)
                    builder.addRoute("::", 0)
                }
            }
            applySplitTunnel(builder)
            builder.establish()
        } catch (e: Exception) {
            null
        }
        if (established == null) {
            MasqueRuntime.failed(route, "не удалось создать VPN-интерфейс (проверьте разрешение VPN)")
            return
        }
        tun = established
        MasqueRuntime.connecting(route)

        var everConnected = false
        val core = MasqueTunnel(
            context = this,
            protect = { fd -> runCatching { protect(fd) }.getOrDefault(false) },
            onConnected = {
                everConnected = true
                MasqueRuntime.connected(route)
            },
            onDisconnected = { error ->
                if (everConnected) {
                    // Ядро само переподключается (AlwaysReconnect=true); ждём восстановления.
                    MasqueRuntime.reconnecting(route, error)
                } else {
                    // Первичная попытка не удалась (например, TLS handshake failure):
                    // ядро повторит через 1 с, а контроллер ждёт до общего таймаута.
                    MasqueRuntime.noteError(route, error)
                }
            },
            onStats = { rx, tx -> MasqueRuntime.stats(rx, tx) },
            onFatal = { error -> MasqueRuntime.failed(route, error) },
        )
        tunnel = core
        if (!core.available) {
            MasqueRuntime.failed(route, "libmasque.so не найден для этой архитектуры")
            teardown()
            return
        }
        val endpoint = when {
            !endpointOverride.isNullOrBlank() -> endpointOverride
            // Официальный HTTP/2-эндпоинт WARP; endpoint из регистрации предназначен для HTTP/3.
            route.http2 -> "${Optimizer.DEFAULT_MASQUE_H2}:443"
            account.endpointV4.isNotBlank() -> "${account.endpointV4}:443"
            account.endpointV6.isNotBlank() -> "[${account.endpointV6}]:443"
            else -> "${Optimizer.DEFAULT_MASQUE_H2}:443"
        }
        try {
            core.start(
                tun = established,
                account = account,
                route = route,
                sni = WarpMasks.randomRuSni(),
                mtu = MTU,
                endpoint = endpoint,
            )
        } catch (e: Exception) {
            MasqueRuntime.failed(route, "ошибка запуска MASQUE: ${e.message ?: e.javaClass.simpleName}")
            teardown()
        }
    }

    private fun applySplitTunnel(builder: Builder) {
        val mode = runCatching { Core.store.loadSplitMode() }.getOrDefault(SplitMode.ALL)
        val packages = runCatching { Core.store.loadSplitPackages() }.getOrDefault(emptySet())
        if (mode == SplitMode.ALL || packages.isEmpty()) return
        when (mode) {
            SplitMode.EXCLUDE -> packages.forEach { pkg ->
                if (pkg != packageName) runCatching { builder.addDisallowedApplication(pkg) }
            }
            SplitMode.INCLUDE -> {
                var added = 0
                (packages + packageName).forEach { pkg ->
                    runCatching { builder.addAllowedApplication(pkg) }.onSuccess { added++ }
                }
                // Если ни одно приложение не найдено, не режем весь трафик.
                if (added == 0) return
            }
            SplitMode.ALL -> Unit
        }
    }

    private fun teardown() {
        runCatching { tunnel?.stop() }
        tunnel = null
        runCatching { tun?.close() }
        tun = null
    }

    override fun onRevoke() {
        teardown()
        stopForegroundCompat()
        MasqueRuntime.idle()
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        teardown()
        if (MasqueRuntime.phase.value != MasquePhase.IDLE) {
            MasqueRuntime.idle()
        }
        stopForegroundCompat()
        super.onDestroy()
    }

    private fun startForegroundNotification() {
        val notificationIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            this,
            10,
            notificationIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(this, BunkerPingApp.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("BunkerPing")
            .setContentText("WARP MASQUE активен")
            .setContentIntent(pending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        runCatching {
            getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        }
    }

    companion object {
        const val ACTION_START = "com.ant1ven0m.bunkerping.action.MASQUE_START"
        const val ACTION_STOP = "com.ant1ven0m.bunkerping.action.MASQUE_STOP"
        const val EXTRA_ROUTE = "route"
        const val EXTRA_ENDPOINT = "endpoint"
        const val NOTIFICATION_ID = 1003
        const val MTU = 1280
    }
}
