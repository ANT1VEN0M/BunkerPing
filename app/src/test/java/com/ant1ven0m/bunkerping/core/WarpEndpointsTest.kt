package com.ant1ven0m.bunkerping.core

import com.wgtunnel.parser.crypto.Key
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WarpEndpointsTest {
    @Test
    fun portsCoverCatalogAndCommon() {
        val ports = WarpProbe.WARP_PORTS
        assertTrue(ports.size >= 54)
        listOf(2408, 500, 1701, 4500, 880, 894, 988, 3476, 5956, 8886, 443).forEach {
            assertTrue("missing port $it", it in ports)
        }
        assertEquals(ports.size, ports.distinct().size)
    }

    @Test
    fun warpHostDetectionCoversPrefixesAndIpv6() {
        listOf(
            "188.114.96.1", "188.114.99.42", "162.159.192.7", "162.159.195.200",
            "8.39.125.1", "8.47.69.17", "engage.cloudflareclient.com",
            "2606:4700:d0::a29f:c001", "2606:4700:d1::a29f:c301",
        ).forEach { assertTrue("$it should be WARP", WarpProbe.isWarpHost(it)) }
        listOf("1.1.1.1", "8.8.8.8", "10.0.0.1", "2606:4700:4700::1111", "example.com").forEach {
            assertFalse("$it should not be WARP", WarpProbe.isWarpHost(it))
        }
    }

    @Test
    fun ipv6EndpointFormatAndSplitRoundTrip() {
        val ep = WarpProbe.endpointString("2606:4700:d0::a29f:c001", 2408)
        assertEquals("[2606:4700:d0::a29f:c001]:2408", ep)
        val parts = ConfigTools.splitEndpoint(ep)!!
        assertEquals("2606:4700:d0::a29f:c001", parts.first)
        assertEquals("2408", parts.second)
    }

    @Test
    fun candidateSampleIsDiverseAndIncludesIpv6AndUnusualPorts() {
        val sample = WarpProbe.diagnosticsEndpoints("188.114.96.1:880", 64)
        assertEquals(64, sample.size)
        val hosts = sample.map { ConfigTools.splitEndpoint(it)!!.first }.distinct()
        val ports = sample.map { ConfigTools.splitEndpoint(it)!!.second.toInt() }.distinct()
        assertTrue("hosts=${hosts.size}", hosts.size >= 12)
        assertTrue("ports=$ports", ports.size >= 6)
        assertTrue(sample.any { it.contains(":") && it.startsWith("[2606:") })
        assertTrue(sample.any { !it.contains("[2606:") && ConfigTools.splitEndpoint(it)!!.second.toInt() > 1000 })
    }

    @Test
    fun ruQuicMaskIsValidInitialAndReplacesI1() {
        val packet = WarpMasks.quicInitial("yandex.ru")
        assertEquals(1200, packet.size)
        assertEquals(0xC0, packet[0].toInt() and 0xC0)
        val spec = WarpMasks.randomRuQuicI1()
        assertTrue(spec.startsWith("<b 0x"))
        val rawBytes = WarpProbe.parseObfSpec(spec)
        assertEquals(1200, rawBytes.size)

        val priv = Key.generatePrivateKey()
        val pub = Key.generatePrivateKey()
        val plain = "[Interface]\nPrivateKey = ${priv.toBase64()}\nAddress = 172.16.0.2/32\n" +
            "DNS = 1.1.1.1\nMTU = 1280\n\n[Peer]\nPublicKey = ${pub.toBase64()}\n" +
            "AllowedIPs = 0.0.0.0/0\nEndpoint = 162.159.195.1:2408\nPersistentKeepalive = 15\n"
        val awg = ConfigTools.withAmneziaObfuscation(plain)
        val oldI1 = ConfigTools.parse(awg).config.`interface`.i1
        val masked = ConfigTools.withAmneziaMask(awg, spec)
        val parsed = ConfigTools.parse(masked)
        assertEquals("AmneziaWG", parsed.kind)
        assertEquals(1, Regex("(?m)^I1\\s*=").findAll(masked).count())
        assertNotEquals(oldI1, parsed.config.`interface`.i1)
        assertEquals(spec, parsed.config.`interface`.i1)
        assertEquals(4, parsed.config.`interface`.jC)
    }
}
