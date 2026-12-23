package com.ant1ven0m.bunkerping

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import com.ant1ven0m.bunkerping.core.Core

class BunkerPingApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "BunkerPing VPN",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Состояние VPN-соединения BunkerPing"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
        Core.init(this)
    }

    companion object {
        const val CHANNEL_ID = "bunkerping_vpn"
    }
}
