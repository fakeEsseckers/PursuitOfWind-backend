package io.github.esseckers.pursuitofwind.server

import io.github.esseckers.pursuitofwind.server.auth.InstallationKey
import io.github.esseckers.pursuitofwind.server.db.DatabaseConfig
import io.github.esseckers.pursuitofwind.server.testing.testKey
import io.github.esseckers.pursuitofwind.server.testing.testKeyText
import java.util.Base64
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ServerConfigTest {
    private val database = "DATABASE_URL" to "postgresql://rider:secret@db.internal:5432/wind"
    private val key = "INSTALLATION_KEY" to testKeyText()
    private val installation = UUID.fromString("0b6c7a52-3f1e-4c8d-9a7b-5e2f1d0c4b3a")

    @Test
    fun `without a port the server listens on 8080`() {
        assertEquals(8080, ServerConfig.from(mapOf(database, key)).port)
    }

    @Test
    fun `the port, the database and the key for installations come from the environment`() {
        val config = ServerConfig.from(mapOf("PORT" to "9090", database, key))

        assertEquals(9090, config.port)
        assertEquals(DatabaseConfig("db.internal", 5432, "wind", "rider", "secret"), config.database)
        assertContentEquals(testKey().of(installation), config.installationKey.of(installation))
    }

    @Test
    fun `a port that is no port stops the start and names the variable`() {
        listOf("http", "", "0", "70000", "-1").forEach { value ->
            val failure = assertFailsWith<IllegalArgumentException>(value) { ServerConfig.from(mapOf("PORT" to value, database, key)) }

            assertTrue("PORT" in failure.message.orEmpty(), failure.message)
        }
    }

    @Test
    fun `without a key for installations the start stops and names the variable`() {
        val failure = assertFailsWith<IllegalArgumentException> { ServerConfig.from(mapOf(database)) }

        assertTrue("INSTALLATION_KEY" in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun `a key that is not Base64, or is too short to be one, stops the start, names the variable and is not repeated`() {
        val short = Base64.getEncoder().encodeToString(ByteArray(InstallationKey.MIN_BYTES - 1) { 7 })
        listOf("", "not base64 at all !", "0b6c7a52-3f1e-4c8d-9a7b-5e2f1d0c4b3a", short).forEach { value ->
            val failure =
                assertFailsWith<IllegalArgumentException>(value) { ServerConfig.from(mapOf(database, "INSTALLATION_KEY" to value)) }

            assertTrue("INSTALLATION_KEY" in failure.message.orEmpty(), failure.message)
            assertFalse(value.isNotEmpty() && value in failure.message.orEmpty(), failure.message)
        }
    }

    @Test
    fun `a longer key and one written with spaces and line breaks are taken, and the configuration never shows the key`() {
        val long = Base64.getEncoder().encodeToString(ByteArray(2 * InstallationKey.MIN_BYTES) { it.toByte() })

        ServerConfig.from(mapOf(database, "INSTALLATION_KEY" to long))
        // As `openssl rand -base64` writes a long key: in lines.
        val inLines = testKeyText().chunked(16).joinToString("\n")
        val config = ServerConfig.from(mapOf(database, "INSTALLATION_KEY" to "  $inLines\n"))

        assertContentEquals(testKey().of(installation), config.installationKey.of(installation))
        assertFalse(testKeyText() in config.toString(), config.toString())
    }

    @Test
    fun `without a database the start stops and names the variable`() {
        val failure = assertFailsWith<IllegalArgumentException> { ServerConfig.from(emptyMap()) }

        assertTrue("DATABASE_URL" in failure.message.orEmpty(), failure.message)
    }
}
