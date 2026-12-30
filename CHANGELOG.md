# Changelog

## Unreleased

- **Breaking.** `delete` answers with the records it removed. It sends `RETURN BEFORE` where it used to leave SurrealDB's
  default, which answers with nothing. `returnMode(ReturnMode.None)` restores that, and avoids sending a large table back.
- **Breaking.** `requestTimeoutMillis` defaults to 0, no limit, where it was 30 seconds and cut long queries off. Connecting
  still gives up after 30 seconds, or after `requestTimeoutMillis` when it is set.
- **Breaking.** The Agent Memory client matches what the server sends. `ChunkPageJson`, `DocumentPageJson` and
  `KeywordPageJson` hold `page: PageMeta?` in place of `page`, `pageSize` and `total`, and `reprocess` takes the replacement
  file. Listing principals, scopes and keys failed and now works, `mimeType` and `pageSize` filter document lists, a triple's
  category reaches the server, and `Tier.ESCALATED`, `ResultKind.ACTION` and `ResultKind.TURN` are known.
  `Tier.FULL_CONTEXT` and `TierCountsJson.fullContext` are deprecated, since the server no longer sends them. A status such as
  409 or 415 is `AgentMemoryHttpException`, and an unexpected body is `AgentMemoryTransportException`.
- **Breaking.** A server outside SurrealDB 3.0.0 to below 5.0.0 is refused with `SurrealUnsupportedVersionException`, by every
  request and before it is sent. Over WebSocket it is a `ConnectionEvent.Error` on connect as well. A pre-release or nightly
  build counts as the release it leads to, and a server that refuses to name its version is let through. The driver asks for
  the version once per WebSocket and before the first HTTP request. `versionCheck = false` in `Surreal.Config` turns it off.
- `Session.pgsql` and `Session.mysql` run PostgreSQL and MySQL text on SurrealDB 4.0.0 or later, over both transports, and
  inside a `transaction`. Parameters are positional. The answer is a `SqlResult` with each statement's columns, command tag,
  rows or `SqlError`, and the transaction status. A failed statement does not throw until `rows()` or `orThrow()`, which throw
  `SurrealSqlException` with the SQLSTATE. If the connection drops after a SQL `BEGIN`, the next call throws, because the rest
  of the work would commit statement by statement.
- `queryTraced` answers one `TracedStatement` per statement, with the relations, references and links it walked, on SurrealDB
  4.0.0 or later.
- `transaction` and `beginTransaction` take `readOnly` and `isolation`, on SurrealDB 4.0.0 or later over WebSocket. An older
  server throws `SurrealFeatureNotSupportedException` before anything is sent, because 3.x ignores the options and would let a
  read-only transaction write. One that hides its version has the transaction cancelled. `IsolationLevel.Serializable` works on
  the in-memory store, and SurrealDB's own error comes back where the store does not offer it. `Feature` gains
  `TransactionOptions`.
- `Surreal.supports(feature)` answers for the transport and the server's version together, where `features` knows only the
  transport. A call the server is too old for throws `SurrealFeatureNotSupportedException` before it is sent. `Feature` gains
  `QueryStreaming`, which the driver does not implement yet, `SqlDialects` and `QueryTrace`. HTTP now lists `RefreshTokens`,
  since it already renewed tokens.
- `Surreal.health()` asks `GET /health` on either transport. It answers false when the server says it cannot serve, and throws
  when the server cannot be reached or denies the route.
- `Session.version()` no longer sends the session's token. SurrealDB answers a stale one with a 401 instead of its version.
- Over WebSocket each `Session` has its own session on the server. All of them used to share one, which the driver switched
  between requests while SurrealDB ran those requests concurrently, so a query could be answered as another session's user.
  `closeSession` ends the server session and fails its live queries.
- `Session.forkSession()` opens a session with the same token, namespace, database and variables, on either transport. A token
  renewal reaches every session that holds the same refresh token, since SurrealDB takes one only once.
- `Surreal.sessions()` answers with the ids of the sessions the server holds for this connection, over WebSocket, and
  `Session.id` is new to match them with.
- Every session is restored as soon as a dropped WebSocket is open again. One without live queries used to wait for its next
  request.
- A session that signs out while its token is being renewed stays signed out. The renewal could sign its server session back in.
- `closeSession` no longer leaves a session on the server when it runs while that session is making its first request.
- Session variables stay in the driver and travel with each query, over WebSocket as over HTTP. `let` and `unset` send
  nothing, so a reserved name such as `auth` now fails at the next query. A live query keeps the variables it started with.
- A live query fails with `SurrealLiveQueryException` when its session signs out, resets or signs in as another user.
  SurrealDB ends it then without a notification, and the collector used to wait forever.
- Tokens are renewed with the `refresh` RPC. The driver sent the refresh token to `signin`, which SurrealDB refuses, and hid
  the failure, so a session expired. A renewal that fails is now a `ConnectionEvent.Error`.
- `Credentials.BearerAccess` signs in with a key from `ACCESS … GRANT`, on root, a namespace or a database. It took
  `Credentials.Raw` before. A method on a database needs SurrealDB 4.x, because 3.x refuses the token it has just issued.
- `signin`, `signup`, `authenticate`, `invalidate` and `reset` no longer send the session's token, so an expired one can be
  replaced. Over HTTP a 401 or 403 is a `SurrealAuthenticationException`, and `autoAuthenticate` reacts to it.
- A request whose connection dropped is sent again only after its session has its token, namespace and database back. It
  could run before them, as nobody.
- The first request no longer hangs now and then on the JVM. Two threads could each wait for the other to finish loading a
  random number generator, one in the driver and one in Ktor. Request ids are now uuids.
- `Session.liveEvents` also takes a `BoundQuery`, so a `LIVE SELECT` with its own projection can carry bindings.
- `Feature.SurrealML` is deprecated. SurrealDB 4.0 removed it, and the driver never implemented it.
- `Surreal.close()` closes its WebSocket. The driver cancelled its own teardown before it ran, so the socket often stayed
  open and on the JVM kept a Ktor selector thread on `Dispatchers.IO`, which has 64. After that many closed clients, each
  new connection waited seconds. A client closed while still connecting, and a socket dropped because the driver could not
  read a frame, left theirs open the same way.
- `Instant`, `Uuid` and the new `Geometry`, `FileRef` and `Range` are written as the SurrealDB type they are in `set { }`,
  `where { }`, function arguments and `surqlTemplate`, and are read by `Row` and `decodeAs`. `Geometry` has a class for each
  of the seven kinds and travels as GeoJSON. `FileRef(bucket, key)` names a file in a bucket and `Range(start, end)` holds
  any value as a bound; JSON has no form for either, so `content`, `merge` and `patch` throw for one where SurrealDB would
  store its text. `surqlTemplate { bind(…) }` used to refuse an `Instant`, and `where { }` a `Uuid`. `Duration` and
  `Decimal` are still unsupported.
- A link compared with a record in `where { }` uses an index on SurrealDB 3.x. The driver named a text key with a
  `<string>` cast and a uuid key with `<uuid>`, and 3.2.4 reads the whole table when a condition holds a cast. Both are now
  function calls, `type::string($k)` and `type::uuid($k)`.
- A record id whose array or object key holds a datetime names the same record after it is read. SurrealDB answers
  `event:[d'2026-01-02T00:00:00Z']`, and `RecordId.parse` kept the `d` and the quotes as part of the text.
- A live query started right after connecting is started once. The pass that restarts live queries after a reconnect also
  runs on the first connection, and when it ran late it found the new query and started it a second time, which left a
  duplicate on the server and could deliver a notification twice. The driver now lists what to restart before it reports
  the connection ready.
- `importSurql` reads the rejected statements SurrealDB 4.x answers with HTTP 422 the way it reads the ones 3.x answers with
  200, so the first is thrown typed by its kind with all of them in `data`. It used to surface as a
  `SurrealTransportException` holding the raw body. CI runs the suite against 3.2.4 and 4.1.5.
- `use(Namespace)`, `use(Database)` and `useDefaults()` on a session, beside `use(Namespace, Database)`. SurrealDB reads a
  JSON `null` in the `use` RPC as "clear this half", and JSON has no way to say "leave it alone", so the driver sends both
  halves from what the session holds: `use(Namespace)` selects the namespace and clears the database, `use(Database)` keeps
  the namespace and throws before sending when there is none, because the server clears the namespace before it refuses
  `[null, db]`. `useDefaults()` selects the pair the session's token was issued for when nothing is selected yet, or the
  server's `DEFINE CONFIG DEFAULT` pair for a token without one, and leaves a chosen pair alone. `namespace()` and
  `database()` follow each call; over WebSocket a one-sided selection is re-sent after a reconnect, and the applied pair is
  forgotten after every `authenticate` so two sessions with the same pair and different tokens no longer share the first
  token's selection. `version()` answers the server's build string and `ping()` answers `true` or throws, where both
  answered `JsonElement`.
- `exportSurql()` and `importSurql(text)` on a session, over HTTP. The first answers the namespace and
  database as the SurrealQL `GET /export` writes; the second sends text to `POST /import`. SurrealDB runs
  an import only when its first statement is `OPTION IMPORT;`, which every export already carries, and
  answers with the statements it rejected while the rest still run; the driver throws the first of them,
  typed by its kind, with all of them in `data`. Over WebSocket both throw
  `SurrealFeatureNotSupportedException` before anything is sent. `Feature.ExportImport` is advertised by
  the HTTP engine only and `Feature.SurrealML` by neither, since nothing implements it. The quickstart
  imports its own `schema.surql`; the `surreal import` command the README gave fails on 3.2.4 because
  the file lacked `OPTION IMPORT;`.
- A record id carries a typed key. `RecordKey.Text`, `Integer`, `Uuid`, `Array` and `Object` are the
  five kinds SurrealDB has, `RecordId(table, key)` takes one, and `People[1]` names the integer record
  while `People["1"]` names the string one, as they are two records. `RecordId.parse` and every decoded
  `id` read each spelling the server prints (`user:1`, `user:u'…'`, `user:['a', 1]`, `user:{ a: 1 }`),
  and `toString` writes it back. A text key is now bound through `type::string`: SurrealDB reads a bound
  string that contains a colon as a whole record id and keeps only its key, so `RecordId("user", "a:b")`
  used to name `user:b` and `RecordId("user", "other:1")` the integer record `user:1`. `RecordId.id` is
  gone, read `key`; `RecordIdRange` bounds are keys. Inside an array or object key the server still
  coerces a uuid-shaped or `table:key`-shaped string element, which the driver mirrors when it prints
  the key, because JSON has no way to say otherwise.
- The Spectron client is now the Agent Memory client, following upstream #9: the artifact is
  `com.surrealdb:kotlin-memory`, the package is `com.surrealdb.kotlin.memory`, `Spectron` is
  `AgentMemory`, the exceptions are `AgentMemory*Exception`, and each namespace class is named
  `<Area>Namespace`. The wire header stays `X-Spectron-On-Behalf-Of`, which is what the server reads.
- Over HTTP, a variable bound with `let` now reaches every later query. The server keeps no session
  between HTTP requests, so the `let` was accepted and forgotten; the engine now sends the session's
  variables beside each query's own bindings, and a binding wins over a variable of the same name.
- `signin` and `signup` answer with `AuthTokens` rather than the raw response, reading the bare-JWT
  and the `access` / `token` / `jwt` object shapes the server uses. Null where the access method
  issues no token; a refusal is still an error.
- `EdgeTable` declares the `in` and `out` a relation table carries, so a filter on either end reads
  the same whichever edge it is written against.
- `relate(...).content { }` names the edge's fields through the relation's own declaration, as the
  other write builders already did.
- `containsIgnoringCase` folds case on both sides and reads an absent field as empty, which is what
  a search box wants and what `matches` and `matchesFullText` each do not do.
- `SurqlTemplate.record` writes a record id inside a raw fragment with both halves bound.
- `RecordId.walk(direction, edge, table)` takes the direction as a value, for a walk decided at
  runtime.
- `select` and `count` take a graph traversal as their target, and `where { }` compares against one,
  so reading across an edge no longer means leaving the builder. A traversal names its destination
  table, which is what keeps an edge pointing elsewhere out of the answer, and it starts at a record
  rather than a table, because SurrealDB answers a walk from a whole table with nothing at all.
- A traversal projected beside the record arrives under a declared field, `aliasedAs`, so the row
  reads it back through the same declaration that asked for it. Its type has to agree with the
  traversal's, which makes an unindexed walk assigned to a single-record field a compile error.
- `orderBy` sorts a select, with `COLLATE` and `NUMERIC` where the comparison is not the default one.
  A key that the projection left out is refused where the query is written, because SurrealDB sorts
  only what it selected and refuses the statement outright.
- `count` answers how many records a target holds, under the same conditions a select takes, and
  answers zero for a target that matched nothing.
- An array field is assignable as a set with `include` and `exclude`, so a value added twice is held
  once. SurrealQL's `+=` appends whatever it is handed.
- `matchesFullText` writes SurrealDB's `@@`, which reads the `FULLTEXT` index defined on the field.
  `matches` is `string::matches`, a regular expression over every record, and reaching for it on an
  indexed field is a table scan that looks like a search.
- A datetime assigned in a `set { }` block now renders as `type::datetime(...)`, the same spelling a
  condition already compared one through. Bound as a value it reached the server as text, which a
  `datetime` field refuses.
- A condition comparing against a collection of records now writes each of them out rather than
  refusing to bind the collection as JSON.
- Core and query packages now include their module prefix while retaining the existing `api` and `runtime` hierarchy.
- Conditions now accept fields from the table declaration instead of a serializable record type, so
  field validity is checked where the query is written.
- `and` and `or` no longer mix without `all`, `any`, or another explicit group, which prevents Kotlin
  call precedence from changing the intended SurrealQL condition.
- `relate` rejects `RecordIdRange` endpoints because SurrealDB does not parse ranges in a relation
  position.
- Patch builders now take `ReturnMode`, matching the other write builders and replacing implicit
  response-shape assumptions.
- `live` now takes a `Table` and a `LiveMode`, so identifiers and notification payload shape are
  explicit.
- The build now requires AGP 9, Kotlin 2.4.10, stable Kotest 6.2.4, and JDK 25 to keep supported tool
  versions aligned.
- Ktor was upgraded to 3.5.2, which removes compatibility with Ktor 2 consumers.
- A record selected through a declared table is now represented by `TableRecord<S>`, preserving the
  schema required by typed field builders.
- `only()` is now an explicit query modifier instead of being inferred from the target, because table
  and record result shapes do not consistently imply SurrealQL `ONLY`.
- Tables are now declared once as `object Users : Table("user")`; separate wire record declarations
  were removed to prevent schema drift.
- The SurQL DSL marker now prevents outer table fields from resolving inside `raw`, making raw query
  boundaries visible at the call site.
- Query builders now name the decoded type only at `decodeAs<T>()` and return lists by default, so a
  target no longer guesses the response cardinality.
- Results are read through `Row` and the fields declared on a `Table`, replacing duplicate DTO-based
  field access.
- Nested object fields now use `Nested` declarations, so a path is named once at any depth.
- Whole nested-object projection now uses the `Nested` declaration itself, keeping projection paths
  consistent with row reads.
- Literal `surql` overloads were consolidated around `BoundQuery`, removing duplicate raw-query
  construction paths.
- Typed merge blocks now fold nested field paths into the object payload SurrealDB expects.
- Typed patch blocks now build JSON Patch operations from declared fields, preventing unchecked path
  strings in the primary API.
- Authentication now uses the sealed `Credentials` hierarchy, so the credential type selects a root,
  namespace, database, or record access level instead of an error-prone set of keys.
- Dynamic raw SurrealQL now uses `surqlTemplate { bind(value) }`, making caller-provided values bound
  by construction.
- `Field.path` now exposes a checked `FieldPath` throughout rendering, so an invalid path cannot reach
  a final SurrealQL splice as an unchecked string.
- `Field` is final because callers could not construct a valid external subclass through its internal
  constructor.
- Target values can no longer be passed through the public JSON encoder because JSON cannot preserve
  their SurrealQL target type.
- Identifier escaping now uses one renderer for record ids, relation tables, and projection aliases,
  including identifiers that require backticks.
- `SurqlBuilder`, public literal `surql` overloads, and named binding were removed; `surqlTemplate` is
  the value-safe raw query entry point and `BoundQuery` covers programmatic composition.
- `Session.auth()` was renamed to `whoami()` to name the information it returns rather than the action
  used to obtain it.
- `Surreal.supports(feature)` was removed because `feature in client.features` provides the same
  capability without a duplicate method.
