package dev.flexaccess.flextunnel

import android.content.ClipboardManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.flexaccess.flextunnel.E2e.CIDR
import dev.flexaccess.flextunnel.E2e.CIDR_RANGE
import dev.flexaccess.flextunnel.E2e.CONNECT_TIMEOUT
import dev.flexaccess.flextunnel.E2e.HOME_TEXT
import dev.flexaccess.flextunnel.E2e.PLAIN
import dev.flexaccess.flextunnel.E2e.SITE
import dev.flexaccess.flextunnel.E2e.assertAnswered
import dev.flexaccess.flextunnel.E2e.clientStatus
import dev.flexaccess.flextunnel.E2e.get
import dev.flexaccess.flextunnel.E2e.getLocal
import dev.flexaccess.flextunnel.E2e.loopback
import dev.flexaccess.flextunnel.E2e.manager
import dev.flexaccess.flextunnel.E2e.retry
import dev.flexaccess.flextunnel.E2e.sitePort
import dev.flexaccess.flextunnel.E2e.socks
import dev.flexaccess.flextunnel.E2e.stopAndWait
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The app's screens against the real servers: the destination editor's
 * checks and its fetch from a server, the forward editor's routing check, the
 * relay settings, and starting and stopping from the home screen while the
 * destinations' rows follow the session. See [E2e] for the servers.
 */
@RunWith(AndroidJUnit4::class)
class ScreensE2eTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    @Before
    fun setUp() {
        E2e.assumeServers()
    }

    @After
    fun tearDown() {
        stopAndWait()
    }

    /**
     * The footer shows the protocol the user compares with the server's
     * `flextunnel --version`; the connect tests prove it matches the e2e servers'.
     */
    @Test
    fun theFooterShowsTheProtocolVersion() {
        E2e.reset(SITE)
        val protocol = FlextunnelNative.protocolVersion()
        assertTrue(protocol > 0)
        val expected = "Flextunnel ${BuildConfig.VERSION_NAME} · core ${BuildConfig.FLEXTUNNEL_CORE_VERSION} · protocol $protocol · alpha"
        compose.onNodeWithTag("home").performScrollToNode(hasText(expected))
        compose.onNodeWithText(expected).assertExists()
    }

    /**
     * The Keys screen copies exactly the public key ID flexaccess-keys
     * printed for the client key, the one the servers authorize.
     */
    @Test
    fun copyingAKeysPublicKeyIdCopiesWhatTheServersAuthorize() {
        E2e.reset(PLAIN)
        val key = manager.authKeys.keys.value.single { it.publicKeyId == E2e.publicKeyId }
        compose.onNodeWithTag("settings").performClick()
        compose.onNodeWithTag("manageKeys").performClick()
        compose.onNodeWithTag("keyActions-${key.id}").performClick()
        compose.onNodeWithTag("copyPublicKeyId").performClick()
        compose.waitForIdle()
        var copied: String? = null
        E2e.runOnMain {
            val clipboard = compose.activity.getSystemService(ClipboardManager::class.java)
            copied = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
        }
        assertEquals(E2e.publicKeyId, copied)
    }

    /**
     * The Keys screen refuses a pasted secret the core does not take, telling
     * one with a mistyped character (its checksum does not match) from
     * something that is no secret key, and adds no key for either.
     */
    @Test
    fun enteringAnExistingKeyRefusesAMistypedOneSayingSo() {
        E2e.reset(PLAIN)
        val before = manager.authKeys.keys.value
        // A name no key has yet (ignoring case, as the list compares them): a
        // taken one is refused before the secret is looked at.
        val unused = { base: String ->
            (0..before.size).map { "$base $it" }.first { name -> before.none { it.name.equals(name, ignoreCase = true) } }
        }
        compose.onNodeWithTag("settings").performClick()
        compose.onNodeWithTag("manageKeys").performClick()
        val enter = { name: String, secret: String ->
            compose.onNodeWithTag("addKey").performClick()
            compose.onNodeWithTag("enterExistingKey").performClick()
            compose.onNodeWithTag("importKey").assertIsNotEnabled()
            compose.onNodeWithTag("importKeyName").performTextInput(name)
            compose.onNodeWithTag("importKeySecret").performTextInput(secret)
            compose.onNodeWithTag("importKey").assertIsEnabled().performClick()
        }

        // The servers' client key with its last character, part of the checksum, changed.
        val last = if (E2e.authKey.last() == 'A') 'B' else 'A'
        enter(unused("mistyped"), E2e.authKey.dropLast(1) + last)
        assertError("The secret key's checksum does not match: check it for a mistyped character.")
        // Its public key ID is no secret key.
        enter(unused("not a key"), E2e.publicKeyId)
        assertError("Not a valid secret key (expected mldsa87-sec: and 48 more characters).")
        // By id: a key's text holds its secret, which a failure here would print.
        assertEquals(before.map { it.id }, manager.authKeys.keys.value.map { it.id })

        // The key itself is taken, down to being the one the list already holds.
        enter(unused("again"), E2e.authKey)
        assertError("Key \"${before.single { it.publicKeyId == E2e.publicKeyId }.name}\" already holds this secret.")
    }

    /**
     * The home screen lists the destinations, and the editor checks a new one
     * — its server key fingerprint, and against the others — before saving it.
     */
    @Test
    fun addingADestinationValidatesItAgainstTheOthers() {
        E2e.reset(SITE, PLAIN)
        compose.onNodeWithTag("destination-$SITE").assertExists()
        compose.onNodeWithTag("destination-$PLAIN").assertExists()

        compose.onNodeWithTag("add-Destinations").performClick()
        compose.onNodeWithTag("nodeId").performTextInput(E2e.cidrNodeId)
        compose.onNodeWithTag("name").performTextInput(SITE)
        // No fingerprint yet, then one cut short.
        compose.onNodeWithTag("save").performClick()
        assertError("Server key fingerprint is required.")
        compose.onNodeWithTag("fingerprint").performTextInput(E2e.cidrFingerprint.dropLast(1))
        compose.onNodeWithTag("save").performClick()
        assertError("That is not a key fingerprint.", prefixOnly = true)
        compose.onNodeWithTag("fingerprint").performTextInput(E2e.cidrFingerprint.takeLast(1))
        // A name another destination already has.
        compose.onNodeWithTag("save").performClick()
        assertError("Another destination is already named $SITE.")

        // Typing on makes it a name of its own.
        compose.onNodeWithTag("name").performTextInput("-lab")
        compose.onNodeWithTag("cidrs").performTextInput(CIDR_RANGE)
        compose.onNodeWithTag("save").performClick()
        compose.waitUntil(5_000) { exists("destination-$SITE-lab") }
        val added = manager.profiles.destinations.value.single { it.name == "$SITE-lab" }
        assertEquals(E2e.cidrNodeId, added.serverNodeId)
        assertEquals(E2e.cidrFingerprint, added.serverFingerprint)
        assertEquals(listOf(CIDR_RANGE), added.routedCidrs)
    }

    /**
     * The editor fills a destination's routes from the server it names: the
     * server is asked before the destination exists and with no session
     * running, and what it routes lands in the fields to be saved. A server
     * that does not prove the key of the fingerprint entered is refused first,
     * saying so, and the routes typed stay as they were.
     */
    @Test
    fun fetchFromServerFillsInWhatTheServerRoutes() {
        E2e.reset(SITE, PLAIN)
        compose.onNodeWithTag("add-Destinations").performClick()
        compose.onNodeWithTag("fetchRoutes").assertIsNotEnabled()
        compose.onNodeWithTag("nodeId").performTextInput(E2e.cidrNodeId)
        compose.onNodeWithTag("fetchRoutes").assertIsNotEnabled()

        // Another server's fingerprint: the cidr server proves its own key.
        compose.onNodeWithTag("fingerprint").performTextInput(E2e.siteFingerprint)
        compose.onNodeWithTag("domains").performTextInput("lab.example")
        compose.onNodeWithTag("cidrs").performTextInput("198.51.100.0/24")
        compose.onNodeWithTag("fetchRoutes").performScrollTo().assertIsEnabled().performClick()
        compose.waitUntil(CONNECT_TIMEOUT) { exists("errorMessage") }
        assertError("Couldn't ask the server: The server did not prove the key this fingerprint names.", prefixOnly = true)
        assertEquals("lab.example", text("domains"))
        assertEquals("198.51.100.0/24", text("cidrs"))

        compose.onNodeWithTag("fingerprint").performTextClearance()
        compose.onNodeWithTag("fingerprint").performTextInput(E2e.cidrFingerprint)
        compose.onNodeWithTag("fetchRoutes").performScrollTo().assertIsEnabled().performClick()

        compose.waitUntil(CONNECT_TIMEOUT) {
            check(!exists("errorMessage")) { "the fetch failed: ${text("errorMessage")}" }
            text("cidrs") == CIDR_RANGE
        }
        assertEquals("", text("domains"))
        compose.onNodeWithTag("name").performScrollTo().performTextInput(CIDR)
        compose.onNodeWithTag("save").performClick()
        compose.waitUntil(5_000) { exists("destination-$CIDR") }
        assertEquals(listOf(CIDR_RANGE), manager.profiles.destinations.value.single { it.name == CIDR }.routedCidrs)
        assertTrue(manager.state.value !is SessionState.Running)
    }

    /**
     * A forward to a host no destination routes is refused, saying so; one to
     * a destination's loopback name saves, and serves once the session is
     * started from the home screen, whose rows then show the forward
     * listening and the destination connected. Stop ends it.
     */
    @Test
    fun forwardsAreCheckedForARouteAndServeOnceStarted() {
        E2e.reset(SITE, PLAIN)
        assertEquals("Off", text("sessionState"))
        compose.onNodeWithTag("add-Port forwards").performClick()
        compose.onNodeWithTag("localPort").performTextInput("$FORWARD_PORT")
        compose.onNodeWithTag("remoteHost").performTextInput("unrouted.example.com")
        compose.onNodeWithTag("remotePort").performTextInput("$sitePort")
        compose.onNodeWithTag("enabled").assertIsOn()
        compose.onNodeWithTag("save").performClick()
        assertError("No destination routes unrouted.example.com.", prefixOnly = true)

        compose.onNodeWithTag("remoteHost").performTextClearance()
        compose.onNodeWithTag("remoteHost").performTextInput(loopback(PLAIN))
        compose.onNodeWithTag("save").performClick()
        compose.waitUntil(5_000) { exists("start") }
        val forward = manager.profiles.forwards.value.single()

        // Its local port is its own: another forward is told so at the field,
        // and can take the port offered instead.
        compose.onNodeWithTag("add-Port forwards").performClick()
        compose.onNodeWithTag("localPort").performTextInput("$FORWARD_PORT")
        compose.onNodeWithTag("useFreePort").performClick()
        compose.waitUntil(5_000) { !exists("useFreePort") }
        assertEquals("${FORWARD_PORT + 1}", text("localPort"))
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntil(5_000) { exists("start") }

        compose.onNodeWithTag("start").performClick()
        compose.waitUntil(20_000) { text("sessionState") == "On" }
        compose.waitUntil(10_000) { exists("forwardStatus-${forward.id}") && text("forwardStatus-${forward.id}").startsWith("Listening") }
        assertEquals("Idle — connects on first use", text("destinationState-$PLAIN"))

        retry(CONNECT_TIMEOUT) { assertAnswered(HOME_TEXT, getLocal(FORWARD_PORT, loopback(PLAIN))) }
        compose.waitUntil(10_000) { text("destinationState-$PLAIN").startsWith("Connected") }
        assertTrue(text("destinationState-$SITE").startsWith("Idle"))

        compose.onNodeWithTag("stop").performClick()
        compose.waitUntil(20_000) { text("sessionState") == "Off" }
    }

    /**
     * A server that turned its implicit loopback off refuses its
     * destination's loopback name. Until a connection has read the server's
     * routes the app can't know it; once one has, the destination's row on
     * the home screen says so. A server that serves its loopback gets no mark.
     */
    @Test
    fun aRefusedLoopbackNameIsMarkedOnceItsServerHasBeenRead() {
        E2e.reset(PLAIN, CIDR)
        compose.onNodeWithTag("start").performClick()
        compose.waitUntil(20_000) { text("sessionState") == "On" }
        assertFalse(exists("loopbackRefused-$CIDR"))

        val refused = runCatching { socks(loopback(CIDR), sitePort).close() }.exceptionOrNull()
        assertTrue("expected a refused CONNECT, got $refused", refused is E2e.SocksRefused)
        compose.waitUntil(10_000) { exists("loopbackRefused-$CIDR") }
        assertEquals("${loopback(CIDR)}: server: not allowed", text("loopbackRefused-$CIDR"))

        retry(CONNECT_TIMEOUT) { assertAnswered(HOME_TEXT, get(loopback(PLAIN), sitePort)) }
        compose.waitUntil(10_000) { text("destinationState-$PLAIN").startsWith("Connected") }
        assertFalse(exists("loopbackRefused-$PLAIN"))
    }

    /**
     * The QUIC address discovery switch is for custom relays only: off-limits
     * without one, on by default with one. Turned off and saved, it reaches
     * the session started next.
     */
    @Test
    fun quicAddrDiscoverySwitchFollowsTheCustomRelaysAndReachesTheSession() {
        E2e.reset(SITE, PLAIN)
        compose.onNodeWithTag("settings").performClick()
        val discovery = compose.onNodeWithTag("relayQuicAddrDiscovery")
        discovery.performScrollTo().assertIsNotEnabled().assertIsOn()

        // Separators alone are no relay: saved, they are the default relays.
        compose.onNodeWithTag("relayUrls").performScrollTo().performTextInput(", \n")
        discovery.performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("relayUrls").performScrollTo().performTextClearance()

        compose.onNodeWithTag("relayUrls").performScrollTo().performTextInput(RELAY)
        discovery.performScrollTo().assertIsEnabled().assertIsOn().performClick()
        discovery.assertIsOff()
        compose.onNodeWithText("Turn it off for relays behind a Cloudflare Tunnel", substring = true).assertExists()
        compose.onNodeWithTag("save").performClick()
        compose.waitUntil(5_000) { exists("start") }
        val saved = manager.profiles.settings.value
        assertEquals(listOf(RELAY), saved.relayUrls)
        assertFalse(saved.relayQuicAddrDiscovery)

        compose.onNodeWithTag("start").performClick()
        compose.waitUntil(20_000) { text("sessionState") == "On" }
        val relays = clientStatus().getValue(PLAIN).getJSONArray("relay_urls")
        assertEquals(RELAY, relays.getString(0).trimEnd('/'))

        // Back to the defaults: the switch is off-limits again, and keeps its value for next time.
        compose.onNodeWithTag("settings").performClick()
        compose.onNodeWithTag("relayUrls").performScrollTo().performTextClearance()
        discovery.performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("save").performClick()
        compose.waitUntil(5_000) { exists("start") || exists("stop") }
        assertEquals(emptyList<String>(), manager.profiles.settings.value.relayUrls)
        // The running session restarted with the default relays.
        compose.waitUntil(20_000) {
            manager.state.value is SessionState.Running &&
                runCatching { clientStatus().getValue(PLAIN).getJSONArray("relay_urls").length() == 0 }.getOrDefault(false)
        }
    }

    /**
     * The direct-path settings: other VPNs are kept off by default; an
     * excluded entry that is no network is refused, and the switch and the
     * networks, saved, reach the session's config normalized.
     */
    @Test
    fun directPathSettingsAreCheckedAndReachTheSession() {
        E2e.reset(PLAIN)
        compose.onNodeWithTag("settings").performClick()
        val vpn = compose.onNodeWithTag("excludeVpnPaths")
        vpn.performScrollTo().assertIsOn().performClick()
        vpn.assertIsOff()
        val networks = compose.onNodeWithTag("excludeDirectPaths")
        networks.performScrollTo().performTextInput("10.147.3.0/16\ntailscale0")
        compose.onNodeWithTag("save").performClick()
        assertError("tailscale0 is not a network such as 10.147.0.0/16, nor an IP address.")
        networks.performScrollTo().performTextClearance()
        networks.performTextInput("10.147.3.0/16, fd00::1")
        compose.onNodeWithTag("save").performClick()
        compose.waitUntil(5_000) { exists("start") }
        val saved = manager.profiles.settings.value
        assertFalse(saved.excludeVpnPaths)
        assertEquals(listOf("10.147.0.0/16", "fd00::1/128"), saved.excludeDirectPaths)

        val config = JSONObject(manager.buildConfig().getOrThrow())
        assertFalse(config.getBoolean("exclude_vpn_paths"))
        assertEquals("10.147.0.0/16", config.getJSONArray("exclude_direct_paths").getString(0))
        compose.onNodeWithTag("start").performClick()
        compose.waitUntil(20_000) { manager.state.value is SessionState.Running }
    }

    // --- Helpers ------------------------------------------------------------

    private fun node(tag: String): SemanticsNodeInteraction = compose.onNodeWithTag(tag, useUnmergedTree = true)

    private fun exists(tag: String): Boolean = compose.onAllNodesWithTagCount(tag) > 0

    /** A text field's input, or a text's words. */
    private fun text(tag: String): String {
        val config = node(tag).fetchSemanticsNode().config
        if (SemanticsProperties.EditableText in config) return config[SemanticsProperties.EditableText].text
        return config.getOrElse(SemanticsProperties.Text) { emptyList() }.joinToString("") { it.text }
    }

    /** The error dialog says [message] (or starts with it); dismissed. */
    private fun assertError(message: String, prefixOnly: Boolean = false) {
        compose.waitUntil(5_000) { exists("errorMessage") }
        val shown = text("errorMessage")
        assertTrue("error dialog says: $shown", if (prefixOnly) shown.startsWith(message) else shown == message)
        compose.onNodeWithText("OK").performClick()
        compose.waitUntil(5_000) { !exists("errorMessage") }
    }

    private fun androidx.compose.ui.test.junit4.AndroidComposeTestRule<*, *>.onAllNodesWithTagCount(tag: String): Int =
        onAllNodes(androidx.compose.ui.test.hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().size

    private companion object {
        const val FORWARD_PORT = 18083
        const val RELAY = "https://relay.e2e.flextunnel.test"
    }
}
