# 0009. Installation ids are kept under a key the database does not hold

- Status: Accepted
- Date: 2026-12-13

## Context

An app installation signs in with an id it sends on every sign-in, and that id is its only credential ([ADR 0005](0005-opaque-tokens-kept-as-hashes.md)). The server kept the SHA-256 of it, with no salt, on the grounds that the id is long and random.

That stopped being true on Android. Since the client's ADR 0017 the id is derived from the device's `ANDROID_ID`, so that a reinstall finds the same account. `ANDROID_ID` is 64 bits, and the derivation is public: the client repository is open. Someone holding a copy of the database could hash every candidate and compare it with every row at once, about 2^64 / N hashes for N users. With a thousand users that is roughly weeks of work for one graphics card, going by the published speeds of SHA-256 on such cards. What comes out is a permanent login: the id cannot be rotated.

Guessing through the API stays out of reach. The weakness is only in what a copy of the database gives away.

## Decision

- **The database keeps HMAC-SHA-256 of the id under a key from the environment**, `INSTALLATION_KEY`: at least 32 random bytes, written in Base64. The key is in no table, so a copy of the database alone cannot be searched for an id, however few ids there are to try.
- **What is keyed is the SHA-256 of the id**, the value the database held before: `HMAC(key, SHA-256(id))`. An existing row can therefore be put under the key without the id, which the server never kept, and every rider of a database from before the key stays the same user.
- **Every row says how it is kept.** `users` has the bare hash a build from before the key kept (`installation_sha256`), or the value under a key (`installation_keyed`) together with which key that is (`keyed_under`: a fingerprint of the key, HMAC under it over a fixed text). A check of the table allows one form or the other and nothing in between. Putting a row under the key moves it from the first form to the second, so no row can go under a key twice, and rows that are copied or restored somewhere carry with them which key they belong to.
- **The server checks the rows against its key at start**, before a request is taken, and puts under the key whatever rows are still bare, in one transaction that holds the table: one start at a time. After the first start with a key no row is bare.
- **A start with another key stops**, and its message names the variable: any row under a key that is not the server's does it. Without that check a changed or lost key would recognise nobody: every sign-in would make a new, empty user, and the app drops what it holds of the old one when that happens.
- **The key belongs to the data, for good.** Data that moves to another database takes its key along. There is no rotation yet (see below).
- **Tokens stay as they are**, plain SHA-256: an access or refresh token is 256 random bits, which nobody enumerates.
- **The migration renames the old column** (`installation_id_hash` to `installation_sha256`), although it could have kept its name. A build from before the key, still running while the new one starts, would look an installation up by its bare hash, find nobody and answer with a new user. With the name gone it fails those sign-ins instead, from the moment the migration is in; the app treats that as a server error and asks again later. Every other call of the older build keeps working, since only sign-in reads the column.
- **A missing or malformed key stops the start before the database is touched.** The configuration is read first, so a deployment without the variable changes nothing, and the build that was running keeps running. A well-formed key that is not the database's is found later, after that build's migrations have run and before any installation is touched.
- **The message about a bad key never repeats the value**, and the key's `toString` hides it.
- **The development server makes its own key at every start**: its database lives for one run. CI makes one for the image it starts.

## Alternatives considered

- **A slow hash (Argon2, scrypt) with no secret** — no key to keep or lose, and each candidate becomes thousands of times dearer. But the value has to be found by, so the salt would be one for everybody, the cost would be paid on every sign-in of a small container, and sign-in is the one call anybody may make without a token: an easy way to keep the server busy. A secret costs nothing per call and leaves nothing to grind.
- **HMAC over the id itself** — the textbook form. Existing rows could not be converted without the ids, so they would have to be re-keyed one by one as riders come back, with the bare hash of everybody else left in the table for as long as they stay away.
- **A table of one row with the key's fingerprint, and nothing about the key in `users`** — one place to compare a key with, and no column per row. But the fingerprint then describes the table it sits in, not the rows: riders restored into a database that a server with another key had started on would be served under that key, and recognised by nobody. It also makes states the server has to refuse (the row missing, or empty beside rows under a key) with no way out but editing the database by hand. Rows that name their key need no such table.
- **One column for both forms, with that table deciding whether the rows still have to be put under the key** — one column fewer again. Then a single row stands between the table and a second pass over it: lose that row, in a partial restore or by hand, and the next start puts under the key what already is under it, after which nobody is found and nothing brings them back.
- **Re-keying as a migration that is given the key** (a Flyway migration written in Kotlin) — one step, recorded in the schema's history. It would make the schema depend on a secret and on code, where every other change of it is SQL a reviewer can read, and the check for a changed key would still be needed at every start.
- **Leaving the old column under its old name, still filled, for a release**, so that an older build keeps signing people in while both run — it keeps the bare hashes in the database for that release, which is the thing being removed, and takes three deployments to finish. The cost avoided is failed sign-ins on a staging for as long as a deployment takes.
- **Encrypting the id instead of hashing it** — the server never needs the id back.
- **Changing what the app sends** (a random id again, or a second secret on the device) — a change to the contract and to how a reinstall finds its account, decided the other way in the client's ADR 0017.

## Consequences

- Positive: a copy of the database made once it is under the key gives nobody's installation id. The key has to be taken as well, from the host's settings.
- Positive: a key that was changed or mistyped shows at deploy time, as a start that stops, not as riders who lost their accounts.
- Positive: nothing changes for the app or the contract. A user's id and everything that refers to it do not depend on the key: the installation is one way of finding a user, and another way (an account a rider signs in to) can be added beside it.
- Negative: one more thing a deployment must be given, and it must be given before this build is deployed. Without it the new build does not start.
- Negative: the key is now as important as the database. Lose it, and no account can be reached: the server does not start under another key, and nothing but the key turns an installation id into the value in the table. The copy kept outside the host is the only way back.
- Negative: someone who takes both the database and the key is where they were before this decision.
- Negative: copies from before the key still hold the bare hashes: a backup taken earlier, and for a while the pages of the table itself, where PostgreSQL keeps a rewritten row until it is vacuumed. An earlier backup is deleted once this build runs.
- Negative: from the migration on, a build from before the key cannot sign anybody in. Normally that is the moment between the migration and the new build taking over. If the new build then fails to start, the older one keeps running with its sign-ins failing until a fixed build is deployed; calls with a token that still works are not affected. A release that turns out wrong is fixed by a newer one, not by going back. This is the one place where a migration does not keep the previous release working, which [ADR 0002](0002-postgresql-sql-migrations-and-tests-on-a-real-database.md) asks of migrations; here the previous release working is exactly the harm.
- Negative: the first start with a key rewrites every row of `users` in one transaction, and until it ends a call that writes something of a user's (new tokens, a spot) waits for it. Fine for thousands of rows; a much larger table would want it done in pieces. Every later start holds the table for one query.
- Negative: a database with no installation under a key takes the key of whichever server starts on it; there is nobody in it yet to lose. A key changed on such a database is not noticed. Whoever signs in at the build with the old key while the two overlap in a deployment is then under the old key: a new user at their next sign-in, and a row that stops the next start until it is removed by hand. Once a rider is under the key, a changed key stops the start instead. The key is chosen before the first deployment and left alone.
- Negative: `users` keeps a column that is empty from the first start on, and the check that goes with it. A later migration can take both away, once every database has started under its key.
- Not verified here: the image and the deployment. The tests start the server on a real PostgreSQL, including a database built with the schema and the data of a build from before the key; nothing was run in Docker or on Railway.
- Revisit when: the key has to be changed (a row already names its key, so a sign-in could look under the old key too and move the row to the new one, which needs both keys for a while); riders get accounts they sign in to, which is when to decide how long signing in by installation stays beside them; or `users` grows past what one transaction should rewrite.
