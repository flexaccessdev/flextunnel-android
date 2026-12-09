package dev.flexaccess.flextunnel

import dev.flexaccess.flextunnel.tunnelcore.SecretKeyCheck
import org.json.JSONObject

/**
 * Client auth keypair primitives, via the native library. A secret key
 * ("mldsa87-sec:…", an ML-DSA-87 key) authenticates this device to a server;
 * its public key ID ("mldsa87-id:…", the SHA-384 of its public key) is not
 * a secret — it goes in the server's authorized_clients file, and it's
 * re-derived from the secret whenever needed rather than stored. Each ends in
 * a checksum, so a mistyped one is refused where it is read instead of
 * standing for another key. Keys are never generated or parsed in Kotlin: the
 * shared FlexAccess key format is owned by the Rust side.
 */
object AuthKey {
    data class Keypair(val secretKey: String, val publicKeyId: String)

    /** A fresh ML-DSA-87 keypair; null only if the system RNG failed. */
    fun generate(): Keypair? {
        val obj = runCatching { JSONObject(FlextunnelNative.generateClientKey()) }.getOrNull() ?: return null
        val secret = obj.optString("secret_key", "")
        val publicKeyId = obj.optString("public_key_id", "")
        if (secret.isEmpty() || publicKeyId.isEmpty()) return null
        return Keypair(secret, publicKeyId)
    }

    /**
     * What the core makes of `secret`, which it trims first: its public key
     * ID, or which refusal it gets — that makes this the validator for a
     * pasted key. The core says which; nothing is read out of a message. A
     * check that itself failed (the native call threw: the key library on a
     * well-formed key, or it came back with nothing) is
     * [SecretKeyCheck.Failed], never a refusal, so a stored key is not taken
     * for something that is no key.
     */
    fun check(secret: String): SecretKeyCheck = try {
        SecretKeyCheck.decode(FlextunnelNative.clientPublicKeyId(secret))
    } catch (e: RuntimeException) {
        SecretKeyCheck.failed(e.message)
    }
}
