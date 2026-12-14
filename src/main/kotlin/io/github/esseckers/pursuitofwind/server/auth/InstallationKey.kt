package io.github.esseckers.pursuitofwind.server.auth

import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The key installation ids are kept under (ADR 0009): the database holds HMAC-SHA-256 with this key over the SHA-256
 * of an id. The key comes from the environment and is never in the database, so a copy of the database alone cannot
 * be searched for the id of a phone, however few ids there are to try.
 *
 * It is the same for the life of the data: under another key no installation is recognised. So every row is kept
 * with the [fingerprint] of its key, and a server does not start on rows that have another (`Sessions.adoptKey`).
 */
internal class InstallationKey private constructor(
    bytes: ByteArray,
) {
    private val key = SecretKeySpec(bytes, ALGORITHM)

    /** What the database keeps of [installationId]. A UUID is written one way, so its letter case does not matter. */
    fun of(installationId: UUID): ByteArray = ofHash(Credentials.hash(installationId.toString()))

    /** The same value from the SHA-256 of an installation id, which is what the database kept before there was a key. */
    fun ofHash(sha256: ByteArray): ByteArray = mac(sha256)

    /**
     * Tells this key from any other and says nothing else about it. A SHA-256 is 32 bytes and [FINGERPRINT_OF] is
     * not, so no installation has this value.
     */
    fun fingerprint(): ByteArray = mac(FINGERPRINT_OF.toByteArray())

    /** Never the key: this may end up in a log. */
    override fun toString(): String = "InstallationKey(hidden)"

    // A Mac is not safe to share between threads, and making one costs nothing next to a query.
    private fun mac(message: ByteArray): ByteArray = Mac.getInstance(ALGORITHM).apply { init(key) }.doFinal(message)

    companion object {
        /** The environment variable the key comes from. */
        const val VARIABLE = "INSTALLATION_KEY"

        /** The fewest bytes a key may have: as many as the hash it keys. */
        const val MIN_BYTES = 32
        private const val ALGORITHM = "HmacSHA256"
        private const val FINGERPRINT_OF = "pursuitofwind installation key"

        /**
         * The key written as [text], Base64 of at least [MIN_BYTES] random bytes (`openssl rand -base64 32`). Spaces
         * and line breaks do not count: `openssl` breaks a long key into lines. Anything else stops the start with a
         * message that names the variable and never repeats the value.
         */
        fun parse(text: String): InstallationKey {
            val bytes = base64OrNull(text.filterNot(Char::isWhitespace)) ?: invalid("is not Base64")
            if (bytes.size < MIN_BYTES) invalid("is ${bytes.size} bytes long")
            return InstallationKey(bytes)
        }

        // The decoder's message quotes a piece of what it was given, so it goes no further than this.
        @Suppress("SwallowedException")
        private fun base64OrNull(text: String): ByteArray? =
            try {
                Base64.getDecoder().decode(text)
            } catch (e: IllegalArgumentException) {
                null
            }

        private fun invalid(why: String): Nothing =
            throw IllegalArgumentException(
                "The environment variable $VARIABLE must be at least $MIN_BYTES random bytes in Base64 " +
                    "(openssl rand -base64 $MIN_BYTES), and what it holds $why",
            )
    }
}
