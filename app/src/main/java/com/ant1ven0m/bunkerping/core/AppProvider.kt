package com.ant1ven0m.bunkerping.core

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.ant1ven0m.bunkerping.BunkerPingApp
import com.ant1ven0m.bunkerping.MainActivity
import com.ant1ven0m.bunkerping.R
import com.wgtunnel.backend.AndroidApplicationProvider
import com.wgtunnel.backend.Tunnel
import com.wgtunnel.backend.state.BackendStatus

class AppProvider(
    override val context: Context,
    private val onRefresh: () -> Unit,
) : AndroidApplicationProvider {
    override val vpnNotificationId: Int = 1001
    override val proxyNotificationId: Int = 1002

    override val vpnInitNotification: Notification
        get() = buildNotification("Подготовка VPN…")
    override val proxyInitNotification: Notification
        get() = buildNotification("Подготовка туннеля…")

    override fun createVpnConfigurePendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    override suspend fun buildVpnPersistentNotification(status: BackendStatus): Notification {
        val active = status.activeTunnels[Core.TUNNEL_ID] ?: status.activeTunnels.values.firstOrNull()
        val text = when (val st = active?.transportState) {
            is Tunnel.State.Up.Healthy -> "Подключено: ${active.tunnel?.name ?: "VPN"}"
            is Tunnel.State.Up.HandshakeFailure -> "Ожидание рукопожатия: ${active.tunnel?.name ?: "VPN"}"
            Tunnel.State.Starting -> "Подключение: ${active?.tunnel?.name ?: "VPN"}"
            Tunnel.State.Stopping -> "Отключение…"
            else -> "VPN отключён"
        }
        return buildNotification(text)
    }

    override suspend fun buildProxyPersistentNotification(status: BackendStatus): Notification =
        buildNotification("Прокси-туннель активен")

    override fun refreshStatusUi() {
        onRefresh()
    }

    private fun buildNotification(text: String): Notification {
        return Notification.Builder(context, BunkerPingApp.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("BunkerPing")
            .setContentText(text)
            .setContentIntent(createVpnConfigurePendingIntent(context))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }
}
