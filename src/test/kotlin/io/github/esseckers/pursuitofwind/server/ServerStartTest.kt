package io.github.esseckers.pursuitofwind.server

import io.github.esseckers.pursuitofwind.contract.ApiRoute
import io.github.esseckers.pursuitofwind.contract.AuthTokensDto
import io.github.esseckers.pursuitofwind.contract.ContractJson
import io.github.esseckers.pursuitofwind.server.auth.InstallationKey
import io.github.esseckers.pursuitofwind.server.db.Database
import io.github.esseckers.pursuitofwind.server.db.DatabaseConfig
import io.github.esseckers.pursuitofwind.server.testing.TestPostgres
import io.github.esseckers.pursuitofwind.server.testing.fingerprintHex
import io.github.esseckers.pursuitofwind.server.testing.installations
import io.github.esseckers.pursuitofwind.server.testing.keptUnderTestKey
import io.github.esseckers.pursuitofwind.server.testing.keyedHex
import io.github.esseckers.pursuitofwind.server.testing.sha256Hex
import io.github.esseckers.pursuitofwind.server.testing.testKey
import io.github.esseckers.pursuitofwind.server.testing.testKeyText
import io.ktor.server.engine.EmbeddedServer
import kotlinx.coroutines.test.runTest
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.FlywayException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.SQLException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The server as the process starts it: a real port, a real database. */
class ServerStartTest {
    private val phone = "0b6c7a52-3f1e-4c8d-9a7b-5e2f1d0c4b3a"

    private fun config(
        database: DatabaseConfig,
        key: InstallationKey = testKey(),
    ) = ServerConfig(port = 0, database = database, installationKey = key)

    /** Starts the server of [config], lets [calls] call it at its address, and stops it. */
    private suspend fun <T> running(
        config: ServerConfig,
        calls: (address: String) -> T,
    ): T {
        val server = server(config).start(wait = false)
        try {
            return calls("http://localhost:${server.port()}")
        } finally {
            server.stop(gracePeriodMillis = 0, timeoutMillis = 1_000)
        }
    }

    private suspend fun EmbeddedServer<*, *>.port(): Int = engine.resolvedConnectors().first().port

    /** Signs [installationId] in at [address]: the status, and the user the tokens are for. */
    private fun signIn(
        address: String,
        installationId: String,
    ): Pair<Int, String> {
        val request =
            HttpRequest
                .newBuilder(URI(address + ApiRoute.SIGN_IN_ANONYMOUSLY.path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("""{"installationId":"$installationId","platform":"ANDROID"}"""))
                .build()
        val response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
        return response.statusCode() to ContractJson.decodeFromString(AuthTokensDto.serializer(), response.body()).userId
    }

    /** Brings [database] to the schema of [version], as a build of that time did. */
    private fun migrateTo(
        database: DatabaseConfig,
        version: String,
    ) {
        Flyway
            .configure()
            .dataSource(database.jdbcUrl, database.user, database.password)
            .schemas(Database.SCHEMA)
            .locations("classpath:db/migration")
            .target(version)
            .load()
            .migrate()
    }

    @Test
    fun `the server brings a new database to its schema, answers, and lets go of the database when it stops`() =
        runTest {
            TestPostgres.withDatabase { database ->
                running(config(database)) { address ->
                    val request = HttpRequest.newBuilder(URI("$address/health")).build()
                    val response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())

                    assertEquals(200, response.statusCode())
                    assertTrue(TestPostgres.strings(database, "select count(*) from ${Database.SCHEMA}.users").single() == "0")
                }

                assertEquals(0, TestPostgres.connections(database))
            }
        }

    @Test
    fun `a schema the migrations cannot build on stops the start and leaves no connection behind`() =
        runTest {
            TestPostgres.withDatabase { database ->
                TestPostgres.execute(database, "create schema ${Database.SCHEMA}; create table ${Database.SCHEMA}.users (id int)")

                assertFailsWith<FlywayException> { server(config(database)) }

                assertEquals(0, TestPostgres.connections(database))
            }
        }

    @Test
    fun `a database as a build from before the key left it lets its rider in as the same user, and holds the id under the key`() =
        runTest {
            TestPostgres.withDatabase { database ->
                // The schema that build ran on, and a rider it signed in: the bare SHA-256 of the installation id.
                migrateTo(database, LAST_SCHEMA_WITHOUT_KEY)
                TestPostgres.execute(database, signInBeforeTheKey("usr_before", phone))

                val signedIn = running(config(database)) { address -> signIn(address, phone) }

                assertEquals(200 to "usr_before", signedIn)
                assertEquals(listOf(keptUnderTestKey(phone)), installations(database))
                // And at the next start, which has nothing left to put under the key.
                assertEquals(200 to "usr_before", running(config(database)) { address -> signIn(address, phone) })
                assertEquals(listOf(keptUnderTestKey(phone)), installations(database))
            }
        }

    @Test
    fun `the migration to the key gives up while something holds the users, and the build before it carries on`() =
        runTest {
            TestPostgres.withDatabase { database ->
                migrateTo(database, LAST_SCHEMA_WITHOUT_KEY)

                TestPostgres.holding(database, "lock table ${Database.SCHEMA}.users in access share mode").use {
                    assertFailsWith<FlywayException> { migrateTo(database, FIRST_SCHEMA_WITH_KEY) }
                }

                // Nothing of the migration stayed: that build's sign-in still finds its column.
                TestPostgres.execute(database, signInBeforeTheKey("usr_before", phone))
                assertEquals(listOf("1"), TestPostgres.strings(database, "select count(*) from ${Database.SCHEMA}.users"))
            }
        }

    @Test
    fun `a build from before the key, still running on the new schema, fails its sign-ins and makes no user`() =
        runTest {
            TestPostgres.withDatabase { database ->
                running(config(database)) { address -> signIn(address, phone) }

                // That build would look the phone up by its bare SHA-256, find nobody, and make a new, empty user.
                val failure = assertFailsWith<SQLException> { TestPostgres.execute(database, signInBeforeTheKey("usr_again", phone)) }

                assertEquals(UNDEFINED_COLUMN, failure.sqlState)
                assertEquals(listOf(keptUnderTestKey(phone)), installations(database))
            }
        }

    @Test
    fun `a database kept under another key stops the start, names the variable and stays as it was`() =
        runTest {
            TestPostgres.withDatabase { database ->
                val (created, user) = running(config(database)) { address -> signIn(address, phone) }
                assertEquals(201, created)

                val another = InstallationKey.parse(testKeyText(first = 100))
                val failure = assertFailsWith<IllegalStateException> { server(config(database, another)) }

                val message = failure.message.orEmpty()
                assertTrue("INSTALLATION_KEY" in message, message)
                // Neither key, nor what tells one from the other, is repeated in what may end up in a log.
                listOf(testKeyText(), testKeyText(first = 100), fingerprintHex(), fingerprintHex(first = 100)).forEach { kept ->
                    assertFalse(kept in message, message)
                }
                assertEquals(0, TestPostgres.connections(database))
                assertEquals(listOf(keptUnderTestKey(phone)), installations(database))
                // The key it was kept under still opens it, for the same rider.
                assertEquals(200 to user, running(config(database)) { address -> signIn(address, phone) })
            }
        }

    @Test
    fun `installations brought into a database that another key started on stop the start, and open under their own key`() =
        runTest {
            TestPostgres.withDatabase { database ->
                // A server with another key starts on the new, empty database; then the riders are restored into it.
                val another = InstallationKey.parse(testKeyText(first = 100))
                running(config(database, another)) { }
                TestPostgres.execute(
                    database,
                    """
                    insert into ${Database.SCHEMA}.users (id, installation_keyed, keyed_under, platform, created_at)
                    values ('usr_restored', decode('${keyedHex(phone)}', 'hex'), decode('${fingerprintHex()}', 'hex'), 'ANDROID', now())
                    """,
                )

                val failure = assertFailsWith<IllegalStateException> { server(config(database, another)) }

                assertTrue("INSTALLATION_KEY" in failure.message.orEmpty(), failure.message)
                assertEquals(0, TestPostgres.connections(database))
                assertEquals(listOf(keptUnderTestKey(phone)), installations(database))
                assertEquals(200 to "usr_restored", running(config(database)) { address -> signIn(address, phone) })
            }
        }

    @Test
    fun `whatever else stops the start leaves no connection behind`() =
        runTest {
            TestPostgres.withDatabase { database ->
                running(config(database)) { address -> signIn(address, phone) }
                TestPostgres.execute(database, "alter table ${Database.SCHEMA}.users rename column keyed_under to renamed")

                assertFails { server(config(database)) }

                assertEquals(0, TestPostgres.connections(database))
            }
        }

    private companion object {
        /** The last version of the schema that kept the bare SHA-256 of an installation id. */
        const val LAST_SCHEMA_WITHOUT_KEY = "8"
        const val FIRST_SCHEMA_WITH_KEY = "9"

        /** PostgreSQL's code for a statement that names a column the table does not have. */
        const val UNDEFINED_COLUMN = "42703"

        /** The statement a build from before the key signs [installationId] in with, making [userId] if it is new. */
        fun signInBeforeTheKey(
            userId: String,
            installationId: String,
        ) = """
            insert into ${Database.SCHEMA}.users (id, installation_id_hash, platform, created_at)
            values ('$userId', decode('${sha256Hex(installationId)}', 'hex'), 'ANDROID', now())
            on conflict (installation_id_hash) do nothing
            """
    }
}
