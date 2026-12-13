package io.github.esseckers.pursuitofwind.server.testing

import io.github.esseckers.pursuitofwind.contract.ContractJson
import io.github.esseckers.pursuitofwind.contract.ProblemDto
import io.github.esseckers.pursuitofwind.server.api.Api
import io.github.esseckers.pursuitofwind.server.auth.InstallationKey
import io.github.esseckers.pursuitofwind.server.auth.Sessions
import io.github.esseckers.pursuitofwind.server.db.Database
import io.github.esseckers.pursuitofwind.server.db.DatabaseConfig
import io.github.esseckers.pursuitofwind.server.forecast.Forecasts
import io.github.esseckers.pursuitofwind.server.forecast.OpenMeteo
import io.github.esseckers.pursuitofwind.server.module
import io.ktor.client.HttpClient
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.application.Application
import io.ktor.server.testing.testApplication
import kotlinx.serialization.DeserializationStrategy
import java.security.MessageDigest
import java.util.Base64
import java.util.HexFormat
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * The whole server under test: real HTTP handling in memory, on a real database of its own with this build's schema.
 *
 * @property client calls the server as the app would.
 * @property database where the server's database is, for the tests that are about the database itself.
 * @property clock the server's time; it stands still until a test moves it.
 * @property weather the source of forecasts the server asks, which forecasts what a test tells it to.
 */
internal class TestServer(
    val client: HttpClient,
    val database: DatabaseConfig,
    val clock: TestClock,
    val weather: FakeOpenMeteo,
)

/**
 * How a key for installations is written for a test: [InstallationKey.MIN_BYTES] bytes that count up from [first].
 * Nothing secret, and another [first] is another key.
 */
internal fun testKeyText(first: Int = 0): String =
    Base64.getEncoder().encodeToString(ByteArray(InstallationKey.MIN_BYTES) { (first + it).toByte() })

/** The key the server of [serverTest] keeps installations under. */
internal fun testKey(): InstallationKey = InstallationKey.parse(testKeyText())

/** The SHA-256 of [text] in hex: what a build from before the key kept of an installation id. */
internal fun sha256Hex(text: String): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray()))

/**
 * What the database is to keep of [installationId] under the key that [testKeyText] writes from [first], in hex.
 * Worked out here from the definition (HMAC-SHA-256 with the key over the SHA-256 of the id), not by the server's code.
 */
internal fun keyedHex(
    installationId: String,
    first: Int = 0,
): String = hmacHex(first, MessageDigest.getInstance("SHA-256").digest(installationId.toByteArray()))

/** How a row says it is under the key that [testKeyText] writes from [first], in hex: the key's fingerprint (ADR 0009). */
internal fun fingerprintHex(first: Int = 0): String = hmacHex(first, "pursuitofwind installation key".toByteArray())

/** A row of [installations] for [installationId] kept under the key that [testKeyText] writes from [first]. */
internal fun keptUnderTestKey(
    installationId: String,
    first: Int = 0,
): String = "${keyedHex(installationId, first)} under ${fingerprintHex(first)}"

/**
 * What [database] keeps of each installation, in the order of the users' ids: the value under a key and which key
 * that is, both in hex, or `bare` for a row still kept as its SHA-256. A row is in one form or the other, which the
 * table checks.
 */
internal fun installations(database: DatabaseConfig): List<String> {
    val kept = "coalesce(encode(installation_keyed, 'hex') || ' under ' || encode(keyed_under, 'hex'), 'bare')"
    return TestPostgres.strings(database, "select $kept from ${Database.SCHEMA}.users order by id")
}

private fun hmacHex(
    first: Int,
    message: ByteArray,
): String {
    val key = SecretKeySpec(Base64.getDecoder().decode(testKeyText(first)), "HmacSHA256")
    return HexFormat.of().formatHex(Mac.getInstance("HmacSHA256").apply { init(key) }.doFinal(message))
}

/** A clock that shows what a test sets it to. It starts on a Thursday morning in July 2026. */
internal class TestClock(
    var now: Instant = Instant.parse("2026-07-16T06:00:00Z"),
) : Clock {
    override fun now(): Instant = now
}

/**
 * Runs [test] against the whole server. [extra] adds what a test needs beside the server's own routes, and is given
 * what the server's handlers share.
 */
internal fun serverTest(
    extra: Application.(Api) -> Unit = {},
    test: suspend TestServer.() -> Unit,
) = testApplication {
    val clock = TestClock()
    TestPostgres.withDatabase { config ->
        Database(config).use { database ->
            database.migrate()
            val sessions = Sessions(database, clock, testKey())
            sessions.adoptKey()
            val weather = FakeOpenMeteo(clock)
            application {
                val api = Api(database, clock, Forecasts(database, OpenMeteo(weather.client), server = this), sessions)
                module(api)
                extra(api)
            }
            TestServer(client, config, clock, weather).test()
        }
    }
}

/** The problem a failed call answered with; fails unless it came as `application/problem+json`. */
internal suspend fun HttpResponse.problem(): ProblemDto {
    assertEquals(ContentType.parse(ProblemDto.MEDIA_TYPE), contentType()?.withoutParameters())
    return ContractJson.decodeFromString(ProblemDto.serializer(), bodyAsText())
}

/** The body of a successful call as the contract's type; fails unless it came as JSON. */
internal suspend fun <T> HttpResponse.json(type: DeserializationStrategy<T>): T {
    assertEquals(ContentType.Application.Json, contentType()?.withoutParameters())
    return ContractJson.decodeFromString(type, bodyAsText())
}
