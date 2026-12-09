package dev.flexaccess.flextunnel.tunnelcore

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The core's refusals of a secret key, as `FlextunnelNative.clientPublicKeyId`
 * throws them: "invalid secret key: " and flexaccess-keys' `decode_checked`
 * message. The app's instrumented AuthKeyTest holds the linked core to them.
 */
class SecretKeyRefusalTest {
    @Test fun aChecksumThatDoesNotMatchIsMistyped() {
        val core = "invalid secret key: private key checksum does not match: check it for a mistyped character"
        assertEquals(SecretKeyRefusal.MISTYPED, SecretKeyRefusal.of(core))
    }

    @Test fun anythingElseIsMalformed() {
        val core = listOf(
            "invalid secret key: private key must start with 'mldsa87-sec:'",
            "invalid secret key: private key is not valid base64url",
            // A seed alone, with no checksum: the message names the checksum's
            // length, and is still not a mismatch.
            "invalid secret key: private key must decode to 36 bytes (32 bytes and a 4-byte checksum), got 32",
            "",
        )
        for (message in core) assertEquals(message, SecretKeyRefusal.MALFORMED, SecretKeyRefusal.of(message))
        assertEquals(SecretKeyRefusal.MALFORMED, SecretKeyRefusal.of(null))
    }

    /** What the Keys screen shows says what to check, and what a secret key looks like. */
    @Test fun refusalsSayWhatToCheck() {
        assertTrue("mistyped character" in SecretKeyRefusal.MISTYPED.message)
        assertTrue("mldsa87-sec: and 48 more" in SecretKeyRefusal.MALFORMED.message)
        assertFalse("checksum" in SecretKeyRefusal.MALFORMED.message)
    }
}
