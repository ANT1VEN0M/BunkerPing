package com.ant1ven0m.bunkerping.core

import com.wgtunnel.parser.crypto.Key
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SplitTunnelTest {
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
    fun splitModeParsesKeys() {
        assertEquals(SplitMode.ALL, SplitMode.fromKey(null))
        assertEquals(SplitMode.ALL, SplitMode.fromKey("unknown"))
        assertEquals(SplitMode.EXCLUDE, SplitMode.fromKey("exclude"))
        assertEquals(SplitMode.INCLUDE, SplitMode.fromKey("include"))
    }

    @Test
    fun allModeDoesNotChangeConfig() {
        val raw = plainWarpConfig()
        val out = ConfigTools.applySplitTunnel(raw, SplitMode.ALL, setOf("org.telegram.messenger"), "com.ant1ven0m.bunkerping.debug")
        assertFalse(out.contains("IncludedApplications"))
        assertFalse(out.contains("ExcludedApplications"))
        assertEquals(raw.trim(), out.trim())
    }

    @Test
    fun excludeAddsExcludedApplicationsAndStaysValid() {
        val out = ConfigTools.applySplitTunnel(
            raw = plainWarpConfig(),
            mode = SplitMode.EXCLUDE,
            packages = setOf("org.telegram.messenger", "com.google.android.youtube", "com.ant1ven0m.bunkerping.debug"),
            selfPackage = "com.ant1ven0m.bunkerping.debug",
        )
        assertTrue(out.contains("ExcludedApplications = com.google.android.youtube, org.telegram.messenger"))
        assertFalse(out.contains("IncludedApplications"))
        // Строка должна быть внутри [Interface], до [Peer].
        val lines = out.lines()
        val iface = lines.indexOf("[Interface]")
        val peer = lines.indexOf("[Peer]")
        val split = lines.indexOfFirst { it.startsWith("ExcludedApplications") }
        assertTrue(iface in 0 until split && split < peer)
        val parsed = ConfigTools.parse(out)
        assertEquals("162.159.195.1:2408", parsed.endpoint)
    }

    @Test
    fun includeAddsSelfPackageAndFiltersInvalidNames() {
        val out = ConfigTools.applySplitTunnel(
            raw = plainWarpConfig(),
            mode = SplitMode.INCLUDE,
            packages = setOf("org.telegram.messenger", "bad pkg; rm -rf", "com.google.android.youtube"),
            selfPackage = "com.ant1ven0m.bunkerping.debug",
        )
        assertTrue(out.contains("IncludedApplications = com.ant1ven0m.bunkerping.debug, com.google.android.youtube, org.telegram.messenger"))
        assertFalse(out.contains("rm -rf"))
        assertFalse(out.contains("ExcludedApplications"))
        ConfigTools.parse(out)
    }

    @Test
    fun reconfigureReplacesPreviousSplitLines() {
        val first = ConfigTools.applySplitTunnel(
            raw = plainWarpConfig(),
            mode = SplitMode.EXCLUDE,
            packages = setOf("org.telegram.messenger"),
            selfPackage = "com.ant1ven0m.bunkerping.debug",
        )
        val second = ConfigTools.applySplitTunnel(
            raw = first,
            mode = SplitMode.INCLUDE,
            packages = setOf("com.google.android.youtube"),
            selfPackage = "com.ant1ven0m.bunkerping.debug",
        )
        assertFalse(second.contains("ExcludedApplications"))
        assertEquals(1, Regex("(?m)^IncludedApplications\\s*=").findAll(second).count())
        assertTrue(second.contains("com.google.android.youtube"))
        assertFalse(second.contains("org.telegram.messenger"))
    }

    @Test
    fun includeWithoutPackagesLeavesConfigUnchanged() {
        val raw = plainWarpConfig()
        val out = ConfigTools.applySplitTunnel(raw, SplitMode.INCLUDE, emptySet(), "com.ant1ven0m.bunkerping.debug")
        assertFalse(out.contains("IncludedApplications"))
        assertEquals(raw.trim(), out.trim())
    }
}
