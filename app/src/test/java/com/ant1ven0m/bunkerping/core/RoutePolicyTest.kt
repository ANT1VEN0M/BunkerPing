package com.ant1ven0m.bunkerping.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RoutePolicyTest {
    private fun ping(avg: Double, jitter: Double = 0.0, loss: Int = 0) = PingResult(
        target = "gamejoin.roblox.com:443",
        host = "gamejoin.roblox.com",
        port = 443,
        avgMs = avg,
        minMs = avg,
        maxMs = avg,
        jitterMs = jitter,
        lossPct = loss,
        method = "tcp",
    )

    @Test
    fun `egress meta parsing extracts country colo city and asn`() {
        val body = """
            {"clientIp":"203.0.113.7","asOrganization":"Cloudflare WARP","asn":13335,
             "country":"FI","city":"Helsinki","colo":{"iata":"ARN","city":"Stockholm"},
             "warp":"on","httpProtocol":"HTTP/2"}
        """.trimIndent()
        val info = Egress.parseMeta(body)!!
        assertEquals("203.0.113.7", info.ip)
        assertEquals("FI", info.loc)
        assertEquals("ARN", info.colo)
        assertEquals("Helsinki", info.city)
        assertEquals("13335", info.asn)
        assertEquals("Cloudflare WARP", info.organization)
        assertFalse(info.isRussianNode)
        assertFalse(info.isSupercellBlocked)
    }

    @Test
    fun `russian colo marks node as russian even with foreign loc`() {
        val info = Egress.parseMeta(
            """{"clientIp":"1.2.3.4","country":"FI","colo":{"iata":"DME"},"warp":"on"}"""
        )!!
        assertTrue(info.isRussianNode)
        assertFalse(info.isSupercellBlocked)
    }

    @Test
    fun `trace parsing keeps existing behaviour`() {
        val info = Egress.parseTrace("ip=1.2.3.4\nloc=RU\ncolo=DME\nwarp=on\n")!!
        assertTrue(info.isRussianNode)
        assertTrue(info.isSupercellBlocked)
        assertEquals("RU · DME · warp=on", info.short())
        assertEquals(null, Egress.parseMeta("{}"))
        assertEquals(null, Egress.parseTrace("hello"))
    }

    @Test
    fun `supercell punishes ru exit and ru colo much harder than roblox`() {
        val ruExit = EgressInfo("1", "RU", "DME", "on")
        val ruColo = EgressInfo("1", "FI", "DME", "on")
        val foreign = EgressInfo("1", "DE", "FRA", "on")
        assertEquals(250.0, RoutePolicy.routePenaltyMs("clashofclans", ruExit), 0.0)
        assertEquals(120.0, RoutePolicy.routePenaltyMs("clashofclans", ruColo), 0.0)
        assertEquals(0.0, RoutePolicy.routePenaltyMs("clashofclans", foreign), 0.0)
        assertEquals(60.0, RoutePolicy.routePenaltyMs("roblox", ruColo), 0.0)
        assertEquals(60.0, RoutePolicy.routePenaltyMs("roblox", ruExit), 0.0)
        assertEquals(25.0, RoutePolicy.routePenaltyMs("freefire", ruColo), 0.0)
        assertEquals(20.0, RoutePolicy.routePenaltyMs("freefire", EgressInfo("1", "RU", "FRA", "on")), 0.0)
    }

    @Test
    fun `jitter and loss increase effective ping`() {
        assertEquals(60.0, RoutePolicy.effectivePingMs(ping(60.0))!!, 0.0)
        assertEquals(70.0, RoutePolicy.effectivePingMs(ping(60.0, jitter = 20.0))!!, 0.0)
        assertEquals(65.0, RoutePolicy.effectivePingMs(ping(60.0, loss = 5))!!, 0.0)
        assertEquals(null, RoutePolicy.effectivePingMs(null))
        assertEquals(RoutePolicy.NO_PING_SCORE_MS, RoutePolicy.scoreMs(null, null, "roblox"), 0.0)
    }

    @Test
    fun `acceptable threshold uses score including penalty`() {
        val foreign = EgressInfo("1", "DE", "FRA", "on")
        val ruColo = EgressInfo("1", "FI", "DME", "on")
        val good = RoutePolicy.evaluate(ping(55.0), foreign, "roblox")
        assertTrue(good.acceptable)
        val fastButRu = RoutePolicy.evaluate(ping(40.0), ruColo, "roblox")
        assertEquals(100.0, fastButRu.scoreMs, 0.0)
        assertFalse(fastButRu.acceptable)
        assertTrue(fastButRu.summary.contains("штраф +60"))
        assertTrue(RoutePolicy.better(good, fastButRu))
        assertFalse(RoutePolicy.better(fastButRu, good))
        assertFalse(RoutePolicy.better(good, null))
        assertTrue(RoutePolicy.better(null, good))
    }

    @Test
    fun `route book remembers best endpoint per network and profile and forgets`() {
        var now = System.currentTimeMillis()
        val book = RouteBook(nowProvider = { now })
        book.remember("wifi:1", "roblox", "1.1.1.1:2408", 80.0)
        book.remember("wifi:1", "roblox", "2.2.2.2:2408", 45.0)
        book.remember("wifi:1", "clashofclans", "3.3.3.3:2408", 30.0)
        book.remember("lte:2", "roblox", "4.4.4.4:2408", 20.0)
        assertEquals(listOf("2.2.2.2:2408", "1.1.1.1:2408"), book.top("wifi:1", "roblox", 2))
        assertEquals(listOf("3.3.3.3:2408"), book.top("wifi:1", "clashofclans"))
        assertEquals(listOf("4.4.4.4:2408"), book.top("lte:2", "roblox"))

        book.remember("wifi:1", "roblox", "2.2.2.2:2408", 40.0)
        assertEquals(listOf("2.2.2.2:2408", "1.1.1.1:2408"), book.top("wifi:1", "roblox", 2))
        book.forget("wifi:1", "roblox", "2.2.2.2:2408")
        assertEquals(listOf("1.1.1.1:2408"), book.top("wifi:1", "roblox", 2))

        now += RouteBook.TTL_MS + 1
        assertTrue(book.top("wifi:1", "roblox").isEmpty())
        assertEquals(emptyList<String>(), book.top("lte:2", "roblox"))
    }

    @Test
    fun `route book trims entries and roundtrips through encode`() {
        var now = System.currentTimeMillis()
        val book = RouteBook(nowProvider = { now })
        for (i in 1..7) {
            book.remember("net", "roblox", "10.0.0.$i:2408", 100.0 - i)
        }
        val top = book.top("net", "roblox", 10)
        assertEquals(RouteBook.MAX_PER_PROFILE, top.size)
        assertEquals("10.0.0.7:2408", top.first())

        val copy = RouteBook.decode(book.encode())
        assertEquals(top, copy.top("net", "roblox", 10))
        val decoded = RouteBook.decode("bad\tline\nnet\troblox\tep\tnotanumber\t1")
        assertTrue(decoded.top("net", "roblox").isEmpty())
    }

    @Test
    fun `diverse endpoints put ipv6 after comparable ipv4`() {
        val outcomes = listOf(
            WarpProbe.Outcome("2606:4700:103::1", 2408, true, 30.0),
            WarpProbe.Outcome("162.159.192.1", 2408, true, 35.0),
            WarpProbe.Outcome("188.114.96.1", 2408, true, 40.0),
        )
        val picked = WarpProbe.diverseWorkingEndpoints(outcomes, limit = 3)
        assertEquals("162.159.192.1:2408", picked.first())
        assertTrue(picked.contains("[2606:4700:103::1]:2408"))
    }
}
