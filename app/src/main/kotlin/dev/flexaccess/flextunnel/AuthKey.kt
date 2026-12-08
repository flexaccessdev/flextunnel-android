package dev.flexaccess.flextunnel

import org.json.JSONObject

/**
 * Client auth keypair primitives, via the native library. A secret key
 * ("mldsa87-sec:…", an ML-DSA-87 key) authenticates this device to a server;
 * its authorized-keys entry ("mldsa87-sha384:…", the SHA-384 of its public key)
 * is not a secret — it goes on the server's authorized_keys file, and it's
 * re-derived from the secret whenever needed rather than
 * stored. Keys are never generated or parsed in Kotlin: the shared FlexAccess
 * key format is owned by the Rust side.
 */
object AuthKey {
    data class Keypair(val secretKey: String, val authorizedKey: String)

    /** A fresh ML-DSA-87 keypair; null only if the system RNG failed. */
    fun generate(): Keypair? {
        val obj = runCatching { JSONObject(FlextunnelNative.generateClientKey()) }.getOrNull() ?: return null
        val secret = obj.optString("secret_key", "")
        val entry = obj.optString("authorized_key", "")
        if (secret.isEmpty() || entry.isEmpty()) return null
        return Keypair(secret, entry)
    }

    /** The authorized-keys entry of `secret`, or null when it isn't a valid secret key. */
    fun authorizedKey(secret: String): String? {
        if (secret.isEmpty()) return null
        return runCatching { FlextunnelNative.clientAuthorizedKey(secret) }.getOrNull()
    }
}
