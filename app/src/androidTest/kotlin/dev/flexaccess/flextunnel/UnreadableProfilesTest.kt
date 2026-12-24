package dev.flexaccess.flextunnel

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.flexaccess.flextunnel.tunnelcore.Destination
import dev.flexaccess.flextunnel.tunnelcore.PortForward
import dev.flexaccess.flextunnel.tunnelcore.SessionSettings
import dev.flexaccess.flextunnel.ui.FlextunnelTheme
import dev.flexaccess.flextunnel.ui.HomeScreen
import dev.flexaccess.flextunnel.ui.SettingsScreen
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

/**
 * Saved destinations, forwards, settings and a relay token that can't be read
 * are never written over: they stay as they are, the app says so, and only the
 * user discards them. No servers needed. Every store here is over preference
 * files of the test's own, never the app's.
 */
@RunWith(AndroidJUnit4::class)
class UnreadableProfilesTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val context = object : ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = super.getSharedPreferences("test-$name", mode)
    }
    private val profiles = context.getSharedPreferences("flextunnel-profiles", Context.MODE_PRIVATE)
    private val secrets = context.getSharedPreferences("flextunnel-secrets", Context.MODE_PRIVATE)

    @Before
    @After
    fun clear() {
        assertTrue(profiles.edit().clear().commit())
        assertTrue(secrets.edit().clear().commit())
    }

    private fun load() = ProfileStore(context, KeystoreSecretStore(context))

    private fun store(key: String, value: String) = assertTrue(profiles.edit().putString(key, value).commit())

    private fun stored(key: String): String? = profiles.getString(key, null)

    private fun entries(key: String): List<String> = JSONArray(stored(key)).let { a -> (0 until a.length()).map { a.get(it).toString() } }

    /** A part that can't be read at all refuses every change, and the others can still be saved. */
    @Test
    fun aPartThatCannotBeReadRefusesChangesUntilDiscarded() {
        store("destinations", NOT_JSON)
        store("forwards", JSONArray().put(forward("lab").toJson()).toString())
        store("settings", NOT_JSON)
        val store = load()
        assertEquals(listOf(ProfilePart.DESTINATIONS, ProfilePart.SETTINGS), store.unreadable.value.map { it.part })
        assertNotNull(store.saveDestination(destination("home")))
        // Refused before the token is written, too.
        assertNotNull(store.saveSettings(SessionSettings(relayUrls = listOf(RELAY)), "token"))
        assertNotNull(store.selectAuthKey("key"))
        assertNull(store.relayToken())
        assertEquals(emptyList<PortForward>(), store.forwards.value)
        assertEquals(NOT_JSON, stored("destinations"))
        assertEquals(NOT_JSON, stored("settings"))
        assertEquals(1, entries("forwards").size)

        // Each is discarded alone; the forward goes with its destination.
        assertNull(store.discardUnreadable(ProfilePart.SETTINGS))
        assertEquals(NOT_JSON, stored("destinations"))
        assertNull(store.saveSettings(SessionSettings(socksPort = 1090), ""))
        assertNull(store.discardUnreadable(ProfilePart.DESTINATIONS))
        assertEquals(emptyList<Unreadable>(), store.unreadable.value)
        assertNull(store.saveDestination(destination("lab")))

        val again = load()
        assertEquals(emptyList<Unreadable>(), again.unreadable.value)
        assertEquals(1090, again.settings.value.socksPort)
        assertEquals(listOf("lab"), again.destinations.value.map { it.name })
        assertEquals(emptyList<PortForward>(), again.forwards.value)
    }

    /** Forwards that can't be read survive a change to the destinations, which are written with them. */
    @Test
    fun unreadableForwardsSurviveAChangeToTheDestinations() {
        store("forwards", NOT_JSON)
        val store = load()
        assertNull(store.saveDestination(destination("home")))
        assertNotNull(store.saveForward(forward("home")))
        assertEquals(NOT_JSON, stored("forwards"))
        assertNull(store.discardUnreadable(ProfilePart.FORWARDS))
        assertNull(store.saveForward(forward("home")))
        assertEquals(listOf("home"), load().forwards.value.map { it.id })
    }

    /**
     * Entries that can't be read are written back as they were by every
     * change, and so is the forward whose destination is one of them; it shows
     * again once that destination can be read.
     */
    @Test
    fun entriesThatCannotBeReadAreWrittenBackWithEveryChange() {
        val lab = destination("lab")
        val noFingerprint = lab.toJson().apply { remove("server_fingerprint") }.toString()
        val noPort = forward("home").toJson().apply { remove("local_port") }.toString()
        store("destinations", "[$noFingerprint, ${destination("home").toJson()}, 7]")
        store("forwards", "[${forward("lab").toJson()}, $noPort]")

        val store = load()
        assertEquals(listOf("home"), store.destinations.value.map { it.name })
        assertEquals(emptyList<PortForward>(), store.forwards.value)
        assertEquals(listOf(ProfilePart.DESTINATIONS, ProfilePart.FORWARDS), store.unreadable.value.map { it.part })
        assertNull(store.saveDestination(destination("office")))
        assertNull(store.saveForward(forward("office", 18091)))
        assertNull(store.deleteDestination("home"))
        assertTrue(entries("destinations").containsAll(listOf(noFingerprint, "7")))
        assertTrue(entries("forwards").containsAll(listOf(forward("lab").toJson().toString(), noPort)))

        // The destination readable again: its forward is back.
        store("destinations", JSONArray(entries("destinations").filter { it != "7" }.map { if (it == noFingerprint) lab.toJson() else JSONObject(it) }).toString())
        assertEquals(setOf("lab", "office"), load().forwards.value.map { it.id }.toSet())

        // Discarding the forwards that can't be read keeps the hidden one.
        assertNull(store.discardUnreadable(ProfilePart.FORWARDS))
        assertEquals(2, entries("forwards").size)
        assertNull(store.discardUnreadable(ProfilePart.DESTINATIONS))
        assertEquals(listOf(forward("office", 18091).toJson().toString()), entries("forwards"))
        assertEquals(emptyList<Unreadable>(), store.unreadable.value)
    }

    /**
     * A destination added in an unreadable one's place may be another server:
     * a hidden forward it routes shows at once, switched off, and is still off
     * after a reload.
     */
    @Test
    fun aHiddenForwardANewDestinationRoutesComesBackSwitchedOff() {
        store("destinations", "[${destination("lab").toJson().apply { remove("server_fingerprint") }}]")
        store("forwards", "[${forward("lab").toJson()}]")
        val store = load()
        assertEquals(emptyList<PortForward>(), store.forwards.value)
        assertNull(store.saveDestination(destination("office").copy(name = "lab")))
        val off = listOf(forward("lab").copy(enabled = false))
        assertEquals(off, store.forwards.value)
        assertEquals(off, load().forwards.value)
    }

    /** A destination whose hidden forward's port was taken meanwhile isn't saved until the port is free. */
    @Test
    fun aDestinationWhoseHiddenForwardCollidesIsNotSaved() {
        store("destinations", "[${destination("home").toJson()}, ${destination("lab").toJson().apply { remove("server_fingerprint") }}]")
        store("forwards", "[${forward("lab").toJson()}]")
        val store = load()
        assertNull(store.saveForward(forward("home")))
        val before = stored("destinations") to stored("forwards")
        assertEquals(
            "This brings back the hidden forward to lab.localhost.flextunnel.internal, but port 18090 is already used by " +
                "forward \"home.localhost.flextunnel.internal:22\" via home. Free that port first.",
            store.saveDestination(destination("lab")),
        )
        assertEquals(before, stored("destinations") to stored("forwards"))
        assertEquals(listOf("home"), store.destinations.value.map { it.name })

        // The proxy's port counts too.
        assertNull(store.deleteForward("home"))
        assertNull(store.saveSettings(SessionSettings(socksPort = 18090), ""))
        assertNotNull(store.saveDestination(destination("lab")))
        assertNull(store.saveSettings(SessionSettings(), ""))
        assertNull(store.saveDestination(destination("lab")))
        assertEquals(listOf(forward("lab").copy(enabled = false)), store.forwards.value)
    }

    /** Android's parser takes a list with an element missing: the store still loads, and keeps the rest. */
    @Test
    fun aListWithAMissingElementLoads() {
        store("destinations", "[${destination("home").toJson()},,]")
        val store = load()
        assertEquals(listOf("home"), store.destinations.value.map { it.name })
        assertEquals(listOf(ProfilePart.DESTINATIONS), store.unreadable.value.map { it.part })
        assertNull(store.saveDestination(destination("office")))
        assertEquals(listOf("home", "office"), load().destinations.value.map { it.name })
    }

    /** A relay token that can't be decrypted is no missing one: it fails what needs it, and stays until replaced or removed. */
    @Test
    fun aRelayTokenThatCannotBeReadIsKept() {
        val keys = AuthKeyStore(KeystoreSecretStore(context))
        val key = keys.add("phone", checkNotNull(AuthKey.generate()).secretKey).getOrThrow()
        val first = load()
        val settings = SessionSettings(relayUrls = listOf(RELAY), authKeyId = key.id)
        assertNull(first.saveDestination(destination("home")))
        assertNull(first.saveSettings(settings, "token"))
        assertTrue(secrets.edit().putString("relay-token", "damaged").commit())

        val manager = SessionManager(context)
        assertThrows(SecretStoreException::class.java) { manager.profiles.relayToken() }
        val failure = manager.buildConfig().exceptionOrNull()?.message
        assertTrue("$failure", failure!!.startsWith("The saved relay token couldn't be read."))
        // Kept for the relays it was saved with, never for others.
        assertNotNull(manager.profiles.saveSettings(settings.copy(relayUrls = listOf("https://other.e2e.flextunnel.test")), null))
        assertNotNull(manager.profiles.saveSettings(settings.copy(relayUrls = emptyList()), null))
        assertEquals(listOf(RELAY), manager.profiles.settings.value.relayUrls)
        // Saved with nothing entered: kept.
        val saves = AtomicInteger()
        show { SettingsScreen(manager, onKeys = {}, onDone = { saves.incrementAndGet() }) }
        compose.onNodeWithTag("save").performClick()
        compose.waitUntil(5_000) { saves.get() == 1 }
        assertEquals("damaged", secrets.getString("relay-token", null))

        // Removed on the screen, it goes with the save.
        compose.onNodeWithTag("removeRelayToken").performScrollTo().performClick()
        compose.onAllNodesWithTag("removeRelayToken").assertCountEquals(0)
        compose.onNodeWithTag("save").performClick()
        compose.waitUntil(5_000) { saves.get() == 2 }
        assertNull(manager.profiles.relayToken())
        assertTrue(manager.buildConfig().isSuccess)
    }

    /** The home screen says what couldn't be read, and discards it only once confirmed. */
    @Test
    fun theHomeScreenShowsWhatCannotBeReadAndDiscardsItOnceConfirmed() {
        store("destinations", NOT_JSON)
        val manager = SessionManager(context)
        show { HomeScreen(manager, onStart = {}, onEditDestination = {}, onEditForward = {}, onSettings = {}, onBrowserHelp = {}) }
        compose.onNodeWithTag("unreadable-DESTINATIONS")
            .assertTextEquals("The saved destinations couldn't be read. They are kept as they are, and can't be changed until you discard them.")
        compose.onNodeWithTag("discard-DESTINATIONS").performClick()
        assertEquals(NOT_JSON, stored("destinations"))
        compose.onNodeWithTag("confirmDiscard").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("unreadable-DESTINATIONS").fetchSemanticsNodes().isEmpty() }
        assertEquals("[]", stored("destinations"))
    }

    private fun show(content: @androidx.compose.runtime.Composable () -> Unit) {
        E2e.runOnMain { compose.activity.setContent { FlextunnelTheme { content() } } }
        compose.waitForIdle()
    }

    private fun destination(name: String) = Destination(name, name, NODE_IDS.getValue(name).toString().repeat(64), FINGERPRINT)

    /** The forward [name], to the loopback of the destination of that name. */
    private fun forward(name: String, port: Int = 18090) = PortForward(name, "", port, E2e.loopback(name), 22)

    private companion object {
        const val NOT_JSON = "{not a list"
        const val RELAY = "https://relay.e2e.flextunnel.test"
        val NODE_IDS = mapOf("home" to 'a', "lab" to 'b', "office" to 'c')
        val FINGERPRINT = "SHA384:" + "A".repeat(64)
    }
}
