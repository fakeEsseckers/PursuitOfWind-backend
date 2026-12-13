-- An installation id is kept under a key the database does not hold (docs/adr/0009): HMAC-SHA-256 with the server's
-- INSTALLATION_KEY over the SHA-256 that was kept before. SQL cannot know the key, so this migration only makes room,
-- and the server puts the rows under its key at its first start with this schema.
--
-- Every row says for itself how it is kept: as the bare SHA-256 from before the key (installation_sha256), or under
-- a key (installation_keyed) together with which key that is (keyed_under: HMAC-SHA-256 with that key over a fixed
-- text, which tells a key from any other and says nothing else about it). A row can therefore go under a key once and
-- no more, and wherever the rows are copied or restored to, a server with another key can tell they are not its own.

-- The changes below need the table to themselves for a moment, and while they wait for it every call that reads a
-- user waits behind them. So the wait is kept short: if something holds the table for longer, this gives up, the
-- deployment fails and the build that was running carries on.
set local lock_timeout = '3s';

-- The old column gets a new name so that a build from before this migration, still running while the new one starts,
-- fails its sign-ins instead of answering them. It would look an installation up by its bare SHA-256, find nobody,
-- and hand the app a new, empty user.
alter table users rename column installation_id_hash to installation_sha256;
alter table users rename constraint users_installation_id_hash_key to users_installation_sha256_key;
alter table users alter column installation_sha256 drop not null;
alter table users add column installation_keyed bytea unique;
alter table users add column keyed_under bytea;
alter table users add constraint users_installation_in_one_form check (
    (installation_sha256 is not null and installation_keyed is null and keyed_under is null)
    or (installation_sha256 is null and installation_keyed is not null and keyed_under is not null)
);
