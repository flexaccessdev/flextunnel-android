package dev.flexaccess.flextunnel

import android.content.Context
import dev.flexaccess.flextunnel.tunnelcore.Destination
import dev.flexaccess.flextunnel.tunnelcore.PortForward
import dev.flexaccess.flextunnel.tunnelcore.RuleException
import dev.flexaccess.flextunnel.tunnelcore.Rules
import dev.flexaccess.flextunnel.tunnelcore.SessionSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** What [ProfileStore] keeps, each part loaded, refused and discarded on its own. */
enum class ProfilePart(val title: String) {
    DESTINATIONS("destinations"),
    FORWARDS("port forwards"),
    SETTINGS("settings"),
}

/** Something stored in [part] that couldn't be read: the [message] to show, and what discarding it asks first. */
data class Unreadable(val part: ProfilePart, val message: String, val confirmDiscard: String)

/**
 * What the session is made of: the destinations, the port forwards and the
 * session settings, as JSON in a private `SharedPreferences` file — none of it
 * secret. The relay token is, so it lives in the [SecretStore]; the auth key is
 * a reference into [AuthKeyStore].
 *
 * Every change is validated against the rest ([Rules]) and written
 * synchronously; a method returns a user-facing error message, or null once
 * the change is saved.
 *
 * What is stored but can't be read is never written over. A part that can't be
 * read at all refuses every change; an entry that can't be read is left out and
 * written back as it was. Both are reported in [unreadable], until the user
 * discards them ([discardUnreadable]).
 */
class ProfileStore(context: Context, private val secrets: SecretStore) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The parts that couldn't be read at all: nothing is written over them. */
    private var refused = emptySet<ProfilePart>()

    /** Entries that couldn't be read, as stored: written back with the rest of their list. */
    private var keptDestinations = emptyList<Any>()
    private var keptForwards = emptyList<Any>()

    /** Forwards no destination that loaded routes, while others didn't load: theirs may be among those. */
    private var hiddenForwards = emptyList<PortForward>()

    private val _destinations = MutableStateFlow(
        readList(ProfilePart.DESTINATIONS, KEY_DESTINATIONS, { keptDestinations = it }) { Destination.fromJson(it) },
    )
    val destinations: StateFlow<List<Destination>> = _destinations.asStateFlow()

    private val _forwards = MutableStateFlow(
        readList(ProfilePart.FORWARDS, KEY_FORWARDS, { keptForwards = it }) { PortForward.fromJson(it) }.let { all ->
            val routed = Rules.routedForwards(all, _destinations.value)
            if (ProfilePart.DESTINATIONS in refused || keptDestinations.isNotEmpty()) hiddenForwards = all - routed.toSet()
            routed
        },
    )
    val forwards: StateFlow<List<PortForward>> = _forwards.asStateFlow()

    private val _settings = MutableStateFlow(
        prefs.getString(KEY_SETTINGS, null)?.let { json ->
            runCatching { SessionSettings.fromJson(JSONObject(json)) }.getOrElse {
                refused += ProfilePart.SETTINGS
                null
            }
        } ?: SessionSettings(),
    )
    val settings: StateFlow<SessionSettings> = _settings.asStateFlow()

    private val _unreadable = MutableStateFlow(findUnreadable())
    val unreadable: StateFlow<List<Unreadable>> = _unreadable.asStateFlow()

    /** The stored relay token, or null when there is none; throws [SecretStoreException] when it can't be read. */
    fun relayToken(): String? = secrets.get(SECRET_RELAY_TOKEN)

    /**
     * Give up what couldn't be read in [part], keeping what could. The forwards
     * hidden for want of an unreadable destination go with the destinations.
     */
    @Synchronized
    fun discardUnreadable(part: ProfilePart): String? {
        val edit = prefs.edit()
        when (part) {
            ProfilePart.DESTINATIONS -> {
                edit.putString(KEY_DESTINATIONS, json(_destinations.value.map { it.toJson() }))
                if (ProfilePart.FORWARDS !in refused) {
                    edit.putString(KEY_FORWARDS, json(_forwards.value.map { it.toJson() } + keptForwards))
                }
            }
            ProfilePart.FORWARDS -> edit.putString(KEY_FORWARDS, json((_forwards.value + hiddenForwards).map { it.toJson() }))
            ProfilePart.SETTINGS -> edit.remove(KEY_SETTINGS)
        }
        if (!edit.commit()) return "Couldn't discard the saved ${part.title}."
        when (part) {
            ProfilePart.DESTINATIONS -> {
                keptDestinations = emptyList()
                hiddenForwards = emptyList()
            }
            ProfilePart.FORWARDS -> keptForwards = emptyList()
            ProfilePart.SETTINGS -> {}
        }
        refused -= part
        _unreadable.value = findUnreadable()
        return null
    }

    private fun findUnreadable(): List<Unreadable> = ProfilePart.entries.mapNotNull { part ->
        val kept = when (part) {
            ProfilePart.DESTINATIONS -> keptDestinations.size
            ProfilePart.FORWARDS -> keptForwards.size
            ProfilePart.SETTINGS -> 0
        }
        val hidden = if (part == ProfilePart.DESTINATIONS) hiddenForwards.size else 0
        val message = when {
            part in refused -> "The saved ${part.title} couldn't be read. They are kept as they are, and can't be changed until you discard them."
            kept > 0 -> "Saved ${part.title} that couldn't be read: $kept. Kept as saved, and not used."
            else -> return@mapNotNull null
        }
        Unreadable(
            part,
            message + if (hidden > 0) " Port forwards hidden because no other destination routes them: $hidden." else "",
            "This deletes the saved ${part.title} that couldn't be read" +
                (if (hidden > 0) ", and the hidden port forwards ($hidden)" else "") + ". It can't be undone.",
        )
    }

    /** Why [part] can't be written, or null when it can. */
    private fun refusal(part: ProfilePart): String? = if (part !in refused) {
        null
    } else {
        "The saved ${part.title} couldn't be read, so they can't be changed. Discard them on the home screen to start fresh."
    }

    @Synchronized
    fun saveDestination(destination: Destination): String? {
        val others = _destinations.value.filter { it.id != destination.id }
        val valid = try {
            Rules.destination(destination, others)
        } catch (e: RuleException) {
            return e.message
        }
        val previous = _destinations.value.firstOrNull { it.id == destination.id }
        val next = if (previous == null) {
            _destinations.value + valid
        } else {
            _destinations.value.map { if (it.id == valid.id) valid else it }
        }
        // A rename or a route change must not strand a forward that used it.
        stranded(next)?.let { return it }
        return writeDestinations(next)
    }

    @Synchronized
    fun deleteDestination(id: String): String? {
        val next = _destinations.value.filter { it.id != id }
        stranded(next)?.let { return it }
        return writeDestinations(next)
    }

    /** The forward that no destination in [destinations] would route any more, as a message. */
    private fun stranded(destinations: List<Destination>): String? {
        val forward = _forwards.value.firstOrNull { !Rules.routes(it.remoteHost, destinations) } ?: return null
        return "Forward ${forward.label.ifEmpty { "to ${forward.remoteHost}" }} goes through it: " +
            "change or delete that forward first."
    }

    @Synchronized
    fun saveForward(forward: PortForward): String? {
        val others = _forwards.value.filter { it.id != forward.id }
        val valid = try {
            Rules.forward(forward, others, _settings.value, _destinations.value)
        } catch (e: RuleException) {
            return e.message
        }
        val next = if (_forwards.value.any { it.id == forward.id }) {
            _forwards.value.map { if (it.id == valid.id) valid else it }
        } else {
            _forwards.value + valid
        }
        return writeForwards(next)
    }

    @Synchronized
    fun setForwardEnabled(id: String, enabled: Boolean): String? {
        val forward = _forwards.value.firstOrNull { it.id == id } ?: return null
        return saveForward(forward.copy(enabled = enabled))
    }

    @Synchronized
    fun deleteForward(id: String): String? = writeForwards(_forwards.value.filter { it.id != id })

    /**
     * Save the session settings and the relay token: blank clears it. Null leaves a
     * stored one that can't be read as it is, for the relays it was saved with only.
     */
    @Synchronized
    fun saveSettings(settings: SessionSettings, relayToken: String?): String? {
        // Before the token is written, not only with the settings.
        refusal(ProfilePart.SETTINGS)?.let { return it }
        val valid = try {
            Rules.settings(settings, _forwards.value)
        } catch (e: RuleException) {
            return e.message
        }
        if (!relayToken.isNullOrBlank() && valid.relayUrls.isEmpty()) {
            return "A relay token is only for custom relays: add a relay URL, or clear the token."
        }
        if (relayToken == null && valid.relayUrls != _settings.value.relayUrls) {
            return "The saved relay token couldn't be read. Enter it again or remove it before changing the relays."
        }
        try {
            when {
                relayToken == null -> {}
                relayToken.isBlank() -> secrets.remove(SECRET_RELAY_TOKEN)
                else -> secrets.put(SECRET_RELAY_TOKEN, relayToken.trim())
            }
        } catch (e: SecretStoreException) {
            return "Couldn't save the relay token: ${e.message}"
        }
        return writeSettings(valid)
    }

    /** Select the auth key the session uses; the relay token stays as stored. */
    @Synchronized
    fun selectAuthKey(id: String?): String? {
        val valid = try {
            Rules.settings(_settings.value.copy(authKeyId = id), _forwards.value)
        } catch (e: RuleException) {
            return e.message
        }
        return writeSettings(valid)
    }

    private fun writeSettings(valid: SessionSettings): String? {
        refusal(ProfilePart.SETTINGS)?.let { return it }
        if (!prefs.edit().putString(KEY_SETTINGS, valid.toJson().toString()).commit()) {
            return "Couldn't save the settings."
        }
        _settings.value = valid
        return null
    }

    /**
     * The forwards go with the destinations, in one commit: the ones left out
     * on load ([Rules.routedForwards]) must not come back once a destination
     * makes their host routed again. Forwards that can't be read stay as they are.
     * A hidden forward that [next] routes shows again switched off: the
     * destination may be another server than the one it was for. With its port
     * taken meanwhile, nothing is saved.
     */
    private fun writeDestinations(next: List<Destination>): String? {
        refusal(ProfilePart.DESTINATIONS)?.let { return it }
        val (routed, hidden) = hiddenForwards.partition { Rules.routes(it.remoteHost, next) }
        for (forward in routed) {
            Rules.portCollision(forward.localPort, _forwards.value, _settings.value, next)?.let {
                return "This brings back the hidden forward ${forward.label.ifEmpty { "to ${forward.remoteHost}" }}, but " +
                    "${it.message.replaceFirstChar(Char::lowercase)} Free that port first."
            }
        }
        val forwards = _forwards.value + routed.map { it.copy(enabled = false) }
        val edit = prefs.edit().putString(KEY_DESTINATIONS, json(next.map { it.toJson() } + keptDestinations))
        if (ProfilePart.FORWARDS !in refused) edit.putString(KEY_FORWARDS, forwardsJson(forwards, hidden))
        if (!edit.commit()) {
            return "Couldn't save the destinations."
        }
        _destinations.value = next
        _forwards.value = forwards
        hiddenForwards = hidden
        _unreadable.value = findUnreadable()
        return null
    }

    private fun writeForwards(next: List<PortForward>): String? {
        refusal(ProfilePart.FORWARDS)?.let { return it }
        if (!prefs.edit().putString(KEY_FORWARDS, forwardsJson(next, hiddenForwards)).commit()) {
            return "Couldn't save the forwards."
        }
        _forwards.value = next
        return null
    }

    private fun forwardsJson(shown: List<PortForward>, hidden: List<PortForward>): String =
        json((shown + hidden).map { it.toJson() } + keptForwards)

    private fun json(entries: List<Any>): String = JSONArray(entries).toString()

    /** The entries of [part]'s list that parse; the others go to [keep], and a value that is no list is [refused]. */
    private fun <T : Any> readList(part: ProfilePart, key: String, keep: (List<Any>) -> Unit, parse: (JSONObject) -> T): List<T> {
        val json = prefs.getString(key, null) ?: return emptyList()
        val array = runCatching { JSONArray(json) }.getOrElse {
            refused += part
            return emptyList()
        }
        val unread = ArrayList<Any>()
        val read = (0 until array.length()).mapNotNull { i ->
            // An element missing altogether (`[a,,b]`), which Android's parser takes, is null.
            val entry = array.opt(i) ?: JSONObject.NULL
            runCatching { parse(entry as JSONObject) }.getOrElse {
                unread += entry
                null
            }
        }
        keep(unread)
        return read
    }

    private companion object {
        const val PREFS = "flextunnel-profiles"
        const val KEY_DESTINATIONS = "destinations"
        const val KEY_FORWARDS = "forwards"
        const val KEY_SETTINGS = "settings"
        const val SECRET_RELAY_TOKEN = "relay-token"
    }
}
