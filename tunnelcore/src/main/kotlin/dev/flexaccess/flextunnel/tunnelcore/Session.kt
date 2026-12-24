package dev.flexaccess.flextunnel.tunnelcore

import org.json.JSONArray
import org.json.JSONObject

/**
 * One flextunnel server this client reaches. [name] is one DNS label, unique
 * within the client: `<name>.localhost.flextunnel.internal:<port>` through the
 * session is that server's own loopback. [serverFingerprint] (`SHA384:…`, as
 * the server shows it at startup) names the authentication key the server has
 * to prove on every connection before the client sends it anything, its own
 * key included. [routedDomains] / [routedCidrs] are
 * further targets the SOCKS5 proxy (and the forwards) send through it — the
 * server must route them too; its own routed set is the allowlist.
 */
data class Destination(
    val id: String,
    val name: String,
    val serverNodeId: String,
    val serverFingerprint: String,
    val routedDomains: List<String> = emptyList(),
    val routedCidrs: List<String> = emptyList(),
) {
    /** The host that reaches this server's loopback. */
    val loopbackHost: String get() = "$name.$LOOPBACK_SUFFIX"

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("server_node_id", serverNodeId)
        .put("server_fingerprint", serverFingerprint)
        .put("routed_domains", JSONArray(routedDomains))
        .put("routed_cidrs", JSONArray(routedCidrs))

    companion object {
        const val LOOPBACK_SUFFIX = "localhost.flextunnel.internal"

        fun fromJson(obj: JSONObject): Destination = Destination(
            id = obj.getString("id"),
            name = obj.getString("name"),
            serverNodeId = obj.getString("server_node_id"),
            serverFingerprint = obj.getString("server_fingerprint"),
            routedDomains = obj.optJSONArray("routed_domains").strings(),
            routedCidrs = obj.optJSONArray("routed_cidrs").strings(),
        )
    }
}

/**
 * A local TCP port on the device's loopback (`127.0.0.1` and `::1`) whose
 * connections go to [remoteHost]:[remotePort] through the destination that
 * routes [remoteHost]. A forward never connects directly: a host no
 * destination routes is invalid.
 */
data class PortForward(
    val id: String,
    val label: String,
    val localPort: Int,
    val remoteHost: String,
    val remotePort: Int,
    val enabled: Boolean = true,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("label", label)
        .put("local_port", localPort)
        .put("remote_host", remoteHost)
        .put("remote_port", remotePort)
        .put("enabled", enabled)

    companion object {
        fun fromJson(obj: JSONObject): PortForward = PortForward(
            id = obj.getString("id"),
            label = obj.optString("label", ""),
            localPort = obj.getInt("local_port"),
            remoteHost = obj.getString("remote_host"),
            remotePort = obj.getInt("remote_port"),
            enabled = obj.optBoolean("enabled", true),
        )
    }
}

/**
 * A local port something else of the client's already has: the [message] to
 * show, and the next port nothing has, to offer instead. Whether another app
 * holds that one is only known once the forward listens.
 */
data class PortCollision(val message: String, val freePort: Int?)

/**
 * Session-wide settings. The SOCKS5 proxy listens on `127.0.0.1:[socksPort]`
 * — a fixed port, so a browser or extension configured once keeps working —
 * while [socksEnabled]; the port must be free when the session starts.
 * [relayUrls] empty means FlexTunnel's default relays.
 * [relayQuicAddrDiscovery] says whether the custom relays serve QUIC address
 * discovery, all of them or none: off for relays behind a Cloudflare Tunnel or
 * another HTTP-only front, which otherwise delay each start by up to 3 s. It
 * only applies to custom relays; the default relays keep iroh's own.
 * [excludeVpnPaths] keeps every destination's connection off direct paths
 * through the device's other VPNs (tunnel interfaces other than the one the
 * default route goes through); [excludeDirectPaths] names networks (CIDR) or
 * addresses whose direct paths are kept off as well, for a VPN that detection
 * misses. A connection kept off its only direct path uses the relay.
 */
data class SessionSettings(
    val socksEnabled: Boolean = true,
    val socksPort: Int = DEFAULT_SOCKS_PORT,
    val relayUrls: List<String> = emptyList(),
    val relayQuicAddrDiscovery: Boolean = true,
    val excludeVpnPaths: Boolean = true,
    val excludeDirectPaths: List<String> = emptyList(),
    val authKeyId: String? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("socks_enabled", socksEnabled)
        .put("socks_port", socksPort)
        .put("relay_urls", JSONArray(relayUrls))
        .put("relay_quic_addr_discovery", relayQuicAddrDiscovery)
        .put("exclude_vpn_paths", excludeVpnPaths)
        .put("exclude_direct_paths", JSONArray(excludeDirectPaths))
        .put("auth_key_id", authKeyId ?: JSONObject.NULL)

    companion object {
        const val DEFAULT_SOCKS_PORT = 1080

        fun fromJson(obj: JSONObject): SessionSettings = SessionSettings(
            socksEnabled = obj.optBoolean("socks_enabled", true),
            socksPort = obj.optInt("socks_port", DEFAULT_SOCKS_PORT),
            relayUrls = obj.optJSONArray("relay_urls").strings(),
            relayQuicAddrDiscovery = obj.optBoolean("relay_quic_addr_discovery", true),
            excludeVpnPaths = obj.optBoolean("exclude_vpn_paths", true),
            excludeDirectPaths = obj.optJSONArray("exclude_direct_paths").strings(),
            authKeyId = if (obj.isNull("auth_key_id")) null else obj.optString("auth_key_id"),
        )
    }
}

/** The JSON documents the native library takes (see flextunnel's `ios/flextunnel.h`). */
object FfiJson {
    /** `start`'s config. */
    fun config(
        authKey: String,
        settings: SessionSettings,
        relayAuthToken: String?,
        destinations: List<Destination>,
    ): String = JSONObject()
        .put("auth_key", authKey)
        .put("socks_port", if (settings.socksEnabled) settings.socksPort else JSONObject.NULL)
        .putRelays(settings, relayAuthToken)
        .putDirectPaths(settings)
        .put(
            "destinations",
            JSONArray(
                destinations.map {
                    JSONObject()
                        .put("name", it.name)
                        .put("server_node_id", it.serverNodeId)
                        .put("server_fingerprint", it.serverFingerprint)
                        .put("routed_domains", JSONArray(it.routedDomains))
                        .put("routed_cidrs", JSONArray(it.routedCidrs))
                },
            ),
        )
        .toString()

    /** `setForwards`' array: every forward, the disabled ones included. */
    fun forwards(forwards: List<PortForward>): String = JSONArray(
        forwards.map {
            JSONObject()
                .put("id", it.id)
                .put("local_port", it.localPort)
                .put("remote_host", it.remoteHost)
                .put("remote_port", it.remotePort)
                .put("enabled", it.enabled)
        },
    ).toString()

    /**
     * `fetchServerRoutes`' request: the server and the fingerprint of the key
     * it has to prove, with the session's key, relays and direct-path
     * exclusions.
     */
    fun routesRequest(
        authKey: String,
        serverNodeId: String,
        serverFingerprint: String,
        settings: SessionSettings,
        relayAuthToken: String?,
    ): String =
        JSONObject()
            .put("auth_key", authKey)
            .put("server_node_id", serverNodeId)
            .put("server_fingerprint", serverFingerprint)
            .putRelays(settings, relayAuthToken)
            .putDirectPaths(settings)
            .toString()

    /**
     * The relay keys both documents share. The core refuses a QUIC address
     * discovery setting, either value, with the default relays, so it is only
     * sent with custom ones.
     */
    private fun JSONObject.putRelays(settings: SessionSettings, relayAuthToken: String?): JSONObject = this
        .put("relay_urls", JSONArray(settings.relayUrls))
        .put("relay_auth_token", relayAuthToken?.takeIf { it.isNotEmpty() } ?: JSONObject.NULL)
        .put(
            "relay_quic_addr_discovery",
            if (settings.relayUrls.isEmpty()) JSONObject.NULL else settings.relayQuicAddrDiscovery,
        )

    /** The direct paths every connection is kept off, which both documents carry. */
    private fun JSONObject.putDirectPaths(settings: SessionSettings): JSONObject = this
        .put("exclude_vpn_paths", settings.excludeVpnPaths)
        .put("exclude_direct_paths", JSONArray(settings.excludeDirectPaths))
}

internal fun JSONArray?.strings(): List<String> =
    if (this == null) emptyList() else (0 until length()).map { getString(it) }
