package dev.flexaccess.flextunnel.tunnelcore

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RulesTest {
    private val node = "a".repeat(64)
    private val pin = "SHA384:" + "A".repeat(64)
    private val m1 = Destination("1", "m1", node, pin, listOf("*.corp.example", "db.internal"), listOf("10.0.0.0/8"))

    @Test fun nameIsOneLowercasedLabel() {
        assertEquals("machine-1", Rules.destinationName(" Machine-1 "))
        assertThrows(RuleException::class.java) { Rules.destinationName("a.b") }
        assertThrows(RuleException::class.java) { Rules.destinationName("-a") }
        assertThrows(RuleException::class.java) { Rules.destinationName("xn--abc") }
        assertThrows(RuleException::class.java) { Rules.destinationName("a".repeat(64)) }
    }

    @Test fun nodeIdIsHexOrBase32() {
        Rules.serverNodeId(node)
        Rules.serverNodeId("a".repeat(52))
        assertThrows(RuleException::class.java) { Rules.serverNodeId("xyz") }
    }

    /**
     * The one spelling the core reads (flexaccess-keys' `Fingerprint`):
     * `SHA384:` and 64 characters of unpadded base64url. One the core could not
     * read would stop every session from starting, so it is refused when saved.
     */
    @Test fun fingerprintIsTheCoresOneSpelling() {
        val body = "A".repeat(64)
        val short = "A".repeat(63)
        val urlSafe = "SHA384:" + "az09-_".repeat(10) + "AZ-_"
        assertEquals(urlSafe, Rules.serverFingerprint(" $urlSafe\n"))
        assertTrue(Rules.isFingerprint(urlSafe))
        assertEquals("Server key fingerprint is required.", assertThrows(RuleException::class.java) { Rules.serverFingerprint(" ") }.message)
        val invalids = listOf(
            "nope", "SHA256:$body", "sha384:$body", body, node, "SHA384:$short", "SHA384:${body}A",
            "SHA384:${short.dropLast(1)}==", "SHA384:$short+", "SHA384:$short/", "SHA384: $short",
        )
        for (invalid in invalids) {
            val message = assertThrows(invalid, RuleException::class.java) { Rules.serverFingerprint(invalid) }.message!!
            assertTrue(message, message.startsWith("That is not a key fingerprint."))
            assertFalse(invalid, Rules.isFingerprint(invalid))
        }
    }

    @Test fun destinationNeedsAFingerprint() {
        val other = Destination("2", "m2", "b".repeat(64), " $pin ")
        assertEquals(pin, Rules.destination(other, listOf(m1)).serverFingerprint)
        assertThrows(RuleException::class.java) { Rules.destination(other.copy(serverFingerprint = ""), listOf(m1)) }
        assertThrows(RuleException::class.java) { Rules.destination(other.copy(serverFingerprint = "SHA384:x"), listOf(m1)) }
    }

    @Test fun domainRules() {
        assertEquals("*", Rules.domainRule("*"))
        assertEquals("*.corp.example", Rules.domainRule("*.Corp.Example."))
        assertThrows(RuleException::class.java) { Rules.domainRule("10.0.0.1") }
        assertThrows(RuleException::class.java) { Rules.domainRule("a.flextunnel.internal") }
        assertThrows(RuleException::class.java) { Rules.domainRule("*.*.x") }
    }

    @Test fun cidrRules() {
        assertEquals("10.0.0.0/8", Rules.cidrRule("10.0.0.0/8").toString())
        Rules.cidrRule("192.168.1.5")
        Rules.cidrRule("fd00::/8")
        assertThrows(RuleException::class.java) { Rules.cidrRule("10.0.0.1/8") }
        assertThrows(RuleException::class.java) { Rules.cidrRule("nope") }
    }

    @Test fun ipv4MappedRangesStayIpv6() {
        // Rust's IpNetwork reads it as an IPv6 /120, not as 192.0.2.0 with a bad length.
        assertEquals("::ffff:c000:200/120", Rules.cidrRule("::ffff:192.0.2.0/120").toString())
        assertEquals("10.0.0.0/8", Rules.cidrRule("10.0.0.0/8").toString())
        assertFalse("a mapped address is IPv6: 10.0.0.0/8 doesn't route it", Rules.routes("::ffff:10.1.2.3", listOf(m1)))
    }

    @Test fun destinationsDoNotShareNamesServersOrRules() {
        // Two servers may prove one key: the node id names the server.
        val other = Destination("2", "m2", "b".repeat(64), pin)
        Rules.destination(other, listOf(m1))
        assertThrows(RuleException::class.java) { Rules.destination(other.copy(name = "M1"), listOf(m1)) }
        assertThrows(RuleException::class.java) { Rules.destination(other.copy(serverNodeId = node.uppercase()), listOf(m1)) }
        // The same key in its base32 spelling is the same server; another key in base32 is not.
        assertThrows(RuleException::class.java) {
            Rules.destination(other.copy(serverNodeId = "vkvkvkvkvkvkvkvkvkvkvkvkvkvkvkvkvkvkvkvkvkvkvkvkvkva"), listOf(m1))
        }
        Rules.destination(other.copy(serverNodeId = "xo53xo53xo53xo53xo53xo53xo53xo53xo53xo53xo53xo53xo5q"), listOf(m1))
        assertThrows(RuleException::class.java) {
            Rules.destination(other, listOf(m1.copy(serverNodeId = "XO53XO53XO53XO53XO53XO53XO53XO53XO53XO53XO53XO53XO5Q")))
        }
        assertThrows(RuleException::class.java) { Rules.destination(other.copy(routedDomains = listOf("db.internal")), listOf(m1)) }
        assertThrows(RuleException::class.java) { Rules.destination(other.copy(routedCidrs = listOf("10.0.0.0/8")), listOf(m1)) }
    }

    @Test fun routingFollowsTheCore() {
        val ds = listOf(m1)
        assertTrue(Rules.routes("m1.localhost.flextunnel.internal", ds))
        assertTrue(Rules.routes("api.corp.example", ds))
        assertFalse("*.suffix leaves out the bare apex", Rules.routes("corp.example", ds))
        assertTrue(Rules.routes("DB.internal.", ds))
        assertTrue(Rules.routes("10.1.2.3", ds))
        assertFalse(Rules.routes("11.1.2.3", ds))
        assertFalse(Rules.routes("other.flextunnel.internal", ds))
        assertTrue(Rules.routes("anything", listOf(m1.copy(routedDomains = listOf("*")))))
    }

    /** A saved forward no loaded destination routes is left out, so it can't block saving a destination. */
    @Test fun forwardsWithoutARouteAreLeftOutOnLoad() {
        val routed = PortForward("f1", "ssh", 2222, "m1.localhost.flextunnel.internal", 22)
        val orphan = PortForward("f2", "db", 5432, "gone.localhost.flextunnel.internal", 5432)
        assertEquals(listOf(routed), Rules.routedForwards(listOf(routed, orphan), listOf(m1)))
        assertEquals(emptyList<PortForward>(), Rules.routedForwards(listOf(routed), emptyList()))
    }

    @Test fun forwardsNeedARouteAndAFreePort() {
        val settings = SessionSettings(socksEnabled = true, socksPort = 1080)
        val ssh = PortForward("f1", "ssh", 2222, "m1.localhost.flextunnel.internal", 22)
        Rules.forward(ssh, emptyList(), settings, listOf(m1))
        assertThrows(RuleException::class.java) { Rules.forward(ssh.copy(remoteHost = "example.com"), emptyList(), settings, listOf(m1)) }
        assertThrows(RuleException::class.java) { Rules.forward(ssh.copy(localPort = 1080), emptyList(), settings, listOf(m1)) }
        assertThrows(RuleException::class.java) { Rules.forward(ssh.copy(id = "f2"), listOf(ssh), settings, listOf(m1)) }
        // Switched off, a forward still has its port, on either side.
        assertThrows(RuleException::class.java) { Rules.forward(ssh.copy(id = "f2", enabled = false), listOf(ssh), settings, listOf(m1)) }
        assertThrows(RuleException::class.java) { Rules.forward(ssh.copy(id = "f2"), listOf(ssh.copy(enabled = false)), settings, listOf(m1)) }
        assertThrows(RuleException::class.java) { Rules.forward(ssh.copy(localPort = 1080, enabled = false), emptyList(), settings, listOf(m1)) }
        assertThrows(RuleException::class.java) { Rules.settings(settings.copy(socksPort = 2222), listOf(ssh.copy(enabled = false))) }
        Rules.forward(ssh.copy(localPort = 1080), emptyList(), settings.copy(socksEnabled = false), listOf(m1))
    }

    @Test fun aTakenPortNamesItsForwardAndDestinationAndAFreePort() {
        val settings = SessionSettings(socksEnabled = true, socksPort = 2223)
        val ssh = PortForward("f1", "ssh", 2222, "m1.localhost.flextunnel.internal", 22, enabled = false)
        val gone = PortForward("f2", "", 2224, "gone.example", 80)
        fun collision(port: Int) = Rules.portCollision(port, listOf(ssh, gone), settings, listOf(m1))
        assertEquals(PortCollision("Port 2222 is already used by forward \"ssh\" via m1.", 2225), collision(2222))
        assertEquals("Port 2223 is already used by the SOCKS5 proxy.", collision(2223)?.message)
        assertEquals("Port 2224 is already used by forward \"gone.example:80\".", collision(2224)?.message)
        assertEquals(null, collision(2225))

        val edges = listOf(80, 65534, 65535).map { gone.copy(id = "$it", localPort = it) }
        fun free(port: Int) = Rules.portCollision(port, edges, settings, listOf(m1))?.freePort
        assertEquals(1024, free(80))
        assertEquals(65533, free(65535))
    }

    /** The destination named is the one the core would pick: the narrowest rule wins, whatever the order. */
    @Test fun theNarrowestRulePicksTheDestination() {
        val all = m1.copy(name = "all", routedDomains = listOf("*", "*.example"), routedCidrs = listOf("10.0.0.0/8"))
        val one = m1.copy(name = "one", routedDomains = listOf("*.corp.example", "db.example"), routedCidrs = listOf("10.1.0.0/16"))
        for (ds in listOf(listOf(all, one), listOf(one, all))) {
            fun name(host: String) = Rules.destinationFor(host, ds)?.name
            assertEquals("one", name("a.corp.example"))
            assertEquals("one", name("db.example"))
            assertEquals("all", name("corp.example"))
            assertEquals("all", name("other.test"))
            assertEquals("one", name("10.1.2.3"))
            assertEquals("all", name("10.2.2.3"))
            assertEquals(null, name("11.1.2.3"))
            assertEquals("all", name("all.localhost.flextunnel.internal"))
        }
    }

    @Test fun settingsCheckThePortAndRelays() {
        assertEquals(
            listOf("https://relay.example/"),
            Rules.settings(SessionSettings(relayUrls = listOf(" https://relay.example/ ")), emptyList()).relayUrls,
        )
        assertThrows(RuleException::class.java) { Rules.settings(SessionSettings(relayUrls = listOf("relay.example")), emptyList()) }
        assertThrows(RuleException::class.java) {
            Rules.settings(SessionSettings(socksPort = 2222), listOf(PortForward("f", "", 2222, "h", 22)))
        }
    }

    /** As the core's DirectPaths::from_settings (endpoint.rs): networks or addresses, host bits dropped, mapped as IPv4. */
    @Test fun excludedDirectPathsAreNetworksOrAddresses() {
        val entries = listOf(
            "10.147.0.0/16", " 192.168.191.7/24 ", "100.64.0.9", "fd7a:115c:a1e0::/48", "fd00::1",
            "::ffff:192.168.191.7", "::ffff:10.147.3.0/112", "", "10.147.0.0/16",
        )
        assertEquals(
            listOf("10.147.0.0/16", "192.168.191.0/24", "100.64.0.9/32", "fd7a:115c:a1e0::/48", "fd00::1/128", "192.168.191.7/32"),
            Rules.settings(SessionSettings(excludeDirectPaths = entries), emptyList()).excludeDirectPaths,
        )
        val bad = listOf(
            "tailscale0", "10.0.0.0/33", "10.0.0.0/8/8", "example.com", "10.1",
            // A prefix length as the core's ipnet reads it: plain digits, 2 at most for IPv4, 3 for IPv6.
            "10.147.3.0/-0", "10.0.0.0/+8", "10.0.0.0/008", "10.0.0.0/", "fd00::/0128",
            // A leading zero in an IPv4 octet, which Rust's std (and the core) refuses.
            "010.1.1.1", "10.0.0.01/8", "::ffff:010.1.1.1",
        )
        for (entry in bad) assertThrows(entry, RuleException::class.java) { Rules.directPathNetwork(entry) }
        assertThrows(RuleException::class.java) { Rules.cidrRule("010.0.0.0/8") }
        // A routed CIDR's length is a Rust u8 (ipnetwork): a sign or leading zeros pass, "-" doesn't.
        for (entry in listOf("10.0.0.0/+8", "10.0.0.0/008", "10.0.0.0/0000008")) {
            assertEquals(entry, "10.0.0.0/8", Rules.cidrRule(entry).toString())
        }
        assertEquals("fd00::/8", Rules.cidrRule("fd00::/+0008").toString())
        for (entry in listOf("0.0.0.0/-0", "10.0.0.0/+", "10.0.0.0/++8", "10.0.0.0/33")) {
            assertThrows(entry, RuleException::class.java) { Rules.cidrRule(entry) }
        }
    }
}
