package dev.flexaccess.flextunnel

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.flexaccess.flextunnel.tunnelcore.SecretKeyCheck
import dev.flexaccess.flextunnel.tunnelcore.SecretKeyRefusal
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The key format as the linked core reads and writes it (`flexaccess-keys`):
 * a secret key and a public key ID each end in a checksum, so a mistyped
 * secret is refused when it is pasted — and told apart from something that
 * isn't a secret key at all, by the core's own word for each. These need the
 * native library and nothing else:
 * no servers, so they run without scripts/e2e.sh's arguments too.
 */
@RunWith(AndroidJUnit4::class)
class AuthKeyTest {
    /** [token] with the character at [offset] after its prefix replaced by another one of the alphabet. */
    private fun mistyped(token: String, offset: Int = 0): String {
        val at = token.indexOf(':') + 1 + offset
        return token.replaceRange(at, at + 1, if (token[at] == 'A') "B" else "A")
    }

    private fun generate(): AuthKey.Keypair = checkNotNull(AuthKey.generate()) { "key generation failed" }

    @Test
    fun aGeneratedKeyIsChecksummedAndDerivesItsId() {
        val pair = generate()
        // The seed and its checksum, 36 bytes, in unpadded base64url.
        assertTrue(pair.secretKey.startsWith(SECRET_PREFIX))
        assertEquals(SECRET_PREFIX.length + 48, pair.secretKey.length)
        // The public key's SHA-384 and its checksum, 52 bytes: 81 characters
        // with the prefix, as the core's flextunnel.h says.
        assertTrue(pair.publicKeyId, pair.publicKeyId.startsWith(ID_PREFIX))
        assertEquals(81, pair.publicKeyId.length)

        assertEquals(SecretKeyCheck.Valid(pair.publicKeyId), AuthKey.check(pair.secretKey))
        // The core trims what it is handed, as a pasted key needs.
        assertEquals(SecretKeyCheck.Valid(pair.publicKeyId), AuthKey.check(" ${pair.secretKey}\n"))
    }

    /**
     * One wrong character anywhere — in the seed or in the checksum itself —
     * is a typo, not another key.
     */
    @Test
    fun aMistypedSecretIsRefusedAsMistyped() {
        val secret = generate().secretKey
        for (offset in listOf(0, 20, 47)) {
            assertEquals("offset $offset", SecretKeyCheck.Refused(SecretKeyRefusal.MISTYPED), AuthKey.check(mistyped(secret, offset)))
        }
    }

    @Test
    fun whatIsNotASecretKeyIsRefusedAsMalformed() {
        val pair = generate()
        val body = pair.secretKey.removePrefix(SECRET_PREFIX)
        val notKeys = listOf(
            "", "nope", SECRET_PREFIX,
            // Another prefix, and a public key ID, which is not a secret.
            "ed25519-sec:$body", body, pair.publicKeyId,
            // A seed alone, 32 bytes: no checksum, so not a secret key.
            SECRET_PREFIX + "A".repeat(43),
            // Too long, and not base64url.
            pair.secretKey + "AAAA", SECRET_PREFIX + "!".repeat(48),
        )
        for (notKey in notKeys) {
            assertEquals(notKey, SecretKeyCheck.Refused(SecretKeyRefusal.MALFORMED), AuthKey.check(notKey))
        }
    }

    /**
     * The key list takes a pasted secret only when the core does, saying
     * which refusal it was, and stores nothing for one refused.
     */
    @Test
    fun theKeyListRefusesAMistypedOrMalformedSecretSayingWhich() {
        val secrets = MemorySecretStore()
        val store = AuthKeyStore(secrets)
        val pair = generate()

        val typo = store.add("typo", mistyped(pair.secretKey, 20)).exceptionOrNull()
        assertEquals(SecretKeyRefusal.MISTYPED.message, typo?.message)
        val notKey = store.add("not a key", pair.publicKeyId).exceptionOrNull()
        assertEquals(SecretKeyRefusal.MALFORMED.message, notKey?.message)
        assertTrue(store.keys.value.isEmpty())
        assertNull(secrets.get(KEY_LIST))

        val added = store.add("phone", " ${pair.secretKey}\n").getOrThrow()
        assertEquals(pair.publicKeyId, added.publicKeyId)
        assertEquals(pair.secretKey, added.secret)
    }

    /**
     * A stored secret the core refuses is not a key: it is left out when the
     * list loads, and gone from the store at the next write. Nothing reads or
     * converts a key in another format.
     */
    @Test
    fun aStoredSecretTheCoreRefusesIsDropped() {
        val pair = generate()
        val record = { id: String, name: String, secret: String -> JSONObject().put("id", id).put("name", name).put("secret", secret) }
        val secrets = MemorySecretStore()
        secrets.put(
            KEY_LIST,
            JSONArray()
                .put(record("1", "no checksum", SECRET_PREFIX + "A".repeat(43)))
                .put(record("2", "phone", pair.secretKey))
                .put(record("3", "typo", mistyped(pair.secretKey)))
                .toString(),
        )

        val store = AuthKeyStore(secrets)
        assertEquals(listOf(AuthKeyStore.Key("2", "phone", pair.secretKey, pair.publicKeyId)), store.keys.value)

        assertNull(store.rename("2", "tablet"))
        val written = JSONArray(secrets.get(KEY_LIST))
        assertEquals(1, written.length())
        assertEquals("tablet", written.getJSONObject(0).getString("name"))
        assertFalse("no checksum" in written.toString())
    }

    /**
     * A check that failed says nothing about the record it was for, which
     * may be a key: it is left out, the keys that did check stay usable, and
     * no write goes over what is stored.
     */
    @Test
    fun aFailedCheckLeavesTheStoredListAsItIs() {
        val (kept, other) = generate() to generate()
        val record = { id: String, name: String, secret: String -> JSONObject().put("id", id).put("name", name).put("secret", secret) }
        val stored = JSONArray().put(record("1", "phone", kept.secretKey)).put(record("2", "tablet", other.secretKey)).toString()
        val secrets = MemorySecretStore()
        secrets.put(KEY_LIST, stored)

        // The key library fails on the second record, a key like the first.
        val store = AuthKeyStore(secrets) { secret ->
            if (secret == other.secretKey) SecretKeyCheck.failed("could not read the secret key") else AuthKey.check(secret)
        }
        assertEquals(listOf(AuthKeyStore.Key("1", "phone", kept.secretKey, kept.publicKeyId)), store.keys.value)
        val refused = "Couldn't read the whole key list: a stored key could not be checked (could not read the secret key). " +
            "Keys can't be changed until it can be read."
        assertEquals(refused, store.add("laptop", generate().secretKey).exceptionOrNull()?.message)
        assertEquals(refused, store.rename("1", "handset"))
        assertEquals(refused, store.delete("1"))
        assertEquals(listOf("phone"), store.keys.value.map { it.name })
        assertEquals(stored, secrets.get(KEY_LIST))

        // Read again once the library works, both keys are there.
        assertEquals(listOf(kept.publicKeyId, other.publicKeyId), AuthKeyStore(secrets).keys.value.map { it.publicKeyId })
    }

    /** A pasted key whose check failed is not added, and is not called invalid. */
    @Test
    fun aKeyWhoseCheckFailedIsNotAdded() {
        val secrets = MemorySecretStore()
        val store = AuthKeyStore(secrets) { SecretKeyCheck.failed("could not read the secret key") }
        val message = store.add("phone", generate().secretKey).exceptionOrNull()?.message
        assertEquals("The key could not be checked: could not read the secret key.", message)
        assertTrue(store.keys.value.isEmpty())
        assertNull(secrets.get(KEY_LIST))
    }

    private class MemorySecretStore : SecretStore {
        private val values = HashMap<String, String>()
        override fun get(key: String): String? = values[key]
        override fun put(key: String, value: String) { values[key] = value }
        override fun remove(key: String) { values.remove(key) }
    }

    private companion object {
        const val SECRET_PREFIX = "mldsa87-sec:"
        const val ID_PREFIX = "mldsa87-id:"

        /** The name [AuthKeyStore] keeps its list under. */
        const val KEY_LIST = "auth-keys"
    }
}
