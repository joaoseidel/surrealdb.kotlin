# surrealdb.kotlin

A coroutine-first Kotlin Multiplatform driver for SurrealDB 3.x and 4.x on Android, JVM, and iOS. SurrealDB 2.x is not supported.

The driver selects HTTP or WebSocket transport from the URL. A `Surreal` owns the connection, while each `Session` owns its namespace, database,
authentication, and variables. Typed query builders compile to SurrealQL with bound values and send it through the `query` RPC.

## Install

```kotlin
dependencies {
    implementation("com.surrealdb:kotlin:1.0.0")
}
```

The query module also publishes as `com.surrealdb:kotlin-query:1.0.0`. The original `kotlin` coordinate remains the full-driver compatibility entry
point and resolves the same platform variants.

Applications that only need connection, session, transaction, live-query, and raw `BoundQuery` APIs can use
`com.surrealdb:kotlin-core:1.0.0` instead.

Core APIs use `com.surrealdb.kotlin.core.api`. Query types use `com.surrealdb.kotlin.query.api`. Runtime and nested API packages retain their existing
suffixes under the owning module prefix. The Agent Memory client is under `com.surrealdb.kotlin.memory`.

The artifact is not published yet. For a local build, run `./gradlew publishToMavenLocal` and add
`mavenLocal()` to the consuming project. Kotlin Multiplatform module metadata selects the JVM, Android, or matching iOS variant.

Version `1.0.0` is the current prerelease candidate. The upstream repository has a `v1.0.0` prerelease and tag, but these coordinates are not on Maven
Central yet. The build and examples keep that version so the reviewed API can become the first published `1.0.0` without renumbering it.

The generated API reference is available at <https://joaoseidel.github.io/surrealdb.kotlin/>.

## Connect and open a session

```kotlin
val client = Surreal(Surreal.Config(url = "ws://127.0.0.1:8000"))

client.use {
    val db = client.session()
    db.signin(Credentials.RootUser("root", "root"))
    db.use(Namespace("main"), Database("main"))
    println(db.version())
}
```

Construction connects eagerly by default. Set `autoConnect = false` and call `connect()` when the application needs to control that point. Sessions
share the transport but not mutable session state. Over WebSocket each `Session` is a session of its own on the server, so two of them can be signed
in as different users on one connection. Call `closeSession(session)` when a long-lived client no longer needs one session.

`let(name, value)` sets a variable for the session. The driver keeps it and sends it with each query. A name SurrealDB reserves, such as `auth`,
fails at the next query rather than at `let`.

A request has no time limit unless `Surreal.Config.requestTimeoutMillis` sets one. Connecting gives up after that limit, or after 30 seconds without
one.

## Declare tables and fields

Declare a table once and use the same object for queries, assignments, projections, and row reads:

```kotlin
object People : Table("person") {
    val id = recordId()
    val name by field<String>()
    val age by field<Int>()
    val displayName = field<String>("display_name")

    object Address : Nested("address") {
        val city by field<String>()
        val postalCode = field<String>("postal_code")
    }

    val address = nested(Address)
}
```

`val name by field<String>()` is the primary declaration form. It takes the Kotlin property name as the server field name. Use
`field<String>("server_name")` only when the server name differs from the Kotlin property.

`Nested` keeps a checked path through the query builder. Its leaves work like ordinary fields:

```kotlin
val personLivingInLondon =
    db.select(People)
        .where { address.city eq "London" }
        .awaitSingleOrNull()

personLivingInLondon?.let {
    println("${it[People.name]} lives in ${it[People.address.city]}")
}
```

## Read records

Builders bind values and return rows through `await()`:

```kotlin
val adults =
    db.select(People)
        .where { age greaterEq 18 }
        .limit(50)
        .await()

val firstId = adults.first()[People.id]
val firstName = adults.first()[People.name]
```

A table target returns any matching records. `People["ada"]` retains the table declaration while targeting one record, so typed fields remain
available:

```kotlin
val ada = db.select(People["ada"]).only().awaitSingleOrNull()
```

Use `decodeAs<T>()` when the application has a serializable domain type:

```kotlin
@Serializable
data class Person(val id: RecordId, val name: String, val age: Int)

val people: List<Person> =
    db.select(People)
        .where { age greaterEq 18 }
        .decodeAs<Person>()
        .await()
```

`await()` and `awaitSingleOrNull()` read records as `Row`. Placing `decodeAs<T>()` before the terminal decodes the same response as the caller's type.

## Record ids

SurrealDB keeps `user:1` and `` user:`1` `` as two records: the first has the integer key `1`, the second the string key `"1"`. A `RecordId`
carries the kind in its `RecordKey`, so the driver names the one it means:

```kotlin
People["ada"]            // string key, RecordKey.Text
People[1]                // integer key, RecordKey.Integer
People[Uuid.random()]    // uuid key, RecordKey.Uuid
People[RecordKey.Array(buildJsonArray { add("2026"); add(7) })]
People[RecordKey.Object(buildJsonObject { put("region", JsonPrimitive("eu")) })]

RecordId("person", "1") != RecordId("person", 1)
```

`RecordId.parse` reads every spelling the server prints (`person:1`, `person:u'0196…'`, `person:['a', 1]`, `person:{ a: 1 }`), a decoded `id`
field keeps the kind, and `toString` writes it back as SurrealQL. A text key is bound through `type::string`, because the server reads a bound string
that contains a colon as a whole record id and keeps only its key: without it `RecordId("user", "a:b")` names `user:b`. There is no float,
boolean or null key; SurrealDB stores any of those as a string key.

## Dates, uuids, geometries, files and ranges

A field declared as one of these types is written and compared as that SurrealDB type, and read back equal to what was written:

| Kotlin | SurrealDB | Written as |
| --- | --- | --- |
| `kotlin.time.Instant` | `datetime`, to the nanosecond | `type::datetime($v)` |
| `kotlin.uuid.Uuid` | `uuid` | `type::uuid($v)` |
| `Geometry.Point`, `Line`, `Polygon`, `MultiPoint`, `MultiLine`, `MultiPolygon`, `Collection` | `geometry` | `type::geometry($v)` |
| `FileRef(bucket, key)` | `file` | `type::file(type::string($bucket), $key)` |
| `Range(start, end)` | `range` | `($start..$end)` |

```kotlin
object Venues : Table("venue") {
    val opened by field<Instant>()
    val spot by field<Geometry.Point>()
    val menu by field<FileRef>()
    val ages by field<Range<Int>>()
}

db.create(Venues["roof"])
    .set {
        it[opened] = Instant.parse("2026-01-02T18:00:00Z")
        it[spot] = Geometry.Point(longitude = -0.118092, latitude = 51.509865)
        it[menu] = FileRef("docs", "menu.pdf")
        it[ages] = Range(18, 65, includeEnd = true)
    }.await()

val openedThisYear =
    db.select(Venues)
        .where { opened greaterEq Instant.parse("2026-01-01T00:00:00Z") }
        .await()

val spot: Geometry.Point = openedThisYear.first()[Venues.spot]
```

`where { }`, function arguments, `surqlTemplate { bind(value) }` and `decodeAs<T>()` take the same types. A `Range` holds its start and not its end
unless `includeStart` or `includeEnd` says otherwise, and a `null` bound leaves that side open. SurrealDB keeps every file key with a leading `/`, and
`FileRef` adds one that is missing.

`content`, `merge` and `patch` send JSON. They carry an `Instant`, a `Uuid` or a `Geometry`, and throw for a `FileRef` or a `Range`, which SurrealDB
would store as text. SurrealDB 3.x stores a file only when it was started with `--allow-experimental=files`.

## Project fields

`fields` selects declared fields or a whole nested group. The returned `Row` uses the same declarations:

```kotlin
val people =
    db.select(People)
        .fields(People.name, People.address)
        .await()

for (person in people) {
    println("${person[People.name]} lives in ${person[People.address.city]}")
}
```

Use `value` when the server should return values instead of records, then decode that result:

```kotlin
val names =
    db.select(People)
        .value(People.name)
        .decodeAs<String>()
        .await()
```

Indexed fields are aliased back to their declared path so separate projections do not overwrite one another. A wildcard field such as
`field<List<String?>>("authors[*].name")` reads every matching element.

## Sort, page, and count

`orderBy` sorts a read, and `count` asks how many records a target holds under the same conditions:

```kotlin
val page =
    db.select(People)
        .orderBy(People.name.ascending().collate(), People.age.descending())
        .limit(20)
        .start(40)
        .await()

val adults = db.count(People).where { age greaterEq 18 }.await()
```

`collate()` compares text without regard to case, and `numeric()` reads text as a number. SurrealDB
sorts only what it selected, so an `orderBy` key that `fields(...)` left out is refused where the
query is written rather than by the server. `SELECT *` carries the whole record and is not checked.

`count` compiles to `SELECT count() FROM ... GROUP ALL` and answers zero for a target that matched
nothing.

## Walk the graph

A traversal reads across an edge. It stands as a statement target, as a condition operand, and —
once it is given the name of a declared field — as a projection beside the record:

```kotlin
object Authored : Table("authored")
object Chapters : Table("chapter") { val title by field<String>() }

object Books : Table("book") {
    val title by field<String>()

    // Not columns: the names the traversals are projected under.
    val author by field<RecordId>()
    val coAuthors = field<List<RecordId>>("co_authors")
}

// (book:hobbit)->has_chapter->chapter
val chapters = db.select(Books["hobbit"].outgoing(HasChapter, Chapters)).await()

// SELECT *, <-authored<-user[0] AS author, <-co_authored<-user AS co_authors FROM book
val books =
    db.select(Books)
        .allFieldsAnd(
            incoming(Authored, People).first() aliasedAs Books.author,
            incoming(CoAuthored, People) aliasedAs Books.coAuthors,
        )
        .where { incoming(Authored, People) contains RecordId("person", "ada") }
        .await()

books.first()[Books.author]
```

A relation table declares the two fields SurrealDB fixes the names of, and an edge given fields of
its own writes them through the same declaration:

```kotlin
object Participates : EdgeTable("participates") {
    val role by field<String>()
}

db.relate(ada, Participates, chat).content { it[role] = "owner" }.await()
db.delete(Participates).where { (`in` eq ada) and (out eq chat) }.await()
```

A traversal names the table it arrives at, and SurrealDB keeps only the edges whose far end is in
it, so a `follows` edge pointing at a book stays out of a listing of people. It starts at a record,
not a table: SurrealDB answers a walk from a whole table with nothing at all rather than refusing,
so the receiver is a `RecordId` or a `TableRecord`.

`first()` (or `at(n)`) narrows the walk to one record, and the Kotlin type narrows with it, so an
unindexed walk aliased to a single-record field does not compile.

## Write records

Use the same fields for typed assignments:

```kotlin
db.update(People["ada"])
    .set {
        it[name] = "Ada Lovelace"
        it[age] = 36
        it[address.city] = "London"
    }
    .only()
    .await()
```

An array field takes `+=` and `-=`, which append and remove whatever they are handed, and
`include` / `exclude`, which hold a value once however often it is added:

```kotlin
db.update(Chats["general"]).set { it[online].include(RecordId("person", "ada")) }.await()
```

`create`, `insert`, `upsert`, and `update` support `set` and typed or JSON `content`. `merge` changes only the fields in its payload, and `patch`
builds JSON Patch operations:

```kotlin
db.create(People["ada"]).content { it[name] = "Ada Lovelace"; it[age] = 36 }.await()
db.insert(People) { it[name] = "Grace Hopper"; it[age] = 85 }.await()
db.merge(People["ada"]) { it[displayName] = "Ada" }.only().await()
db.patch(People["ada"]) { it.replace(age, 37) }.only().await()
db.delete(People["ada"]).only().await()
```

The typed content, merge, and patch blocks protect field paths. Their `JsonElement` overloads remain available for payloads assembled elsewhere and
for operations the typed DSL does not model.

`delete` answers with the records it removed. For a large table, `returnMode(ReturnMode.None)` keeps them from being sent back.

Every write builder accepts a `ReturnMode`. `ReturnMode.Diff` returns JSON Patch operations rather than rows, so decode that response instead of
calling the row terminal.

## Credentials

Credential types make the intended SurrealDB authentication level explicit:

```kotlin
db.signin(Credentials.RootUser("root", "root"))

db.signin(
    Credentials.NamespaceUser(
        namespace = Namespace("main"),
        user = "operator",
        pass = "secret",
    ),
)

db.signin(
    Credentials.DatabaseUser(
        namespace = Namespace("main"),
        database = Database("main"),
        user = "reader",
        pass = "secret",
    ),
)
```

`signin` and `signup` answer with `AuthTokens`, holding the access token and the refresh token
where the access method issues one. SurrealDB spells the response differently across versions and
access methods — a bare JWT, or an object keyed `access`, `token` or `jwt` — and all of those read
back the same way here. A method that issues no token answers null; a refusal is an error.

```kotlin
val tokens = db.signin(Credentials.RecordUser(MAIN, MAIN_DB, "account", vars))
tokens?.accessToken
```

`Credentials.RecordUser` supports record access methods and is valid for both `signup` and `signin`.
`Credentials.Raw` is the unchecked escape for access methods this version does not model.
`authenticate(token)` accepts an existing JWT. `whoami()` returns the record a record user signed in as, or null for a system user such as
root, which has no record. The record must grant itself `select` (`PERMISSIONS FOR select WHERE id = $auth`), or the answer is null
there too. `invalidate()` clears the session token.

The driver renews a token before it expires when the access method issues a refresh token. A renewal that fails arrives in `connectionEvents` as
`ConnectionEvent.Error`. With `autoAuthenticate` and a `credentialProvider`, a session whose token the server refuses signs in again and repeats the
request.

### Selecting a namespace and a database

`use(Namespace("main"), Database("main"))` selects both. `use(Namespace("main"))` selects the namespace and leaves no database
selected, since a database belongs to a namespace; `use(Database("other"))` keeps the namespace the session has and throws
`IllegalStateException` before anything is sent when it has none. `namespace()` and `database()` answer what the session holds
after each call.

```kotlin
val db = client.session()
db.authenticate(token)
db.useDefaults()
println(db.namespace() to db.database())
```

`useDefaults()` selects the namespace and database the session's token was issued for, which is what a record user or a database
user wants after `authenticate(token)`, and leaves a pair already chosen with `use` alone. A root token carries neither, so it takes
the server's `DEFINE CONFIG DEFAULT` pair, `main`/`main` on a fresh SurrealDB 3.x, or nothing when the server has none.

SurrealDB reads a JSON `null` in the `use` RPC as "clear this half" and has no JSON spelling for "leave it alone", so the driver
sends both halves from what the session holds. That is why a database needs a namespace on the session first: the server clears
the namespace before it refuses `[null, db]`, and the driver would have no record of it.

`version()` answers the server's build string (`surrealdb-3.2.4+…`) and `ping()` answers `true` once the server has answered;
neither needs a token or a selection, and a failure throws rather than answering `false`.

## Dynamic raw SurrealQL

Use typed builders whenever a table, field, relation, or other identifier varies. SurrealDB cannot bind identifiers as parameters, so the builders
validate and escape them in their grammatical positions.

Use `surqlTemplate` for caller-provided values in raw SurrealQL:

```kotlin
val minimumAge = 18
val query = surqlTemplate {
    "SELECT * FROM person WHERE age >= ${bind(minimumAge)}"
}

val rows: List<Row> = db.query(query)
```

Never quote a `bind(...)` result. It is already a generated SurrealQL parameter, or an expression around one for a type such as `Instant`, and
SurrealDB does not substitute parameters inside string literals.
`BoundQuery` remains public for programmatic query composition when a single template block is not enough.

## Live queries

Live queries require a `ws://` or `wss://` connection. The direct table subscription exposes raw notifications and an explicit lifetime:

```kotlin
val subscription = db.live(People)

coroutineScope {
    val eventJob = launch {
        subscription.events.collect { notification ->
            println(notification)
        }
    }

    try {
        db.update(People["ada"])
            .set { it[displayName] = "Ada Lovelace" }
            .only()
            .await()
    } finally {
        eventJob.cancelAndJoin()
        subscription.cancel()
    }
}
```

`collect` waits for the live stream to end, while the stream remains open until cancellation.
`launch` lets the scope issue writes during collection, and `coroutineScope` keeps the collector tied to that lifetime.

Use the table declaration and condition DSL for a filtered stream:

```kotlin
db.live(People) { age greaterEq 18 }
    .collect { event -> println(event) }
```

Filter values are sent as query bindings, including when the client restores the subscription after a reconnect. The filtered overload is a cold
`Flow` whose collection owns the query lifetime.
`live(People)` without a filter remains an explicitly cancellable server handle.

SurrealDB ends the live queries of a session that signs out, resets or signs in as another user, and sends nothing to say so. The driver fails their
collectors with `SurrealLiveQueryException`. Signing in again as the same user keeps them.

## Transactions

The scoped form commits on success and cancels on failure:

```kotlin
db.transaction {
    update(People["ada"]).set { it[age] = 37 }.await()
    update(People["grace"]).set { it[age] = 38 }.await()
}
```

Use `beginTransaction()` only when the caller must own the manual `commit()` or `cancel()` lifecycle. Transactions require WebSocket transport.

## Export and import

`exportSurql()` answers the session's namespace and database as the SurrealQL text SurrealDB writes for `GET /export`, and `importSurql(text)`
sends text to `POST /import`. Both need an `http://` or `https://` client; over WebSocket they throw `SurrealFeatureNotSupportedException`
before anything is sent, and `Feature.ExportImport` is present in `client.features` only on HTTP.

```kotlin
val backup = db.exportSurql()

db.use(Namespace("main"), Database("restored"))
db.importSurql(backup)
```

SurrealDB runs an import only when its first statement is `OPTION IMPORT;`, which every export already carries. The option switches off events,
field processing and result output for that run, so a SCHEMAFULL type is not checked on the way in. Text without the line is refused, and the
server's message arrives as a `SurrealRpcException` with code 400. Statements are not a transaction: one that fails at runtime is reported and
the rest still run, one that cannot parse stops the rest. The first failed statement is thrown typed by its kind, a duplicate record as
`SurrealAlreadyExistsException` for example, and every failed statement is in the exception's `data`.

Both members hold the whole text in memory and in one request. On a WebSocket client an export can still be run as a query,
`db.query(BoundQuery().appendLiteral(backup))`, which executes the same statements without the import mode.

## Transport and language constraints

- `Duration` and `Decimal` values are unsupported over the current JSON transport. JSON has no native representation that preserves either SurrealDB
  type, so binding them would silently change their meaning.
- A bound string that is a record id, `note:remember`, becomes a record while SurrealDB parses JSON query parameters. SurrealDB 3.x also truncates one
  that only starts like a record id: `note: remember the milk` is stored as `note:remember`, where 4.x keeps it whole. This applies to every clause
  that carries a bound value. CBOR is the future transport fix and is not part of this work.
- Inside an array or object record key the same applies to each element: SurrealDB turns a string element shaped like a uuid into a uuid, one
  shaped like a datetime into a datetime and one shaped like `table:key` into a record, and no cast over JSON prevents that for a mixed array.
  `RecordId.toString` spells those elements the way the server does, so a key written as a link and one bound as a target still name the same record.
- A `FileRef` or a `Range` has no JSON form, so `content`, `merge` and `patch` refuse one. Write it with `set`. A range whose bounds are ranges
  cannot be read back.
- There is no blocking facade for Java callers. Java code must bridge the suspend API with its own coroutine or asynchronous adapter.
- WebSocket replay after reconnect can duplicate a side effect if the server processed the request but the response was lost.
- Embedded mode is not included.

## Executable quickstart

[`samples/jvm-quickstart`](samples/jvm-quickstart) exercises the primary connection, table, nested field, read, write, projection, decoding, raw
query, and live-query spellings as a separate consumer module. CI compiles it with:

```bash
./gradlew :samples:jvm-quickstart:compileKotlin
```

The sample imports its checked-in [`schema.surql`](samples/jvm-quickstart/src/main/resources/schema.surql) itself, through `importSurql` on an
HTTP client, before the WebSocket part runs. With SurrealDB listening locally:

```bash
SURREAL_ENDPOINT=ws://127.0.0.1:8000 ./gradlew :samples:jvm-quickstart:run
```

## Agent Memory

The optional `com.surrealdb:kotlin-memory:1.0.0` artifact is an HTTP client for [Agent Memory](https://surrealdb.com/agent-memory), the agent memory
and knowledge service. It is separate from the SurrealDB driver and uses the same coroutine-first, Kotlin Multiplatform conventions.

## Verify the project

```bash
./gradlew jvmTest
./gradlew :surrealdb-kotlin-core:iosSimulatorArm64Test :surrealdb-kotlin-query:iosSimulatorArm64Test
./gradlew ktlintCheck
./gradlew verifyPublicationCoordinates verifyPublicationJavadoc
```

Real-server JVM tests are opt-in:

```bash
docker run -d --name surrealdb -p 8000:8000 surrealdb/surrealdb:v3.2.4 \
    start --user root --pass root memory

SURREAL_RUN_INTEGRATION=true \
SURREAL_JVM_ENDPOINT=ws://127.0.0.1:8000 \
./gradlew :surrealdb-kotlin-core:jvmTest :surrealdb-kotlin-query:jvmTest --rerun-tasks
```
