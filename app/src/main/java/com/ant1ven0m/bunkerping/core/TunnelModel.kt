package com.ant1ven0m.bunkerping.core

import com.wgtunnel.backend.Tunnel

class TunnelModel(
    override val id: Int,
    override val name: String,
    override val ipStrategy: Tunnel.IpStrategy = Tunnel.IpStrategy.Ipv4Only,
    override val strictSplitTunnel: Boolean = false,
) : Tunnel {
    override val isMetered: Boolean = false
    override val scriptsEnabled: Boolean = false
    override val features: Set<Tunnel.Feature> = setOf(
        Tunnel.Feature.ActiveConfigMonitor(intervalSeconds = 5),
        Tunnel.Feature.Recovery(
            seamlessRecovery = true,
            dynamicDnsRecovery = true,
            bounceDelaySeconds = 25,
        ),
    )

    @Volatile
    var state: Tunnel.State = Tunnel.State.Down
        private set

    override fun updateState(state: Tunnel.State) {
        this.state = state
    }
}
