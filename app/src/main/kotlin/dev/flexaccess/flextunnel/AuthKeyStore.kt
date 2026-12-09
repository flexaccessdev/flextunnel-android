package dev.flexaccess.flextunnel

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import dev.flexaccess.flextunnel.tunnelcore.SecretKeyCheck
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * The app's named client auth keys — the same model the desktop and iOS apps
 * use: one list of keypairs, of which the session settings select one by id
 * ([dev.flexaccess.flextunnel.tunnelcore.SessionSettings.authKeyId]) to
 * authenticate to every destination.
 *
 * The whole list persists as one JSON document in the [SecretStore] (names
 * ride along with the secrets; public key IDs are never stored — each
 * is re-derived via the FFI on load, by [check]). A stored secret the core
 * refuses is not a key: it is left out, and gone from the store at the next
 * write. A check that failed is no refusal: its record is left out of the
 * view and the list is left as stored, with every write refused.
 */
class AuthKeyStore(private val secrets: SecretStore, private val check: (String) -> SecretKeyCheck = AuthKey::check) {
    /** One named keypair. `publicKeyId` is derived, not persisted. */
    data class Key(val id: String, val name: String, val secret: String, val publicKeyId: String)

    private val _keys = MutableStateFlow<List<Key>>(emptyList())
    val keys: StateFlow<List<Key>> = _keys.asStateFlow()

    /**
     * Why the stored list couldn't be read in full, or null once it was (an
     * absent entry counts: a fresh install genuinely has no keys). While set,
     * every write is refused — persisting would replace the real list with
     * this partial view. The list is read once, when the app starts.
     */
    private var loadError: String? = null

    init {
        val json = try {
            secrets.get(KEY_LIST)
        } catch (e: SecretStoreException) {
            loadError = "Couldn't read the key list: ${e.message}. Keys can't be changed until it can be read."
            null
        }
        if (loadError == null && json != null) {
            val parsed = runCatching { JSONArray(json) }.getOrNull()
            if (parsed == null) {
                // Undecodable JSON is a load failure too, never an empty list.
                loadError = "The stored key list couldn't be decoded. Keys can't be changed until it can be read."
            } else {
                // A record whose secret the core refuses is not a key: drop it
                // rather than carry one that can never connect. A check that
                // failed says nothing about its record, which may be a key:
                // it is left out of the view, the keys that did check stay
                // usable, and nothing is written over the stored list.
                val loaded = ArrayList<Key>()
                for (obj in (0 until parsed.length()).mapNotNull { parsed.optJSONObject(it) }) {
                    val secret = obj.optString("secret", "")
                    when (val checked = check(secret)) {
                        is SecretKeyCheck.Valid -> loaded += Key(obj.optString("id"), obj.optString("name", "Unnamed"), secret, checked.publicKeyId)
                        is SecretKeyCheck.Refused -> {}
                        is SecretKeyCheck.Failed ->
                            loadError = "Couldn't read the whole key list: a stored key could not be checked (${checked.reason}). " +
                                "Keys can't be changed until it can be read."
                    }
                }
                _keys.value = loaded
            }
        }
    }

    fun key(id: String): Key? = _keys.value.firstOrNull { it.id == id }

    /**
     * Validate and add a key: the name is non-empty and unique (ignoring case)
     * and the core must take the secret (a refusal says whether it was mistyped
     * or is no secret key). The same keypair twice under two names is an
     * accidental re-add, not a use case. Returns the key, or an error message.
     */
    @Synchronized
    fun add(rawName: String, rawSecret: String): Result<Key> {
        loadError?.let { return Result.failure(AuthKeyStoreException(it)) }
        val name = when (val r = validated(rawName, excluding = null)) {
            is Validated.Ok -> r.name
            is Validated.Err -> return Result.failure(AuthKeyStoreException(r.message))
        }
        val secret = rawSecret.trim()
        val publicKeyId = when (val checked = check(secret)) {
            is SecretKeyCheck.Valid -> checked.publicKeyId
            is SecretKeyCheck.Refused -> return Result.failure(AuthKeyStoreException(checked.why.message))
            is SecretKeyCheck.Failed -> return Result.failure(AuthKeyStoreException("The key could not be checked: ${checked.reason}."))
        }
        _keys.value.firstOrNull { it.publicKeyId == publicKeyId }?.let {
            return Result.failure(AuthKeyStoreException("Key \"${it.name}\" already holds this secret."))
        }
        val key = Key(UUID.randomUUID().toString(), name, secret, publicKeyId)
        val previous = _keys.value
        _keys.value = previous + key
        persist()?.let {
            _keys.value = previous
            return Result.failure(AuthKeyStoreException(it))
        }
        return Result.success(key)
    }

    /** Rename `id`; returns a user-facing error message, or null on success. */
    @Synchronized
    fun rename(id: String, newName: String): String? {
        loadError?.let { return it }
        val previous = _keys.value
        val index = previous.indexOfFirst { it.id == id }
        if (index < 0) return "That key is no longer in the list."
        val name = when (val r = validated(newName, excluding = id)) {
            is Validated.Ok -> r.name
            is Validated.Err -> return r.message
        }
        _keys.value = previous.toMutableList().also { it[index] = it[index].copy(name = name) }
        persist()?.let {
            _keys.value = previous
            return it
        }
        return null
    }

    /**
     * Delete `id`; returns an error message when the removal couldn't be written
     * back. A session already running keeps its key until it stops.
     */
    @Synchronized
    fun delete(id: String): String? {
        loadError?.let { return it }
        val previous = _keys.value
        if (previous.none { it.id == id }) return null
        _keys.value = previous.filter { it.id != id }
        persist()?.let {
            _keys.value = previous
            return it
        }
        return null
    }

    private sealed class Validated {
        class Ok(val name: String) : Validated()
        class Err(val message: String) : Validated()
    }

    private fun validated(raw: String, excluding: String?): Validated {
        val name = raw.trim()
        if (name.isEmpty()) return Validated.Err("Key name is required.")
        val taken = _keys.value.any { it.id != excluding && it.name.equals(name, ignoreCase = true) }
        return if (taken) Validated.Err("Another key is already named that.") else Validated.Ok(name)
    }

    /** Write the whole list back; returns a user-facing error message on failure. */
    private fun persist(): String? {
        loadError?.let { return it }
        val array = JSONArray()
        _keys.value.forEach {
            array.put(JSONObject().put("id", it.id).put("name", it.name).put("secret", it.secret))
        }
        return try {
            secrets.put(KEY_LIST, array.toString())
            null
        } catch (e: SecretStoreException) {
            "Couldn't save the key list: ${e.message}"
        }
    }

    private companion object {
        const val KEY_LIST = "auth-keys"
    }
}

class AuthKeyStoreException(message: String) : Exception(message)
