package com.ant1ven0m.bunkerping.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GameRoutingTest {
    private val installed = setOf(
        "com.supercell.clashofclans",
        "com.supercell.id",
        "com.google.android.gms",
        "com.android.vending",
        "com.android.chrome",
    )

    @Test
    fun `supercell profiles are detected by id`() {
        assertTrue(GameRouting.isSupercellProfile("clashofclans"))
        assertTrue(GameRouting.isSupercellProfile("brawlstars"))
        assertTrue(GameRouting.isSupercellProfile("supercellid"))
        assertFalse(GameRouting.isSupercellProfile("freefire"))
        assertFalse(GameRouting.isSupercellProfile(null))
    }

    @Test
    fun `login dependencies are added only for selected installed games`() {
        val deps = GameRouting.loginDependenciesFor(
            setOf("com.supercell.clashofclans", "com.android.chrome"),
            installed,
        )
        assertEquals(setOf("com.google.android.gms", "com.android.vending", "com.supercell.id"), deps)
    }

    @Test
    fun `login dependencies skipped for non game packages`() {
        assertTrue(
            GameRouting.loginDependenciesFor(setOf("org.telegram.messenger"), installed).isEmpty()
        )
    }

    @Test
    fun `installed game packages filters by device`() {
        val found = GameRouting.installedGamePackages("clashofclans", installed)
        assertEquals(setOf("com.supercell.clashofclans"), found)
    }

    @Test
    fun `default profiles include real supercell targets`() {
        val profiles = com.ant1ven0m.bunkerping.core.CoreTestAccess.defaultProfiles()
        val coc = profiles.first { it.id == "clashofclans" }
        assertTrue(coc.targets.contains("game.clashofclans.com:9339"))
        assertTrue(coc.targets.contains("id.supercell.com:443"))
        val bs = profiles.first { it.id == "brawlstars" }
        assertTrue(bs.targets.contains("game.brawlstarsgame.com:9339"))
        val roblox = profiles.first { it.id == "roblox" }
        assertTrue(roblox.targets.contains("gamejoin.roblox.com:443"))
    }

    @Test
    fun `diverse working endpoints prefer different prefixes`() {
        val outcomes = listOf(
            WarpProbe.Outcome("188.114.96.1", 2408, true, 30.0),
            WarpProbe.Outcome("188.114.96.2", 2408, true, 31.0),
            WarpProbe.Outcome("162.159.192.1", 500, true, 35.0),
            WarpProbe.Outcome("8.39.125.1", 880, true, 40.0),
            WarpProbe.Outcome("188.114.97.1", 1701, true, 500.0),
            WarpProbe.Outcome("8.34.70.1", 500, false, null, "таймаут"),
        )
        val picked = WarpProbe.diverseWorkingEndpoints(outcomes, limit = 4)
        assertEquals(listOf("188.114.96.1:2408", "162.159.192.1:500", "8.39.125.1:880", "188.114.96.2:2408"), picked)
        assertFalse(picked.any { it.contains("8.34.70.1") })
    }

    @Test
    fun `egress info flags ru and by as supercell blocked`() {
        assertTrue(EgressInfo("1.2.3.4", "RU", "DME", "on").isSupercellBlocked)
        assertTrue(EgressInfo("1.2.3.4", "by", "MSQ").isSupercellBlocked)
        assertFalse(EgressInfo("1.2.3.4", "DE", "FRA", "on").isSupercellBlocked)
        assertEquals("DE · FRA · warp=on", EgressInfo("1.2.3.4", "de", "fra", "on").short())
    }
}
