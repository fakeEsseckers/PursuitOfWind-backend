package io.github.esseckers.pursuitofwind.server

import io.github.esseckers.pursuitofwind.contract.ApiRoute
import io.github.esseckers.pursuitofwind.contract.AuthTokensDto
import io.github.esseckers.pursuitofwind.contract.ProblemCode
import io.github.esseckers.pursuitofwind.contract.RiderProfileDto
import io.github.esseckers.pursuitofwind.server.auth.InstallationKey
import io.github.esseckers.pursuitofwind.server.auth.Sessions
import io.github.esseckers.pursuitofwind.server.db.Database
import io.github.esseckers.pursuitofwind.server.testing.TestPostgres
import io.github.esseckers.pursuitofwind.server.testing.TestServer
import io.github.esseckers.pursuitofwind.server.testing.fingerprintHex
import io.github.esseckers.pursuitofwind.server.testing.installations
import io.github.esseckers.pursuitofwind.server.testing.json
import io.github.esseckers.pursuitofwind.server.testing.keptUnderTestKey
import io.github.esseckers.pursuitofwind.server.testing.keyedHex
import io.github.esseckers.pursuitofwind.server.testing.problem
import io.github.esseckers.pursuitofwind.server.testing.serverTest
import io.github.esseckers.pursuitofwind.server.testing.sha256Hex
import io.github.esseckers.pursuitofwind.server.testing.testKey
import io.github.esseckers.pursuitofwind.server.testing.testKeyText
import io.github.esseckers.pursuitofwind.server.testing.together
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.sql.SQLException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Anonymous sign-in, token pairs and the check of an access token, through HTTP on a real database. */
class AuthTest {
    private val phone = "0b6c7a52-3f1e-4c8d-9a7b-5e2f1d0c4b3a"
    private val tablet = "9d3e1f60-7a2b-4c5d-8e9f-0a1b2c3d4e5f"

    /** What stands in the way of a start, for [together]: the table every start takes for itself. */
    private val theUsers = "lock table ${Database.SCHEMA}.users in access exclusive mode"

    private suspend fun TestServer.post(
        operation: ApiRoute,
        body: String,
    ): HttpResponse =
        client.post(operation.path) {
            contentType(ContentType.Application.Json)
            setBody(body)
        }

    /** Puts users in the database as a build from before the key left them: the bare SHA-256 of each installation id. */
    private fun TestServer.leftBare(vararg users: Pair<String, String>) {
        val rows = users.joinToString { (id, installationId) -> "('$id', decode('${sha256Hex(installationId)}', 'hex'), 'ANDROID', now())" }
        TestPostgres.execute(database, "insert into ${Database.SCHEMA}.users (id, installation_sha256, platform, created_at) values $rows")
    }

    private suspend fun TestServer.signIn(
        installationId: String = phone,
        platform: String = "ANDROID",
    ): HttpResponse = post(ApiRoute.SIGN_IN_ANONYMOUSLY, """{"installationId":"$installationId","platform":"$platform"}""")

    private suspend fun TestServer.refresh(refreshToken: String): HttpResponse =
        post(ApiRoute.REFRESH_TOKENS, """{"refreshToken":"$refreshToken"}""")

    private suspend fun TestServer.tokens(installationId: String = phone): AuthTokensDto =
        signIn(installationId).json(AuthTokensDto.serializer())

    private suspend fun TestServer.whoAmIWith(authorization: String): HttpResponse =
        client.get(ApiRoute.GET_PROFILE.path) { header(HttpHeaders.Authorization, authorization) }

    private suspend fun TestServer.whoAmI(accessToken: String?): HttpResponse =
        client.get(ApiRoute.GET_PROFILE.path) { if (accessToken != null) bearerAuth(accessToken) }

    /** Saves a profile under [name] with [accessToken], so that a later call can be told whose it was made as. */
    private suspend fun TestServer.callMe(
        accessToken: String,
        name: String,
    ) {
        val saved =
            client.put(ApiRoute.PUT_PROFILE.path) {
                bearerAuth(accessToken)
                setBody(
                    """{"displayName":"$name","weightKg":80,"level":"BEGINNER","quiverM2":[],"minSessionMinutes":60,""" +
                        """"maxDriveMinutes":60,"windUnit":"KNOTS"}""",
                )
            }
        assertEquals(HttpStatusCode.OK, saved.status)
    }

    /** The name of the profile the call with [accessToken] is made as. */
    private suspend fun TestServer.nameOf(accessToken: String): String = whoAmI(accessToken).json(RiderProfileDto.serializer()).displayName

    /** The call got past the check of its token: this user has no profile yet, which only a signed-in user is told. */
    private suspend fun HttpResponse.assertSignedIn() {
        assertEquals(HttpStatusCode.NotFound, status)
        assertEquals("Profile not found", problem().title)
    }

    private suspend fun HttpResponse.assertUnauthorized(challenge: String) {
        assertEquals(HttpStatusCode.Unauthorized, status)
        assertEquals(ProblemCode.UNAUTHORIZED, problem().code)
        assertEquals(challenge, headers[HttpHeaders.WWWAuthenticate])
    }

    private suspend fun HttpResponse.assertInvalid() {
        assertEquals(HttpStatusCode.UnprocessableEntity, status, bodyAsText())
        assertEquals(ProblemCode.VALIDATION_FAILED, problem().code)
    }

    @Test
    fun `the first sign-in of an installation makes a user and hands out tokens for an hour`() =
        serverTest {
            val response = signIn()

            assertEquals(HttpStatusCode.Created, response.status)
            val tokens = response.json(AuthTokensDto.serializer())
            assertTrue(tokens.userId.startsWith("usr_"), tokens.userId)
            assertTrue(tokens.accessToken.startsWith("at_") && tokens.refreshToken.startsWith("rt_"))
            assertEquals(clock.now + 1.hours, tokens.accessTokenExpiresAt)
        }

    @Test
    fun `signing in again is the same user with new tokens, and the earlier tokens keep working`() =
        serverTest {
            val first = tokens()
            val again = signIn()

            assertEquals(HttpStatusCode.OK, again.status)
            val second = again.json(AuthTokensDto.serializer())
            assertEquals(first.userId, second.userId)
            assertNotEquals(first.accessToken, second.accessToken)
            assertNotEquals(first.refreshToken, second.refreshToken)
            callMe(first.accessToken, "Alex")
            assertEquals("Alex", nameOf(second.accessToken))
            assertEquals("Alex", nameOf(first.accessToken))
            assertEquals(HttpStatusCode.OK, refresh(first.refreshToken).status)
        }

    @Test
    fun `an installation id is one user however it is written, and another installation is another user`() =
        serverTest {
            val lower = tokens(phone)
            val upper = tokens(phone.uppercase())
            val other = signIn(tablet, platform = "IOS")

            assertEquals(lower.userId, upper.userId)
            assertEquals(HttpStatusCode.Created, other.status)
            assertNotEquals(lower.userId, other.json(AuthTokensDto.serializer()).userId)
        }

    @Test
    fun `two first sign-ins of one installation at the same moment make one user`() =
        serverTest {
            val responses = coroutineScope { List(8) { async { signIn() } }.awaitAll() }

            assertEquals(1, responses.count { it.status == HttpStatusCode.Created }, responses.map { it.status }.toString())
            assertEquals(7, responses.count { it.status == HttpStatusCode.OK })
            assertEquals(1, responses.map { it.json(AuthTokensDto.serializer()).userId }.toSet().size)
        }

    @Test
    fun `a sign-in the contract does not allow is a validation problem`() =
        serverTest {
            signIn(installationId = "not-a-uuid").assertInvalid()
            signIn(installationId = "1-2-3-4-5").assertInvalid()
            signIn(platform = "WINDOWS").assertInvalid()
            post(ApiRoute.SIGN_IN_ANONYMOUSLY, """{"installationId":"$phone"}""").assertInvalid()
            post(ApiRoute.SIGN_IN_ANONYMOUSLY, "{").assertInvalid()
        }

    @Test
    fun `a refresh token is exchanged once for the next pair of the same user`() =
        serverTest {
            val first = tokens()
            clock.now += 30.minutes

            val response = refresh(first.refreshToken)

            assertEquals(HttpStatusCode.OK, response.status)
            val next = response.json(AuthTokensDto.serializer())
            assertEquals(first.userId, next.userId)
            assertEquals(clock.now + 1.hours, next.accessTokenExpiresAt)
            whoAmI(next.accessToken).assertSignedIn()
            refresh(first.refreshToken).assertUnauthorized("""Bearer error="invalid_token"""")
            assertEquals(HttpStatusCode.OK, refresh(next.refreshToken).status)
        }

    @Test
    fun `one refresh token used twice at the same moment works once`() =
        serverTest {
            val first = tokens()

            val responses = coroutineScope { List(8) { async { refresh(first.refreshToken) } }.awaitAll() }

            assertEquals(1, responses.count { it.status == HttpStatusCode.OK }, responses.map { it.status }.toString())
            assertEquals(7, responses.count { it.status == HttpStatusCode.Unauthorized })
        }

    @Test
    fun `a refresh token nobody issued, or left unused for too long, is refused`() =
        serverTest {
            val first = tokens()

            refresh("rt_nobody-issued-this").assertUnauthorized("""Bearer error="invalid_token"""")
            refresh(first.accessToken).assertUnauthorized("""Bearer error="invalid_token"""")
            post(ApiRoute.REFRESH_TOKENS, """{"refreshToken":""}""").assertInvalid()
            post(ApiRoute.REFRESH_TOKENS, "{}").assertInvalid()

            clock.now += 90.days
            refresh(first.refreshToken).assertUnauthorized("""Bearer error="invalid_token"""")
            assertEquals(HttpStatusCode.OK, signIn().status)
        }

    @Test
    fun `a refresh token still works a second before its ninety days are over`() =
        serverTest {
            val first = tokens()

            clock.now += 90.days - 1.seconds

            assertEquals(HttpStatusCode.OK, refresh(first.refreshToken).status)
        }

    @Test
    fun `tokens are handed out whatever the call says it accepts`() =
        serverTest {
            val signedIn =
                client.post(ApiRoute.SIGN_IN_ANONYMOUSLY.path) {
                    contentType(ContentType.Application.Json)
                    header(HttpHeaders.Accept, "text/html")
                    setBody("""{"installationId":"$phone","platform":"ANDROID"}""")
                }
            assertEquals(HttpStatusCode.Created, signedIn.status)
            val first = signedIn.json(AuthTokensDto.serializer())

            val refreshed =
                client.post(ApiRoute.REFRESH_TOKENS.path) {
                    contentType(ContentType.Application.Json)
                    header(HttpHeaders.Accept, "text/html")
                    setBody("""{"refreshToken":"${first.refreshToken}"}""")
                }

            assertEquals(HttpStatusCode.OK, refreshed.status)
            assertEquals(first.userId, refreshed.json(AuthTokensDto.serializer()).userId)
        }

    @Test
    fun `a call is made as the user its token was issued to, however the header is written, and as nobody without one`() =
        serverTest {
            val alex = tokens(phone)
            val dana = tokens(tablet)

            callMe(alex.accessToken, "Alex")
            callMe(dana.accessToken, "Dana")

            assertEquals("Alex", nameOf(alex.accessToken))
            assertEquals("Dana", nameOf(dana.accessToken))
            assertEquals("Alex", whoAmIWith("bearer ${alex.accessToken}").json(RiderProfileDto.serializer()).displayName)
            assertEquals("Alex", whoAmIWith("Bearer   ${alex.accessToken} ").json(RiderProfileDto.serializer()).displayName)

            val invalidToken = """Bearer error="invalid_token""""
            whoAmI(accessToken = null).assertUnauthorized("Bearer")
            whoAmIWith("Basic YTpi").assertUnauthorized("Bearer")
            whoAmIWith("Bearer ").assertUnauthorized(invalidToken)
            whoAmIWith("Bearer ${alex.accessToken} x").assertUnauthorized(invalidToken)
            whoAmI("at_nobody-issued-this").assertUnauthorized("""Bearer error="invalid_token"""")
            whoAmI(alex.refreshToken).assertUnauthorized("""Bearer error="invalid_token"""")
        }

    @Test
    fun `an access token works for an hour and not a second longer`() =
        serverTest {
            val alex = tokens()

            clock.now += 1.hours - 1.seconds
            whoAmI(alex.accessToken).assertSignedIn()

            clock.now += 1.seconds
            whoAmI(alex.accessToken).assertUnauthorized("""Bearer error="invalid_token"""")
            assertEquals(HttpStatusCode.OK, refresh(alex.refreshToken).status)
        }

    @Test
    fun `the database holds the installation id under the key, hashes of the tokens, and none of them as it was given`() =
        serverTest {
            val alex = tokens()
            val schema = Database.SCHEMA

            assertEquals(listOf(keptUnderTestKey(phone)), installations(database))
            val bare = "select count(*) from $schema.users where installation_sha256 is not null"
            assertEquals(listOf("0"), TestPostgres.strings(database, bare))
            assertEquals(
                listOf(sha256Hex(alex.accessToken)),
                TestPostgres.strings(database, "select encode(token_hash, 'hex') from $schema.access_tokens"),
            )
            assertEquals(
                listOf(sha256Hex(alex.refreshToken)),
                TestPostgres.strings(database, "select encode(token_hash, 'hex') from $schema.refresh_tokens"),
            )
        }

    @Test
    fun `installations kept before the key go under it once, however many servers start together, and stay the same users`() =
        serverTest {
            leftBare("usr_phone" to phone, "usr_tablet" to tablet)

            Database(database).use { direct ->
                val starting = Sessions(direct, clock, testKey())
                together(theUsers, List(2) { suspend { starting.adoptKey() } })
                starting.adoptKey()
            }

            assertEquals(listOf(keptUnderTestKey(phone), keptUnderTestKey(tablet)), installations(database))
            val phoneAgain = signIn(phone)
            assertEquals(HttpStatusCode.OK, phoneAgain.status)
            assertEquals("usr_phone", phoneAgain.json(AuthTokensDto.serializer()).userId)
            assertEquals("usr_tablet", tokens(tablet).userId)
        }

    @Test
    fun `of two servers that start together with different keys one stops, and every installation is under the other's key`() =
        serverTest {
            leftBare("usr_phone" to phone, "usr_tablet" to tablet)
            val keys = listOf(0, 100)

            val started =
                Database(database).use { direct ->
                    val starts = keys.map { first -> Sessions(direct, clock, InstallationKey.parse(testKeyText(first))) }
                    together(theUsers, starts.map { starting -> suspend { runCatching { starting.adoptKey() } } })
                }

            val stopped = started.mapNotNull { it.exceptionOrNull() }.single()
            assertTrue(stopped is IllegalStateException && "INSTALLATION_KEY" in stopped.message.orEmpty(), stopped.toString())
            val under = keys[started.indexOfFirst { it.isSuccess }]
            assertEquals(listOf(keptUnderTestKey(phone, under), keptUnderTestKey(tablet, under)), installations(database))
        }

    @Test
    fun `a user is kept in one form, bare or under a key that the row names, and never in between`() =
        serverTest {
            val columns = "id, installation_sha256, installation_keyed, keyed_under, platform, created_at"
            val users = "insert into ${Database.SCHEMA}.users ($columns)"
            val bare = "decode('${sha256Hex(phone)}', 'hex')"
            val keyed = "decode('${keyedHex(phone)}', 'hex')"
            val under = "decode('${fingerprintHex()}', 'hex')"

            val refused =
                listOf("$bare, $keyed, $under", "null, null, null", "null, $keyed, null", "$bare, null, $under").map { installation ->
                    assertFailsWith<SQLException>(installation) {
                        TestPostgres.execute(database, "$users values ('usr_new', $installation, 'IOS', now())")
                    }.sqlState
                }

            assertEquals(List(refused.size) { CHECK_VIOLATION }, refused)
            assertEquals(emptyList(), installations(database))
        }

    @Test
    fun `tokens that have expired are removed when anyone gets new ones`() =
        serverTest {
            tokens(phone)
            clock.now += 91.days

            val dana = tokens(tablet)

            assertEquals(
                listOf(sha256Hex(dana.accessToken)),
                TestPostgres.strings(database, "select encode(token_hash, 'hex') from ${Database.SCHEMA}.access_tokens"),
            )
            assertEquals(
                listOf(sha256Hex(dana.refreshToken)),
                TestPostgres.strings(database, "select encode(token_hash, 'hex') from ${Database.SCHEMA}.refresh_tokens"),
            )
        }

    @Test
    fun `a user keeps only the newest few pairs, so signing in over and over fills nothing`() =
        serverTest {
            val pairs = List(Sessions.KEPT_PER_USER + 2) { tokens() }

            assertEquals(
                listOf(Sessions.KEPT_PER_USER.toString()),
                TestPostgres.strings(database, "select count(*) from ${Database.SCHEMA}.refresh_tokens"),
            )
            assertEquals(
                listOf(Sessions.KEPT_PER_USER.toString()),
                TestPostgres.strings(database, "select count(*) from ${Database.SCHEMA}.access_tokens"),
            )
            whoAmI(pairs.first().accessToken).assertUnauthorized("""Bearer error="invalid_token"""")
            refresh(pairs[1].refreshToken).assertUnauthorized("""Bearer error="invalid_token"""")
            whoAmI(pairs.last().accessToken).assertSignedIn()
            assertEquals(HttpStatusCode.OK, refresh(pairs[2].refreshToken).status)
        }

    private companion object {
        /** PostgreSQL's code for a row that a check of its table refuses. */
        const val CHECK_VIOLATION = "23514"
    }
}
