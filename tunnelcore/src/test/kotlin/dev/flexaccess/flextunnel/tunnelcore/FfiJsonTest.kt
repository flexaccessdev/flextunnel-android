package dev.flexaccess.flextunnel.tunnelcore

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FfiJsonTest {
    private val pin = "SHA384:" + "A".repeat(64)
    private val dest = Destination("1", "m1", "a".repeat(64), pin, listOf("*.corp"), listOf("10.0.0.0/8"))

    @Test fun configCarriesTheFixedSocksPortOrNull() {
        val on = JSONObject(FfiJson.config("mldsa87-sec:x", SessionSettings(socksPort = 1085), null, listOf(dest)))
        assertEquals(1085, on.getInt("socks_port"))
        assertTrue(on.isNull("relay_auth_token"))
        val sent = on.getJSONArray("destinations").getJSONObject(0)
        assertEquals("m1", sent.getString("name"))
        assertEquals(pin, sent.getString("server_fingerprint"))
        val off = JSONObject(FfiJson.config("mldsa87-sec:x", SessionSettings(socksEnabled = false), "t", listOf(dest)))
        assertTrue(off.isNull("socks_port"))
        assertEquals("t", off.getString("relay_auth_token"))
    }

    /** The core refuses the QUIC address discovery setting with the default relays, so it goes only with custom ones. */
    @Test fun quicAddrDiscoveryGoesOnlyWithCustomRelays() {
        val defaults = SessionSettings(relayQuicAddrDiscovery = false)
        assertTrue(JSONObject(FfiJson.config("k", defaults, null, listOf(dest))).isNull("relay_quic_addr_discovery"))
        assertTrue(JSONObject(FfiJson.routesRequest("k", "n", pin, defaults, null)).isNull("relay_quic_addr_discovery"))
        val custom = SessionSettings(relayUrls = listOf("https://r/"))
        for (on in listOf(true, false)) {
            val s = custom.copy(relayQuicAddrDiscovery = on)
            assertEquals(on, JSONObject(FfiJson.config("k", s, "t", listOf(dest))).getBoolean("relay_quic_addr_discovery"))
            val req = JSONObject(FfiJson.routesRequest("k", "n", pin, s, "t"))
            assertEquals(pin, req.getString("server_fingerprint"))
            assertEquals(on, req.getBoolean("relay_quic_addr_discovery"))
            assertEquals("https://r/", req.getJSONArray("relay_urls").getString(0))
        }
    }

    /** Both documents carry the direct-path exclusions, whatever the relays. */
    @Test fun directPathExclusionsGoInBothDocuments() {
        for (s in listOf(SessionSettings(), SessionSettings(excludeVpnPaths = false, excludeDirectPaths = listOf("10.147.0.0/16")))) {
            for (doc in listOf(FfiJson.config("k", s, null, listOf(dest)), FfiJson.routesRequest("k", "n", pin, s, null))) {
                val json = JSONObject(doc)
                assertEquals(s.excludeVpnPaths, json.getBoolean("exclude_vpn_paths"))
                assertEquals(s.excludeDirectPaths, json.getJSONArray("exclude_direct_paths").strings())
            }
        }
    }

    @Test fun forwardsKeepDisabledEntries() {
        val json = JSONArray(FfiJson.forwards(listOf(PortForward("f", "ssh", 2222, "h", 22, enabled = false))))
        assertEquals(false, json.getJSONObject(0).getBoolean("enabled"))
    }

    @Test fun modelRoundTrips() {
        assertEquals(dest, Destination.fromJson(dest.toJson()))
        // No migrations: a destination saved before fingerprints doesn't load.
        assertThrows(JSONException::class.java) { Destination.fromJson(dest.toJson().apply { remove("server_fingerprint") }) }
        val f = PortForward("f", "ssh", 2222, "h", 22, enabled = false)
        assertEquals(f, PortForward.fromJson(f.toJson()))
        val s = SessionSettings(
            false, 1090, listOf("https://r/"), relayQuicAddrDiscovery = false,
            excludeVpnPaths = false, excludeDirectPaths = listOf("10.147.0.0/16"), authKeyId = "k",
        )
        assertEquals(s, SessionSettings.fromJson(s.toJson()))
        assertEquals(SessionSettings(authKeyId = null), SessionSettings.fromJson(SessionSettings().toJson()))
    }

    @Test fun decodesSnapshots() {
        val status = Snapshots.status(
            """{"idle_timeout_secs":300,"destinations":[{"name":"m1","server_node_id":"x","state":"backoff",
            "connected_secs":null,"open_streams":0,"waiting":2,"client_node_id":null,"failed_attempts":3,
            "next_attempt_secs":7,"last_error":"timed out","routed_domains":[],"routed_cidrs":[],"relay_urls":[],
            "server_implicit_loopback":null}]}""",
        )
        assertEquals(DestinationStatus("m1", "backoff", null, 0, 2, 3, 7, "timed out", null), status.single())
        val refused = Snapshots.status(
            """{"destinations":[{"name":"m1","state":"connected","server_implicit_loopback":false},
            {"name":"m2","state":"connected","server_implicit_loopback":true}]}""",
        )
        assertEquals(listOf(false, true), refused.map { it.serverImplicitLoopback })
        assertEquals(listOf(true, false), refused.map { it.loopbackRefused })
        val fwd = Snapshots.forwardStatuses("""{"forwards":[{"id":"f","state":"failed","error":"in use","active":0,"last_conn_error":null}]}""")
        assertEquals(ForwardStatus("f", "failed", "in use", 0, null), fwd.single())
        val path = Snapshots.connPath(
            """{"paths":[{"kind":"relay","display":"Relay https://r/","selected":true}],
            "custom_relays":[{"url":"https://r/","working":null,"error":null}],"udp_tx_datagrams":5,"udp_rx_datagrams":4}""",
        )
        assertEquals(ConnPath("relay", "Relay https://r/", true), path.paths.single())
        assertEquals(RelayHealth("https://r/", null, null), path.customRelays.single())
        assertEquals(listOf("*.corp") to listOf("10.0.0.0/8"), Snapshots.serverRoutes("""{"routed_domains":["*.corp"],"routed_cidrs":["10.0.0.0/8"]}"""))
    }

    /** The core's "Authentication failed" is told apart: another key proven, or this device's refused. */
    @Test fun routesFailureSaysWhichSideRefused() {
        assertTrue(
            Snapshots.routesFailure(
                "Authentication failed: the server did not prove the key this client pins for it ($pin); check …",
            ).startsWith("The server did not prove the key this fingerprint names."),
        )
        assertTrue(
            Snapshots.routesFailure("Authentication failed: public-key authentication failed")
                .startsWith("The server refused this device's key."),
        )
        // The server's other rejections are not about this device's key.
        val blocked = "Authentication failed: node id is blocklisted (duplicate id previously detected)"
        assertEquals(blocked, Snapshots.routesFailure(blocked))
        assertEquals("timed out", Snapshots.routesFailure("timed out"))
    }
}
