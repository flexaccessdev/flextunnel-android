package dev.flexaccess.flextunnel

import dev.flexaccess.flextunnel.tunnelcore.SecretKeyRefusal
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

    /** What the core makes of a secret key: its public key ID, or why it refuses it. */
    sealed interface Checked {
        data class Valid(val publicKeyId: String) : Checked
        data class Refused(val why: SecretKeyRefusal) : Checked
    }

    /** A fresh ML-DSA-87 keypair; null only if the system RNG failed. */
    fun generate(): Keypair? {
        val obj = runCatching { JSONObject(FlextunnelNative.generateClientKey()) }.getOrNull() ?: return null
        val secret = obj.optString("secret_key", "")
        val publicKeyId = obj.optString("public_key_id", "")
        if (secret.isEmpty() || publicKeyId.isEmpty()) return null
        return Keypair(secret, publicKeyId)
    }

    /**
     * The public key ID of `secret`, or why the core refuses it — which makes
     * this the validator for a pasted key. The core trims what it is handed.
     * Its own message is only read for which refusal it is, never shown.
     *
     * Every failure the native call reports counts as a refusal: the JNI
     * throws one exception type with a message, so a fault of the library
     * itself (AWS-LC failing to expand a well-formed seed, which every seed
     * is) reads as [SecretKeyRefusal.MALFORMED]. [AuthKeyStore] would then
     * leave that key out and drop it at its next write.
     */
    fun check(secret: String): Checked {
        if (secret.isEmpty()) return Checked.Refused(SecretKeyRefusal.MALFORMED)
        return try {
            Checked.Valid(FlextunnelNative.clientPublicKeyId(secret))
        } catch (e: IllegalStateException) {
            Checked.Refused(SecretKeyRefusal.of(e.message))
        }
    }
}
