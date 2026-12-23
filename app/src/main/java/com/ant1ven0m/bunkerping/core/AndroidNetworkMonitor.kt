package com.ant1ven0m.bunkerping.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.wgtunnel.backend.system.NetworkMonitor
import com.wgtunnel.backend.system.NetworkSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet6Address

class AndroidNetworkMonitor(context: Context) : NetworkMonitor {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val _networkState = MutableStateFlow<NetworkSnapshot?>(null)
    override val networkState: StateFlow<NetworkSnapshot?> = _networkState.asStateFlow()

    /** Ключ физической сети (Wi-Fi/сотовая) даже когда поверх неё поднят VPN. */
    private val _underlyingKey = MutableStateFlow<String?>(null)
    val underlyingKey: StateFlow<String?> = _underlyingKey.asStateFlow()

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = update()
        override fun onLost(network: Network) = update()
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = update()
        override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) = update()
    }

    private val underlyingCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = updateUnderlying()
        override fun onLost(network: Network) = updateUnderlying()
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = updateUnderlying()
    }

    init {
        update()
        updateUnderlying()
        try {
            cm.registerDefaultNetworkCallback(callback)
        } catch (_: Exception) {
            // Некоторые прошивки ограничивают колбэки; останется начальный снимок сети.
        }
        try {
            // Слушаем все физические сети: при активном VPN нужен именно underlying-транспорт.
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(request, underlyingCallback)
        } catch (_: Exception) {
        }
    }

    private fun updateUnderlying() {
        try {
            val candidates = cm.allNetworks.mapNotNull { n ->
                val caps = cm.getNetworkCapabilities(n) ?: return@mapNotNull null
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@mapNotNull null
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return@mapNotNull null
                val transport = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cell"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "eth"
                    else -> "other"
                }
                val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                Triple(n, transport, validated)
            }
            val chosen = candidates.firstOrNull { it.third } ?: candidates.firstOrNull()
            _underlyingKey.value = chosen?.let { "${it.first}:${it.second}" }
        } catch (_: Exception) {
            _underlyingKey.value = null
        }
    }

    private fun update() {
        try {
            val network = cm.activeNetwork
            val caps = network?.let { cm.getNetworkCapabilities(it) }
            val lp = network?.let { cm.getLinkProperties(it) }
            val hasIpv6 = lp?.linkAddresses?.any { it.address is Inet6Address }
            _networkState.value = NetworkSnapshot(
                key = network?.toString() ?: "none",
                hasIpv6 = hasIpv6,
                isUsable = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true,
                network = network,
                isValidated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true,
            )
        } catch (_: Exception) {
            _networkState.value = NetworkSnapshot("none", null, false, null, false)
        }
    }

    fun networkLabel(): String {
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) } ?: return "Нет сети"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Мобильная сеть"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
            else -> "Сеть"
        }
    }
}
