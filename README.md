# Pursuit Of Wind — backend

The server of [Pursuit Of Wind](https://github.com/fakeEsseckers/PursuitOfWind-KMP-client), a kitesurf session decision app: is it worth driving to the spot today, and who from the crew is driving with free seats.

It implements the API the app already speaks. The contract (`api/openapi.yaml`), its Kotlin types and the decision engine are written in the client repository and arrive here as versioned artifacts, so the server answers with the bytes the app expects and reaches the verdicts the app shows ([ADR 0001](docs/adr/0001-server-stack-and-shared-artifacts.md)).

> Kite sizing and verdicts are decision support, not safety advice. Check the conditions on the spot and decide for yourself.

## Status

The whole API of the contract, on its database: the process connects to PostgreSQL, brings the schema to its version, signs installations in (`POST /v1/auth/anonymous`, `POST /v1/auth/refresh`), keeps the rider's profile (`GET` and `PUT /v1/me/profile`), the catalog of spots and each rider's own list of them (`/v1/spots`, `/v1/me/spots`), gives each spot's hourly forecast per weather model (`GET /v1/spots/{spotId}/forecast`), keeps crews that riders create and join by invite code, with their members and their feed of events (`/v1/crews`, `/v1/me/crews`), and the rides crew members offer each other, with their seats (`/v1/crews/{crewId}/rides`, `/v1/rides/{rideId}`), takes the push token of a rider's device (`PUT /v1/me/push-token`), and answers every path the contract does not have with its problem body. Every operation of the contract is served; what is next is in the [roadmap](#roadmap).

## Weather data

Forecasts come from [Open-Meteo](https://open-meteo.com/) ([ADR 0007](docs/adr/0007-forecasts-from-open-meteo-kept-per-place.md)): the wind of the ECMWF, ICON and GFS models, and precipitation, temperature and sun times. Weather data by Open-Meteo.com, licensed under [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/).

The server uses the free tier, which is for non-commercial use and allows under 10,000 calls a day. A forecast is fetched when somebody asks for it, at most once an hour for a place (about a kilometre across), and every spot there shares it. While Open-Meteo does not answer, the app gets the last forecast the server has.

## Run it

You need JDK 21 and access to the two artifacts of the client repository. GitHub Packages asks for a token even to read a public package (CI uses the workflow's own), so on your machine pick one:

- **A token.** Create a personal access token (classic) with only the `read:packages` scope and put it in a file named `local.properties` in this folder. Git ignores that file, and no other project on the machine reads it:

  ```properties
  gpr.user=<your GitHub login>
  gpr.key=<the token>
  ```

  The build deliberately does not take the token from `~/.gradle/gradle.properties`: every Gradle build on the machine reads that file, and its values override a project's own.

- **A clone of the client.** Publish the artifacts to your local Maven repository from the client's release tag, then put `pursuitofwind.localArtifacts=true` into `local.properties` in this folder (or add `-Ppursuitofwind.localArtifacts=true` to a single command):

  ```bash
  ./gradlew :shared:windengine:publishToMavenLocal :shared:contract:publishToMavenLocal -Ppursuitofwind.version=0.1.0
  ```

Then start the server. `runDev` brings its own PostgreSQL, started from binaries that come with the build, so nothing has to be installed; its database is new at every start:

```bash
./gradlew runDev
```

```bash
curl http://localhost:8080/health
```

The Android emulator reaches a server on the same machine at `http://10.0.2.2:8080`; the client's README says how to point a debug build at it.

## Commands

```text
./scripts/check.sh        # what CI runs: ktlint, detekt, tests, the distribution
./gradlew test            # tests only
./gradlew ktlintFormat    # auto-fix formatting
./gradlew runDev          # start the server on its own embedded PostgreSQL, on PORT (8080)
./gradlew run             # start the server on the database in DATABASE_URL, under the key in INSTALLATION_KEY
./gradlew installDist     # the distribution the image packages: build/install/server
```

## Tests

Tests run on a real PostgreSQL ([ADR 0002](docs/adr/0002-postgresql-sql-migrations-and-tests-on-a-real-database.md)). They start one from binaries that come with the test dependencies, so a machine needs nothing installed, and give every test a new empty database. PostgreSQL refuses to run as root; on such a machine point the tests at a server of your own (PostgreSQL 13 or newer), whose user may create databases:

```bash
TEST_DATABASE_URL=postgresql://user:password@localhost:5432/postgres ./gradlew test
```

## Configuration

Everything a deployment decides comes from environment variables. A value that is present and wrong stops the start with a message that names the variable.

| Variable | Meaning | Default |
| --- | --- | --- |
| `PORT` | the port to listen on | `8080` |
| `DATABASE_URL` | the PostgreSQL to use, as hosts hand it out: `postgresql://user:password@host:5432/name` | required |
| `INSTALLATION_KEY` | the key installation ids are kept under: at least 32 random bytes in Base64 | required |

The server connects at start and applies the migrations in `src/main/resources/db/migration` to a schema of its own, `pursuitofwind`; a database that is not there, or a migration that fails, ends the process before it takes a request. A database that is only late is waited for, up to 30 seconds. The URL must be a direct connection to PostgreSQL, not a transaction-mode pooler.

### The key for installations

The app signs in with an id of its installation, which is its only credential. The database keeps that id under a key it does not hold: HMAC-SHA-256 with `INSTALLATION_KEY` over the id's SHA-256 ([ADR 0009](docs/adr/0009-installation-ids-under-a-key.md)). A copy of the database without the key cannot be searched for anybody's id.

Make the key once, before the first deployment, and keep a copy where the host cannot lose it. Use what `openssl` prints, nothing typed by hand:

```bash
openssl rand -base64 32
```

- The key belongs to the data for good. Every user's row says which key it is under, and a server with another key does not start on it: the start stops and names the variable. There is no changing the key yet: under another key nobody would be recognised, and every rider would start as a new, empty user. A database nobody has signed in to yet takes whatever key the server starts with, so the key is not changed there either.
- Data that moves to another database takes its key along. Restore it into a database no server is running on, and start the server after.
- A database from a build before the key is put under the key at the first start of a build that has it. Its riders stay who they were.
- That start cannot be undone by going back to the older build: from the migration on, the older build fails its sign-ins rather than making new users. If a deployment of the new build fails after the migration, the older build keeps answering every call but sign-in until a fixed build is deployed.
- A backup taken before the key still holds what the key is there to hide. Delete it once the build with the key runs.
- `./gradlew runDev` makes a key of its own at every start, as its database lives for one run.

`GET /health` answers `503` while the database does not answer. Use it as a readiness check (whether to route requests here), not as a liveness check that restarts the server: a restart does not bring a database back.

## Image

The image packages the distribution Gradle has built, so no token enters an image layer:

```bash
./gradlew installDist
```

```bash
docker build --tag pursuitofwind-backend .
```

```bash
docker run --rm --publish 8080:8080 --env DATABASE_URL=postgresql://user:password@host:5432/name --env INSTALLATION_KEY pursuitofwind-backend
```

`--env INSTALLATION_KEY` without a value hands over the variable of that name from the shell, so the key is not written into the command.

The image gives the JVM up to 75% of the container's memory for its heap (`JAVA_OPTS` in the `Dockerfile`); a host can set its own `JAVA_OPTS`.

## Staging

Every push to `main` that passes CI is deployed to a staging on Railway ([ADR 0003](docs/adr/0003-deploying-the-staging-from-ci.md)): the CI job uploads the `Dockerfile` and the tested distribution with the Railway CLI, and Railway builds and runs the image. Pull requests are never deployed.

It needs, once:

- on Railway, a project with a PostgreSQL and a service named `PursuitOfWind-backend` with no repository connected, and on that service the variable `DATABASE_URL` set to `${{Postgres.DATABASE_URL}}`;
- on that service, the variable `INSTALLATION_KEY`, made as above and sealed, with a copy kept outside Railway: a sealed value cannot be read back, and without the key nobody's account can be reached;
- in this repository, the secret `RAILWAY_TOKEN`: a project token of that Railway project.

Without the secret the job deploys nothing and says so.

## Layout

| Path | What is there |
| --- | --- |
| `src/main/kotlin/.../server` | the application: start, configuration, what every route shares |
| `src/main/kotlin/.../server/api` | the HTTP side of the contract: routes registered by the contract's operation, problem bodies |
| `src/main/kotlin/.../server/auth` | who a call is made as: sign-in, token pairs, the check of an access token |
| `src/main/kotlin/.../server/profile` | the rider's profile: its rules and its table |
| `src/main/kotlin/.../server/spot` | the catalog of spots and the spots a rider follows: rules and tables |
| `src/main/kotlin/.../server/crew` | crews, their members and the feed of what happened in a crew |
| `src/main/kotlin/.../server/ride` | the rides of a crew and who has a seat in them |
| `src/main/kotlin/.../server/device` | the push token of each rider's device |
| `src/main/kotlin/.../server/forecast` | the source of forecasts (Open-Meteo) and the forecast kept per place |
| `src/main/kotlin/.../server/db` | the connection pool and the migration runner |
| `src/main/resources/db/migration` | the schema, as SQL migrations applied in order |
| `src/test/kotlin` | tests through real HTTP handling in memory, on a real PostgreSQL |
| `gradle/libs.versions.toml` | versions, including the client release this server is built against |
| `docs/adr` | architecture decisions |

## Roadmap

- [x] Skeleton: Ktor, the client's artifacts, configuration, health, image, CI
- [x] PostgreSQL: connection pool, SQL migrations applied at start, tests on a real database
- [ ] Contract tests against the `openapi.yaml` of the pinned client release
- [x] Sign-in and tokens: anonymous by installation id, rotating refresh tokens, validation problems
- [x] Installation ids kept under a key the database does not hold
- [x] Profile, with `Idempotency-Key` for calls that change something
- [x] Spots: the catalog and a rider's own list
- [x] Real forecasts: Open-Meteo adapter, a forecast kept per place, the endpoint
- [x] Crews: creating one, joining by invite code, members, the event feed
- [x] Rides and seats: offering, cancelling, taking and giving back a seat, each told in the crew's feed
- [x] Push token intake: the token is kept, nothing is sent to it yet
- [x] Staging: every merge to `main` deployed to Railway
- [ ] Contract tests against the staging, debug builds of the app on it
- [ ] Production environment; server-side window evaluation and push notifications
