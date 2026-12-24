package dev.flexaccess.flextunnel.tunnelcore

import java.net.URI

/** A rule a value broke, phrased for the user. */
class RuleException(message: String) : Exception(message)

/**
 * The core's rules for what the app saves, repeated so a mistake is reported
 * next to its field instead of when a session starts. The core checks again
 * at start (and on every forward change) and is the authority: whether a
 * well-formed server node id is a real key is only decided there.
 */
object Rules {
    private const val RESERVED = "flextunnel.internal"
    private val hex64 = Regex("^[0-9a-fA-F]{64}$")
    private val base32 = Regex("^[a-zA-Z2-7]{52}$")
    private val fingerprint = Regex("^SHA384:[A-Za-z0-9_-]{64}$")
    private val hostChars = Regex("^[A-Za-z0-9_.-]+$")

    /**
     * The core's `validate_destination_name`: one DNS label — 1 to 63 ASCII
     * letters, digits and hyphens, not starting or ending with a hyphen, and
     * no reserved `ab--` label (`xn--` among them). Returns it lowercased.
     */
    fun destinationName(raw: String): String {
        val name = raw.trim()
        if (name.isEmpty()) throw RuleException("Name is required.")
        if (name.length > 63) throw RuleException("Name is longer than 63 characters.")
        if (!name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }) {
            throw RuleException("Name may only contain letters, digits and hyphens (one DNS label, no dots).")
        }
        if (name.startsWith('-') || name.endsWith('-')) throw RuleException("Name can't start or end with a hyphen.")
        if (name.length >= 4 && name[2] == '-' && name[3] == '-') {
            throw RuleException("Name can't have hyphens as its third and fourth characters (reserved, like xn--).")
        }
        return name.lowercase()
    }

    /** An iroh endpoint id as a server prints it: 64 hex digits, or its 52-character base32 form. */
    fun serverNodeId(raw: String): String {
        val id = raw.trim()
        if (id.isEmpty()) throw RuleException("Server node id is required.")
        if (!hex64.matches(id) && !base32.matches(id)) {
            throw RuleException("That is not a server node id. Paste the id the server prints: 64 hex digits, or its 52-character base32 form.")
        }
        return id
    }

    /**
     * A server key fingerprint as the core reads one (flexaccess-keys'
     * `Fingerprint`, after `parse_fingerprint`'s trim): `SHA384:` and the
     * 48-byte hash in unpadded base64url — exactly 64 characters of its
     * alphabet, no bits left over, so that spelling is the only one.
     */
    fun serverFingerprint(raw: String): String {
        val text = raw.trim()
        if (text.isEmpty()) throw RuleException("Server key fingerprint is required.")
        if (!isFingerprint(text)) {
            throw RuleException("That is not a key fingerprint. Paste the one the server shows: SHA384: and 64 more characters.")
        }
        return text
    }

    /** Whether [raw] is a server key fingerprint the core takes ([serverFingerprint]). */
    fun isFingerprint(raw: String): Boolean = fingerprint.matches(raw.trim())

    /**
     * The 32 key bytes a well-formed node id spells (hex, or RFC 4648 base32
     * without padding), so the two spellings of one server compare equal, as
     * the core's parsed `EndpointId`s do. Null for anything else.
     */
    fun serverKey(raw: String): ByteArray? {
        val id = raw.trim()
        if (hex64.matches(id)) return ByteArray(32) { id.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
        if (!base32.matches(id)) return null
        val out = java.io.ByteArrayOutputStream(32)
        var buffer = 0
        var bits = 0
        for (c in id.uppercase()) {
            buffer = (buffer shl 5) or (if (c in 'A'..'Z') c - 'A' else c - '2' + 26)
            bits += 5
            if (bits >= 8) {
                bits -= 8
                out.write((buffer shr bits) and 0xff)
            }
        }
        return out.toByteArray()
    }

    /** Split a rules field — one rule per line, or separated by commas or spaces. */
    fun splitRules(text: String): List<String> =
        text.split(',', ' ', '\n', '\t', '\r').map { it.trim() }.filter { it.isNotEmpty() }

    /** The key two domain rules collide on: lowercased, without a trailing dot. */
    private fun domainKey(rule: String): String = rule.trim().lowercase().removeSuffix(".")

    private fun isReserved(name: String): Boolean = name == RESERVED || name.endsWith(".$RESERVED")

    /** A hostname the core would take: labels of letters, digits, `-` and `_`, at most 253 long. */
    fun hostnameProblem(host: String): String? {
        if (host.length > 253) return "is too long (253 characters max)"
        if (!hostChars.matches(host)) return "may only contain letters, digits, '-', '_' and dots"
        if (host.split('.').any { it.isEmpty() || it.length > 63 }) return "has an empty or over-long label"
        return null
    }

    /** One `routed_domains` entry: `*`, a hostname, or `*.` and a hostname. */
    fun domainRule(raw: String): String {
        val rule = domainKey(raw)
        if (rule == "*") return rule
        val name = rule.removePrefix("*.")
        if (IpLiteral.isAddress(name.removePrefix("[").removeSuffix("]"))) {
            throw RuleException("$raw is an IP address — list it under IP ranges.")
        }
        if (name.isEmpty() || name.contains('*') || hostnameProblem(name) != null) {
            throw RuleException("$raw is not a domain rule. Use a name, *.suffix or *.")
        }
        if (isReserved(name)) throw RuleException("$raw is in the reserved flextunnel.internal namespace.")
        return rule
    }

    /** One `routed_cidrs` entry: a network with no host bits set, or one address. */
    fun cidrRule(raw: String): IpPrefix {
        val text = raw.trim()
        IpPrefix.host(text)?.let { return it }
        val prefix = IpPrefix.parse(text)
            ?: throw RuleException("$raw is not an IP range. Use a network like 10.0.0.0/8, or one address.")
        val written = IpLiteral.parse(text.substringBefore('/'))!!
        if (!written.contentEquals(prefix.bytes)) {
            throw RuleException("$raw has address bits beyond its prefix. Use $prefix.")
        }
        return prefix
    }

    /**
     * One `exclude_direct_paths` entry, as the core's `DirectPaths` takes it
     * (endpoint.rs): a network or one address of either family. Host bits
     * are dropped, not refused, and an IPv4-mapped network is the IPv4 one it
     * stands for, since the core compares a path's addresses that way. Its
     * prefix length is stricter than a routed CIDR's (ipnet, not ipnetwork):
     * plain digits, at most 2 for IPv4 and 3 for IPv6.
     */
    fun directPathNetwork(raw: String): IpPrefix {
        val text = raw.trim()
        val length = text.substringAfter('/', "")
        val lengthOk = '/' !in text ||
            (length.length in 1..(if (':' in text) 3 else 2) && length.all { it in '0'..'9' })
        val prefix = (IpPrefix.host(text) ?: IpPrefix.parse(text))?.takeIf { lengthOk }
            ?: throw RuleException("$raw is not a network such as 10.147.0.0/16, nor an IP address.")
        val b = prefix.bytes
        val mapped = b.size == 16 && prefix.prefixLength >= 96 &&
            (0 until 10).all { b[it] == 0.toByte() } && b[10] == 0xff.toByte() && b[11] == 0xff.toByte()
        return if (mapped) IpPrefix.of(b.copyOfRange(12, 16), prefix.prefixLength - 96)!! else prefix
    }

    /**
     * Normalize [destination] and check it against [others] (every other saved
     * destination): names and servers are unique, and no rule is on two
     * destinations — a tie the core refuses.
     */
    fun destination(destination: Destination, others: List<Destination>): Destination {
        val name = destinationName(destination.name)
        val nodeId = serverNodeId(destination.serverNodeId)
        val fingerprint = serverFingerprint(destination.serverFingerprint)
        val domains = destination.routedDomains.map { domainRule(it) }.distinct()
        val cidrs = destination.routedCidrs.map { it.trim() }.filter { it.isNotEmpty() }
        val prefixes = cidrs.map { cidrRule(it) }
        others.firstOrNull { it.name == name }?.let { throw RuleException("Another destination is already named $name.") }
        val key = serverKey(nodeId)
        others.firstOrNull { o -> serverKey(o.serverNodeId)?.contentEquals(key) == true }
            ?.let { throw RuleException("${it.name} already reaches that server.") }
        for (rule in domains) {
            others.firstOrNull { o -> o.routedDomains.any { domainKey(it) == rule } }
                ?.let { throw RuleException("$rule is already routed through ${it.name}.") }
        }
        for ((i, prefix) in prefixes.withIndex()) {
            others.firstOrNull { o -> o.routedCidrs.any { runCatching { cidrRule(it) }.getOrNull() == prefix } }
                ?.let { throw RuleException("${cidrs[i]} is already routed through ${it.name}.") }
        }
        return destination.copy(
            name = name,
            serverNodeId = nodeId,
            serverFingerprint = fingerprint,
            routedDomains = domains,
            routedCidrs = cidrs,
        )
    }

    /** A port number field. */
    fun port(raw: String, what: String): Int {
        val port = raw.trim().toIntOrNull()
        if (port == null || port !in 1..65535) throw RuleException("$what must be a number from 1 to 65535.")
        return port
    }

    /** Whether some destination routes [host]. */
    fun routes(host: String, destinations: List<Destination>): Boolean = destinationFor(host, destinations) != null

    /**
     * The destination that routes [host], by the core's precedence: a loopback
     * name, then an exact domain, the longest `*.suffix` (not its bare apex),
     * `*`, or for an address literal the narrowest routed network. Null when
     * none does.
     */
    fun destinationFor(host: String, destinations: List<Destination>): Destination? {
        val h = host.trim().lowercase().removeSuffix(".")
        destinations.firstOrNull { h == it.loopbackHost }?.let { return it }
        if (isReserved(h)) return null
        val address = IpLiteral.parse(h.removePrefix("[").removeSuffix("]"))
        // How closely one destination's rules match; no two match equally.
        fun specificity(d: Destination): Int? = if (address != null) {
            d.routedCidrs.mapNotNull { raw ->
                runCatching { cidrRule(raw) }.getOrNull()?.takeIf { it.containsAddress(address) }?.prefixLength
            }.maxOrNull()
        } else {
            d.routedDomains.mapNotNull { raw ->
                val rule = domainKey(raw)
                when {
                    rule == h -> Int.MAX_VALUE
                    rule == "*" -> 0
                    rule.startsWith("*.") && h.endsWith(rule.substring(1)) -> rule.length
                    else -> null
                }
            }.maxOrNull()
        }
        return destinations.mapNotNull { d -> specificity(d)?.let { it to d } }.maxByOrNull { it.first }?.second
    }

    /**
     * The [forwards] some destination in [destinations] routes. A forward with
     * no route is invalid, so the saved ones are loaded through this: one left
     * by a destination that did not load would otherwise block saving any
     * destination (no change may strand a forward).
     */
    fun routedForwards(forwards: List<PortForward>, destinations: List<Destination>): List<PortForward> =
        forwards.filter { routes(it.remoteHost, destinations) }

    /**
     * What already has local port [port]: the SOCKS5 proxy while it is on, or
     * one of the [others], whichever destination it goes through and whether
     * or not it is switched on. Null when nothing does.
     */
    fun portCollision(
        port: Int,
        others: List<PortForward>,
        settings: SessionSettings,
        destinations: List<Destination>,
    ): PortCollision? {
        fun taken(p: Int) = (settings.socksEnabled && settings.socksPort == p) || others.any { it.localPort == p }
        if (!taken(port)) return null
        val owner = if (settings.socksEnabled && settings.socksPort == port) {
            "the SOCKS5 proxy"
        } else {
            describe(others.first { it.localPort == port }, destinations)
        }
        // The next one up, else the nearest below; never one below 1024, which apps can't bind.
        val free = (maxOf(port + 1, 1024)..65535).firstOrNull { !taken(it) }
            ?: (port - 1 downTo 1024).firstOrNull { !taken(it) }
        return PortCollision("Port $port is already used by $owner.", free)
    }

    /**
     * [forward] by name, with the destination that routes it: several
     * destinations often have a forward for the same service.
     */
    private fun describe(forward: PortForward, destinations: List<Destination>): String {
        val name = forward.label.ifEmpty { "${forward.remoteHost}:${forward.remotePort}" }
        val via = destinationFor(forward.remoteHost, destinations)?.let { " via ${it.name}" } ?: ""
        return "forward \"$name\"$via"
    }

    /**
     * Normalize [forward] and check it against [others] and the session: its
     * local port is its own (see [portCollision]), and its host is routed by a
     * destination.
     */
    fun forward(
        forward: PortForward,
        others: List<PortForward>,
        settings: SessionSettings,
        destinations: List<Destination>,
    ): PortForward {
        val host = forward.remoteHost.trim()
        if (host.isEmpty()) throw RuleException("Remote host is required.")
        if (IpLiteral.parse(host.removePrefix("[").removeSuffix("]")) == null) {
            hostnameProblem(host.removeSuffix("."))?.let { throw RuleException("Remote host $it.") }
        }
        if (forward.localPort !in 1..65535 || forward.remotePort !in 1..65535) {
            throw RuleException("Ports must be from 1 to 65535.")
        }
        portCollision(forward.localPort, others, settings, destinations)?.let { throw RuleException(it.message) }
        if (!routes(host, destinations)) {
            throw RuleException("No destination routes $host. Use <name>.${Destination.LOOPBACK_SUFFIX} for a server's own ports, or add the host to a destination's routes.")
        }
        return forward.copy(label = forward.label.trim(), remoteHost = host)
    }

    /**
     * The session settings: a valid SOCKS5 port no forward has,
     * http(s) relay URLs, and excluded direct paths that are networks or
     * addresses (normalized, duplicates dropped).
     */
    fun settings(settings: SessionSettings, forwards: List<PortForward>): SessionSettings {
        if (settings.socksPort !in 1..65535) throw RuleException("SOCKS5 port must be from 1 to 65535.")
        if (settings.socksEnabled) {
            forwards.firstOrNull { it.localPort == settings.socksPort }
                ?.let { throw RuleException("Port ${settings.socksPort} is used by forward ${it.label.ifEmpty { it.remoteHost }}.") }
        }
        val relays = settings.relayUrls.map { it.trim() }.filter { it.isNotEmpty() }
        for (url in relays) {
            val uri = runCatching { URI(url) }.getOrNull()
            if (uri == null || (uri.scheme != "https" && uri.scheme != "http") || uri.host.isNullOrEmpty()) {
                throw RuleException("$url is not a relay URL (https://relay.example/).")
            }
        }
        val excluded = settings.excludeDirectPaths.filter { it.isNotBlank() }
            .map { directPathNetwork(it).toString() }
            .distinct()
        return settings.copy(relayUrls = relays, excludeDirectPaths = excluded)
    }
}
