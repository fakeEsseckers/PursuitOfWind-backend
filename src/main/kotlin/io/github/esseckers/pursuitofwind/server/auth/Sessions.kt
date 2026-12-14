package io.github.esseckers.pursuitofwind.server.auth

import io.github.esseckers.pursuitofwind.contract.AuthTokensDto
import io.github.esseckers.pursuitofwind.contract.PlatformDto
import io.github.esseckers.pursuitofwind.server.db.Database
import org.jdbi.v3.core.Handle
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import kotlin.time.toJavaInstant

/**
 * Who a call is made as: anonymous sign-in by installation id, token pairs, and the check of an access token.
 *
 * - An installation id is one user, for good: signing in again is the same user with new tokens, and the tokens
 *   handed out before keep working until they expire or are used.
 * - An installation id is kept under the server's [InstallationKey], never as itself and never as its bare hash
 *   (ADR 0009), and each row says which key that is. [adoptKey] checks the rows against this server's key, and puts
 *   under it what a build from before the key left, before the first sign-in.
 * - An access token works for an hour. A refresh token works once: exchanging it removes it in the same transaction
 *   that issues the next pair, so two calls with one token cannot both succeed.
 * - A refresh token nobody used for [REFRESH_TOKEN_LIFETIME] stops working. The app then signs in again with its
 *   installation id, as the contract tells it to after any failed refresh.
 * - The tables stay small without a job of their own: whenever anyone gets tokens, that user keeps only their
 *   newest [KEPT_PER_USER] of each kind, and a batch of tokens that have expired, whoever's, is removed.
 */
internal class Sessions(
    private val database: Database,
    private val clock: Clock,
    private val key: InstallationKey,
) {
    /** Which key this server's rows are under, as each of them says. */
    private val keyedUnder = key.fingerprint()

    /**
     * Makes the database's installations the ones kept under this server's key; the start does it before a request
     * is taken.
     *
     * - Installations under another key stop the start. Signing in there would recognise nobody, and every rider
     *   would become a new, empty user.
     * - Installations still kept as their bare SHA-256, by a build from before the key, go under this key. A row holds
     *   one form or the other, so none is ever put under a key twice.
     * - One start does this at a time. Of two servers that start together with different keys, one stops.
     */
    suspend fun adoptKey() {
        database.transaction { handle ->
            // One start at a time, and no sign-in meanwhile: what is found here is still so when this ends.
            handle.execute("lock table users in share row exclusive mode")
            val underAnotherKey =
                handle
                    .createQuery("select count(*) from users where keyed_under <> :under")
                    .bind("under", keyedUnder)
                    .mapTo(Long::class.java)
                    .one()
            check(underAnotherKey == 0L) {
                "The environment variable ${InstallationKey.VARIABLE} is not the key this database's installations are kept under"
            }
            putUnderKey(handle)
        }
    }

    /** Tokens for the user of [installationId], who is created if this is the installation's first sign-in. */
    suspend fun signIn(
        installationId: UUID,
        platform: PlatformDto,
    ): SignedIn {
        val now = now()
        val installation = key.of(installationId)
        return database.transaction { handle ->
            // Two first sign-ins of one installation at once: the second insert waits for the first, then does nothing.
            val created =
                handle
                    .createQuery(
                        """
                        insert into users (id, installation_keyed, keyed_under, platform, created_at)
                        values (:id, :installation, :under, :platform, :now)
                        on conflict (installation_keyed) do nothing
                        returning id
                        """,
                    ).bind("id", Credentials.newId("usr"))
                    .bind("installation", installation)
                    .bind("under", keyedUnder)
                    .bind("platform", platform.name)
                    .bind("now", now.toJavaInstant())
                    .mapTo(String::class.java)
                    .findOne()
                    .orElse(null)
            val userId =
                created ?: handle
                    .createQuery("select id from users where installation_keyed = :installation")
                    .bind("installation", installation)
                    .mapTo(String::class.java)
                    .one()
            SignedIn(issue(handle, userId, now), newUser = created != null)
        }
    }

    /** The next pair for the owner of [refreshToken], which stops working; null if it is not a token that works. */
    suspend fun refresh(refreshToken: String): AuthTokensDto? {
        val now = now()
        return database.transaction { handle ->
            handle
                .createQuery("delete from refresh_tokens where token_hash = :token and expires_at > :now returning user_id")
                .bind("token", Credentials.hash(refreshToken))
                .bind("now", now.toJavaInstant())
                .mapTo(String::class.java)
                .findOne()
                .orElse(null)
                ?.let { userId -> issue(handle, userId, now) }
        }
    }

    /** The id of the user [accessToken] was issued to, while it has not expired. */
    suspend fun userOf(accessToken: String): String? {
        val now = now()
        return database.read { handle ->
            handle
                .createQuery("select user_id from access_tokens where token_hash = :token and expires_at > :now")
                .bind("token", Credentials.hash(accessToken))
                .bind("now", now.toJavaInstant())
                .mapTo(String::class.java)
                .findOne()
                .orElse(null)
        }
    }

    /** The time as the API and the database both keep it: to the millisecond. */
    private fun now(): Instant = Instant.fromEpochMilliseconds(clock.now().toEpochMilliseconds())

    /** Every installation still kept as its bare SHA-256 goes under the key, and the bare SHA-256 goes. */
    private fun putUnderKey(handle: Handle) {
        val bare =
            handle
                .createQuery("select id, installation_sha256 from users where installation_keyed is null")
                .map { row, _ -> row.getString("id") to row.getBytes("installation_sha256") }
                .list()
        if (bare.isEmpty()) return
        val update =
            handle.prepareBatch(
                """
                update users set installation_keyed = :installation, keyed_under = :under, installation_sha256 = null
                where id = :id and installation_keyed is null
                """,
            )
        bare.forEach { (id, sha256) ->
            update
                .bind("id", id)
                .bind("installation", key.ofHash(sha256))
                .bind("under", keyedUnder)
                .add()
        }
        update.execute()
    }

    private fun issue(
        handle: Handle,
        userId: String,
        now: Instant,
    ): AuthTokensDto {
        val tokens =
            AuthTokensDto(
                userId = userId,
                accessToken = Credentials.newToken("at"),
                refreshToken = Credentials.newToken("rt"),
                accessTokenExpiresAt = now + ACCESS_TOKEN_LIFETIME,
            )

        fun insert(
            table: String,
            token: String,
            expiresAt: Instant,
        ) {
            handle
                .createUpdate("insert into $table (token_hash, user_id, issued_at, expires_at) values (:token, :user, :issued, :expires)")
                .bind("token", Credentials.hash(token))
                .bind("user", userId)
                .bind("issued", now.toJavaInstant())
                .bind("expires", expiresAt.toJavaInstant())
                .execute()
        }
        insert("access_tokens", tokens.accessToken, tokens.accessTokenExpiresAt)
        insert("refresh_tokens", tokens.refreshToken, now + REFRESH_TOKEN_LIFETIME)
        for (table in listOf("access_tokens", "refresh_tokens")) {
            keepNewest(handle, table, userId)
            removeExpired(handle, table, now)
        }
        return tokens
    }

    /** An app holds one pair at a time; a client that signs in over and over must not fill the table. */
    private fun keepNewest(
        handle: Handle,
        table: String,
        userId: String,
    ) {
        handle
            .createUpdate(
                """
                delete from $table
                where user_id = :user
                  and id not in (select id from $table where user_id = :user order by id desc limit :kept)
                """,
            ).bind("user", userId)
            .bind("kept", KEPT_PER_USER)
            .execute()
    }

    /** Rows locked by someone else's removal are skipped, so two of these never wait for each other. */
    private fun removeExpired(
        handle: Handle,
        table: String,
        now: Instant,
    ) {
        handle
            .createUpdate(
                """
                delete from $table
                where token_hash in (
                    select token_hash from $table where expires_at <= :now limit :batch for update skip locked
                )
                """,
            ).bind("now", now.toJavaInstant())
            .bind("batch", EXPIRED_REMOVED_AT_ONCE)
            .execute()
    }

    companion object {
        val ACCESS_TOKEN_LIFETIME = 1.hours
        val REFRESH_TOKEN_LIFETIME = 90.days
        const val KEPT_PER_USER = 5
        private const val EXPIRED_REMOVED_AT_ONCE = 100
    }
}

/** The outcome of a sign-in: the tokens, and whether the installation was seen for the first time. */
internal data class SignedIn(
    val tokens: AuthTokensDto,
    val newUser: Boolean,
)
