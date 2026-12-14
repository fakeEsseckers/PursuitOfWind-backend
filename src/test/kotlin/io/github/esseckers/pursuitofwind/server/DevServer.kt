package io.github.esseckers.pursuitofwind.server

import io.github.esseckers.pursuitofwind.server.auth.InstallationKey
import io.github.esseckers.pursuitofwind.server.db.DatabaseConfig
import io.github.esseckers.pursuitofwind.server.testing.TestPostgres
import java.security.SecureRandom
import java.util.Base64

/**
 * The server for a developer's machine (`./gradlew runDev`). It brings its own PostgreSQL, started from the binaries
 * the tests use, so nothing has to be installed; the database is new at every start and gone at the end, and a
 * `DATABASE_URL` in the environment is not used. A database that lives for one run needs no key kept for it either: the
 * key for its installations is made anew at every start, and an `INSTALLATION_KEY` in the environment is not used.
 * Everything else is the real server, configured from the environment like it (`PORT`).
 */
fun main() {
    val key = Base64.getEncoder().encodeToString(ByteArray(InstallationKey.MIN_BYTES).also(SecureRandom()::nextBytes))
    val own = mapOf(DatabaseConfig.VARIABLE to TestPostgres.startEmbedded(), InstallationKey.VARIABLE to key)
    server(ServerConfig.from(System.getenv() + own)).start(wait = true)
}
