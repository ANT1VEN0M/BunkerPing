package com.ant1ven0m.bunkerping.core

import com.wgtunnel.parser.AmneziaPresets
import com.wgtunnel.parser.crypto.Key
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AmneziaConfigTest {
    private fun plainWarpConfig(): String {
        val priv = Key.generatePrivateKey()
        val pub = Key.generatePrivateKey()
        return "[Interface]\n" +
            "PrivateKey = ${priv.toBase64()}\n" +
            "Address = 172.16.0.2/32\n" +
            "DNS = 1.1.1.1\n" +
            "MTU = 1280\n\n" +
            "[Peer]\n" +
            "PublicKey = ${pub.toBase64()}\n" +
            "AllowedIPs = 0.0.0.0/0, ::/0\n" +
            "Endpoint = 162.159.195.1:2408\n" +
            "PersistentKeepalive = 15\n"
    }

    @Test
    fun obfuscationAddsAmneziaFieldsAndStaysValid() {
        val plain = plainWarpConfig()
        assertTrue(!ConfigTools.isAmneziaRaw(plain))
        val awg = ConfigTools.withAmneziaObfuscation(plain)
        assertTrue(ConfigTools.isAmneziaRaw(awg))
        val parsed = ConfigTools.parse(awg)
        assertEquals("AmneziaWG", parsed.kind)
        assertEquals("162.159.195.1:2408", parsed.endpoint)
        val iface = parsed.config.`interface`
        assertEquals(4, iface.jC)
        assertEquals(40, iface.jMin)
        assertEquals(70, iface.jMax)
        assertEquals(AmneziaPresets.Mimic.QUIC.i1, iface.i1)
        // Повторное применение не должно дублировать поля I1.
        val twice = ConfigTools.withAmneziaObfuscation(awg)
        assertEquals(1, Regex("(?m)^I1\\s*=").findAll(twice).count())
    }

    @Test
    fun obfuscationPacketsMatchAmneziaEngineOrder() {
        val awg = ConfigTools.withAmneziaObfuscation(plainWarpConfig())
        val parsed = ConfigTools.parse(awg)
        val packets = WarpProbe.buildObfuscationPackets(parsed.config.`interface`)
        // I1 (QUIC) + Jc=4 junk-пакета.
        assertEquals(5, packets.size)
        val quic = packets.first()
        assertEquals(836, quic.size)
        assertEquals("c1ff0000", quic.copyOfRange(0, 4).joinToString("") { "%02x".format(it) })
        assertTrue(packets.drop(1).all { it.size in 40..69 })
    }
}
