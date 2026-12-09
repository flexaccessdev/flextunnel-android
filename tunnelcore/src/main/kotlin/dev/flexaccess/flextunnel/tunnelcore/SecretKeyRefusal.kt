package dev.flexaccess.flextunnel.tunnelcore

/**
 * Why the core refused a secret key ("mldsa87-sec:…"). A secret key ends in a
 * checksum, so the core tells one that was mistyped from something that is
 * not a secret key at all; [message] says what to do about each, and repeats
 * nothing of the key.
 */
enum class SecretKeyRefusal(val message: String) {
    /** It has a secret key's shape and its checksum does not match. */
    MISTYPED("The secret key's checksum does not match: check it for a mistyped character."),

    /** It is not a secret key: another prefix, characters or length. */
    MALFORMED("Not a valid secret key (expected mldsa87-sec: and 48 more characters)."),
    ;

    companion object {
        /**
         * Which refusal the core's own message is. That message is only read
         * for this (it names the checksum the way the core's tests hold it
         * to: flexaccess-keys' `decode_checked`), never shown.
         */
        fun of(coreMessage: String?): SecretKeyRefusal =
            if (coreMessage != null && "checksum does not match" in coreMessage) MISTYPED else MALFORMED
    }
}
