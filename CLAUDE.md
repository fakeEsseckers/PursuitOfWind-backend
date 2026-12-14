# Pursuit Of Wind — backend

The server of the Pursuit Of Wind kitesurf decision app: a Ktor application (Kotlin, JVM 21) that implements the API contract of the client repository, `fakeEsseckers/PursuitOfWind-KMP-client`. The contract's Kotlin types and the decision engine come from that repository as Maven artifacts pinned to one of its releases (`pursuitofwind` in `gradle/libs.versions.toml`, [ADR 0001](docs/adr/0001-server-stack-and-shared-artifacts.md)).

This file is the short operating manual. What is built and what is next: the roadmap in `README.md`.

## Language

- Talk to the owner in **Russian**.
- Everything committed (code, comments, KDoc, docs, ADRs, commit messages, PR and issue text) is **English**.
- After each task, give the owner a 3–5 line Russian summary: what was done, how to check, what is left.

## Working with the owner

- A question from the owner is a question: explain, and say what could be done better. Act (edit, commit, push, open or close a pull request, change a setting) only when the owner says so directly.
- When something is unclear, or there is a doubt about what is wanted, ask, and wait for the answer before going on.

## Commands

```text
./scripts/check.sh        # what CI runs: ktlint, detekt, tests, the distribution
./gradlew test            # tests only
./gradlew ktlintFormat    # auto-fix formatting
./gradlew runDev          # start the server on its own embedded PostgreSQL, on PORT (8080)
./gradlew run             # start the server on the database in DATABASE_URL, under the key in INSTALLATION_KEY
./gradlew installDist     # the distribution the image packages: build/install/server
```

The client's artifacts are read from its GitHub Packages with a token: `gpr.user` and `gpr.key` in the git-ignored `local.properties` of this folder, `GITHUB_ACTOR` and `GITHUB_TOKEN` in CI. The token is never taken from `~/.gradle/gradle.properties`, which every Gradle build on the machine reads. Without a token, publish the artifacts to the local Maven repository from a clone of the client and set `pursuitofwind.localArtifacts=true` in `local.properties` (or pass it as `-P` to a command); `README.md` has the exact steps.

Expect one Gradle deprecation warning from the detekt 1.23.8 plugin, as in the client.

## Layout

One Gradle project, package `io.github.esseckers.pursuitofwind.server`:

| Path | What is there |
| --- | --- |
| `Main.kt`, `ServerConfig.kt` | the start, and the configuration read from environment variables |
| `Application.kt` | `Application.module()`: what every route shares, and the routes |
| `api/` | the HTTP side of the contract: `open` / `signedIn` / `changing` register a handler for an `ApiRoute`, `Api` is what handlers share, `Idempotency` keeps answers under `Idempotency-Key`, `body` reads a request and `respondJson` answers with a DTO, `ProblemException` and `respondProblem` answer failures, one `*Routes.kt` per tag of the contract |
| `auth/` | `Sessions` (sign-in, token pairs, who an access token belongs to; `adoptKey` puts a database under the server's key at start), `InstallationKey` (the key installation ids are kept under, from `INSTALLATION_KEY`) and `Credentials` (tokens, ids, hashes) |
| `profile/`, `spot/` | one package per slice of the contract, shaped the same way: `ProfileRules` / `SpotRules` (the contract's limits) and `Profiles` / `Spots` (the tables) |
| `crew/` | `Crews` (crews and members; a change in a crew holds the crew's row), `CrewFeed` (what happened in a crew, in the order it happened), `People` (a user as others see them) and `CrewRules` (the contract's limits, invite codes) |
| `ride/` | `Rides` (rides and who has a seat; a ride is read whole in one statement) and `RideRules` (the contract's rules for a ride's plan) |
| `device/` | `PushTokens` (where each rider's device is reached with a push; nothing is sent yet) |
| `forecast/` | `OpenMeteo` (the source, behind `ForecastSource`) and `Forecasts` (the forecast of a place, kept for an hour and shared by the spots there; what to do while the source fails) |
| `db/` | `Database` (connection pool, migration runner, `transaction { handle -> }` and `read { handle -> }` for queries) and `DatabaseConfig` (`DATABASE_URL`) |
| `src/main/resources/db/migration` | the schema: SQL migrations, applied in order at start |
| `src/test/kotlin` | tests through `testApplication` (`serverTest`), real HTTP handling in memory on a real PostgreSQL (`TestPostgres`) |

## Hard rules

1. Contract first, and the contract lives in the client repository. The server never answers with a route, field, status or problem code that `api/openapi.yaml` of the pinned client release does not have. A change to the API starts there: contract, DTOs, fake backend, a client release, then this server. A handler is registered for an `ApiRoute` (`open`, `signedIn`, `changing`), never for a path written by hand, and reads and writes the contract's DTOs. An operation that changes something is registered with `changing`: its handler runs in one transaction and returns an `Answer`, which is what makes `Idempotency-Key` work (ADR 0006). The limits of a request are the contract's `ApiLimits`, checked with `check422`. The ids in a path are checked against the contract's form by `signedIn` and `changing` before a handler runs, so nothing else from a path reaches SQL.
2. Verdicts, windows, kite sizes and the sectors of a spot come from the `windengine` artifact. No decision rule is written or adjusted here, and what the engine derives (a spot's sectors from the direction of its water) is not stored.
3. JSON is `ContractJson`. A handler reads the body with `body(type)` (or `Change.body`), which stops at 64 KB, and answers through `respondJson` or an `Answer`; never `call.receive` or `call.respond`, which depend on the call's headers. A line of text a person types is checked with `requireText`. Every failed call answers with a problem body (`respondProblem`) whose `code` is one of the contract's `ProblemCode`s, with the status and title the client's in-app fake backend uses for the same case; an unexpected failure tells the client nothing about the inside.
4. No secrets in the repository or the image. Tokens, passwords and addresses come from environment variables or CI secrets.
5. Configuration is read once at start through `ServerConfig`; a wrong value stops the start and names the variable. The time comes only from the `Clock` given to `module`, so a test can set it.
6. What the API does is tested through HTTP (`serverTest`), not around it, and on a real PostgreSQL (`TestPostgres`): no in-memory substitute, no mocked repository. A service the server calls is faked at the HTTP layer too (`FakeOpenMeteo`), so the server's own client and adapter run in every test. Configuration and the database wrapper have tests of their own.
7. Queries are SQL as written, run through `Database.transaction` or `Database.read` (JDBI); rows are mapped by hand (ADR 0004). The schema changes only through SQL migrations in `src/main/resources/db/migration`, in the server's own schema `pursuitofwind`. A migration that has reached `main` is never edited; a new one is added. A credential is never stored as itself: a token as its hash, an installation id under the server's key (`InstallationKey`, ADR 0009), and never as its bare hash. Each user's row names the key it is under, and the key stays with the data for good. A change in a crew or to one of its rides holds the crew first (`Crews.ofMember(held = true)`, `Crews.join`) and says what happened through `CrewFeed.add`, which is what keeps the feed in the order things happened (ADR 0008).
8. Verify library APIs and versions with official docs before using them. Versions live in `gradle/libs.versions.toml`; a library shared with the client (Ktor, kotlinx.serialization) keeps the client's version.
9. Kite sizing and verdicts are decision support, not safety advice.

## Conventions

- Inside a class or an object, what is not private (public or internal) comes first, what is private after it, and the companion object last. detekt's `ClassOrdering` already asks for properties and `init` blocks, then secondary constructors, then functions, then the companion object; the order by visibility holds within each of those groups, and nothing checks it but the author and the reviewer.
- No place name that is politically disputed or sensitive in code, tests, documentation, examples or commit messages. An example takes a place nobody argues about.

## Workflow

Every change goes through a branch and a pull request; the owner reviews and merges. A merge to `main` that passes CI is deployed to the staging on Railway by the same job (ADR 0003), so `main` is always what the staging runs. Use Conventional Commits. Write an ADR in `docs/adr` for a decision a reviewer would ask "why this way?" about.

- One commit for one item of work. A fix that comes out of a review goes into the commit it belongs to (`git commit --fixup <commit>`, then `GIT_SEQUENCE_EDITOR=: git rebase -i --autosquash origin/main`), not on top of the branch as a commit of its own. That rewrites the pull request's own branch, which is pushed with `git push --force-with-lease`; `main` is never force-pushed.
- Before a PR: `./scripts/check.sh`, and a review by an agent that did not write the change and only reads: the `code-reviewer` subagent, which the client repository defines, when the session has it.

## Environment notes

- Docker is not available in every development environment. What was not run locally is said so in the PR; CI builds and starts the image.
- Tests start their own PostgreSQL from bundled binaries. PostgreSQL refuses to run as root: in a container that runs as root, start a PostgreSQL server yourself and set `TEST_DATABASE_URL` (see `README.md`, Tests).
- Never claim something was verified when it was not.
