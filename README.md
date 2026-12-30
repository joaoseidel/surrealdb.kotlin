<div align="center">

# surrealdb.kotlin

A coroutine-first Kotlin Multiplatform driver for [SurrealDB](https://surrealdb.com).

[![Kotlin 2.4](https://img.shields.io/badge/Kotlin-2.4-7F52FF?style=flat-square&logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![SurrealDB 3.x and 4.x](https://img.shields.io/badge/SurrealDB-3.x%20%7C%204.x-FF00A0?style=flat-square&logo=surrealdb&logoColor=white)](https://surrealdb.com)
[![Android, JVM and iOS](https://img.shields.io/badge/platforms-Android%20%7C%20JVM%20%7C%20iOS-3DDC84?style=flat-square)](#install)
[![Apache 2.0](https://img.shields.io/badge/license-Apache%202.0-blue?style=flat-square)](LICENSE)

[Install](#install) • [Quick start](#quick-start) • [Guide](#guide) • [Limitations](#limitations) • [Development](#development) • [API reference](https://joaoseidel.github.io/surrealdb.kotlin/)

</div>

Declare a table once, then use its fields to filter, assign, project and read rows:

```kotlin
object People : Table("person") {
    val name by field<String>()
    val age by field<Int>()
}

val adults = db.select(People).where { age greaterEq 18 }.await()

val name: String = adults.first()[People.name]
```

- The Kotlin compiler checks your queries. Comparing `age` with a string does not build.
- Values travel as query parameters, in the builders and in raw SurrealQL.
- Live queries are a `Flow`, and restart with their filters after a dropped connection.
- One connection holds many sessions, each with its own user, namespace, database and variables.
- `Instant`, `Uuid`, geometries, files and ranges map to their SurrealDB types.

## Install

> [!IMPORTANT]
> `1.0.0` is a release candidate and is not on Maven Central yet. Until it is, run `./gradlew publishToMavenLocal` in a clone of this
> repository and add `mavenLocal()` to your project's repositories. The build needs JDK 25 and the Android SDK.

```kotlin
dependencies {
    implementation("com.surrealdb:kotlin:1.0.0")
}
```

Gradle picks the JVM, Android or iOS variant. The JVM and Android variants target Java 11, and Android needs API 26 or later.

| Artifact | Contents |
| --- | --- |
| `com.surrealdb:kotlin` | The full driver. Start here. |
| `com.surrealdb:kotlin-core` | Connections, sessions, transactions, live queries and raw SurrealQL, without the typed builders. |
| `com.surrealdb:kotlin-query` | The same driver as `kotlin`, under its module name. |
| `com.surrealdb:kotlin-memory` | A separate client for [Agent Memory](#agent-memory). |

## Quick start

Start a server:

```bash
docker run --rm -p 8000:8000 surrealdb/surrealdb:v4.1.5 start --user root --pass root memory
```

Then connect, write a record and read it back:

```kotlin
import com.surrealdb.kotlin.core.api.Credentials
import com.surrealdb.kotlin.core.api.Database
import com.surrealdb.kotlin.core.api.Namespace
import com.surrealdb.kotlin.core.api.Surreal
import com.surrealdb.kotlin.query.api.data.Table
import com.surrealdb.kotlin.query.api.data.get
import com.surrealdb.kotlin.query.api.query.select
import com.surrealdb.kotlin.query.api.query.upsert
import kotlinx.coroutines.runBlocking

object People : Table("person") {
    val name by field<String>()
    val age by field<Int>()
}

fun main() = runBlocking {
    Surreal(Surreal.Config(url = "ws://127.0.0.1:8000")).use { client ->
        val db = client.session()
        db.signin(Credentials.RootUser("root", "root"))
        db.use(Namespace("main"), Database("main"))

        db.upsert(People["ada"])
            .set {
                it[name] = "Ada Lovelace"
                it[age] = 36
            }.await()

        val adults = db.select(People).where { age greaterEq 18 }.await()
        adults.forEach { println("${it[People.name]} is ${it[People.age]}") }
    }
}
```

[`samples/jvm-quickstart`](samples/jvm-quickstart) is a longer version with a schema, nested fields and a live query. Run it against the same server:

```bash
./gradlew :samples:jvm-quickstart:run
```

## Guide

### Choose a transport

The URL decides. Use WebSocket unless you only need short, independent requests.

| | `ws://`, `wss://` | `http://`, `https://` |
| --- | :---: | :---: |
| Queries, authentication, session variables | Yes | Yes |
| PostgreSQL and MySQL statements | Yes | Yes |
| Live queries | Yes | No |
| Transactions | Yes | No |
| Listing the server's sessions | Yes | No |
| Export and import | No | Yes |

An unsupported call throws `SurrealFeatureNotSupportedException` before it is sent. `client.features` lists what the driver can do over this
transport. `client.supports(feature)` checks the server's version as well.

### Check the server

The driver asks for the server's version when a WebSocket opens, and before the first HTTP request. Every request to a server outside SurrealDB 3.0.0
to below 5.0.0 throws `SurrealUnsupportedVersionException`. A beta or nightly build counts as the release it leads to, and a server that refuses to
name its version is let through. Set `versionCheck = false` in `Surreal.Config` to try another version anyway.

```kotlin
db.version()     // "surrealdb-4.1.5"
client.health()  // false when the server says it cannot serve
db.ping()        // true once the server answers over this connection
```

`health()` asks `GET /health`, over HTTP for a WebSocket client too, and works without signing in.

### Declare tables

A property declared with `by field` takes its name from Kotlin. Pass a name when the server's differs, and use `Nested` for an object field:

```kotlin
object People : Table("person") {
    val id = recordId()
    val name by field<String>()
    val age by field<Int>()
    val displayName = field<String>("display_name")

    object Address : Nested("address") {
        val city by field<String>()
    }

    val address = nested(Address)
}
```

`People` targets the whole table and `People["ada"]` one record. The type of the key matters, because SurrealDB keeps `person:1` and
`` person:`1` `` as two records:

```kotlin
People["1"]
People[1]
People[Uuid.random()]
```

### Read

```kotlin
val page =
    db.select(People)
        .fields(People.name, People.address)
        .where { (age greaterEq 18) and (address.city eq "London") }
        .orderBy(People.name.ascending().collate())
        .limit(20)
        .await()

val city = page.first()[People.address.city]

val ada = db.select(People["ada"]).only().awaitSingleOrNull()

val total = db.count(People).where { age greaterEq 18 }.await()
```

`await()` answers with `Row`s, which you read through the declared fields. To get your own type, call `decodeAs` first:

```kotlin
@Serializable
data class Person(val id: RecordId, val name: String, val age: Int)

val people: List<Person> = db.select(People).decodeAs<Person>().await()
```

### Write

```kotlin
db.create(People["grace"]).content { it[name] = "Grace Hopper"; it[age] = 85 }.await()

db.update(People["grace"]).set { it[address.city] = "New York" }.await()

db.merge(People["grace"]) { it[displayName] = "Grace" }.await()

db.patch(People["grace"]) { it.replace(age, 86) }.await()

val removed = db.delete(People["grace"]).await()
```

`insert` and `upsert` work the same way. `delete` answers with the records it removed. Add `.returnMode(ReturnMode.None)` to any write when you don't
need the records back.

### Store dates, uuids and geometries

Declare the field with the Kotlin type. The driver writes and compares it as the SurrealDB type.

| Kotlin | SurrealDB |
| --- | --- |
| `kotlin.time.Instant` | `datetime` |
| `kotlin.uuid.Uuid` | `uuid` |
| `Geometry.Point`, `Geometry.Polygon` and the other five kinds | `geometry` |
| `FileRef` | `file` |
| `Range` | `range` |

```kotlin
object Venues : Table("venue") {
    val opened by field<Instant>()
    val spot by field<Geometry.Point>()
}

db.upsert(Venues["roof"])
    .set {
        it[opened] = Instant.parse("2026-01-02T18:00:00Z")
        it[spot] = Geometry.Point(longitude = -0.118092, latitude = 51.509865)
    }.await()
```

`set` accepts all five. `content`, `merge` and `patch` send plain JSON, which has no form for `FileRef` or `Range`, so they throw for those two.

### Walk the graph

Declare an edge with `EdgeTable`, write it with `relate`, and follow it with `outgoing` and `incoming`:

```kotlin
object Books : Table("book") {
    val title by field<String>()
    val author by field<RecordId>()
}

object Authored : EdgeTable("authored") {
    val year by field<Int>()
}

val ada = RecordId("person", "ada")
val notes = RecordId("book", "notes")

db.relate(ada, Authored, notes).content { it[year] = 1843 }.await()

val written = db.select(ada.outgoing(Authored, Books)).await()

val books =
    db.select(Books)
        .allFieldsAnd(incoming(Authored, People).first() aliasedAs Books.author)
        .where { incoming(Authored, People) contains ada }
        .await()
```

A walk starts at a record, never at a table. SurrealDB answers a walk from a whole table with an empty result instead of an error, so the driver
doesn't offer one.

### Subscribe to changes

```kotlin
db.live(People) { age greaterEq 18 }.collect { event ->
    when (event) {
        is LiveQueryEvent.Created -> println("new: ${event.value[People.name]}")
        is LiveQueryEvent.Updated -> println("changed: ${event.value[People.name]}")
        is LiveQueryEvent.Deleted -> println("gone: ${event.record}")
        is LiveQueryEvent.Other -> println(event.action)
    }
}
```

The query starts when you collect and ends when the collector is cancelled. SurrealDB ends a session's live queries when it signs out or changes
user, and the collector then fails with `SurrealLiveQueryException`.

### Run a transaction

The block commits when it returns and rolls back when it throws:

```kotlin
db.transaction {
    update(People["ada"]).set { it[age] = 37 }.await()
    update(People["grace"]).set { it[age] = 86 }.await()
}
```

`beginTransaction()` leaves `commit()` and `cancel()` to you.

Both take two options on SurrealDB 4.0.0 or later. A read-only transaction reads one unchanging state of the database, and SurrealDB refuses any write
in it:

```kotlin
db.transaction(readOnly = true) {
    val ada = select(People["ada"]).only().awaitSingleOrNull()
    val grace = select(People["grace"]).only().awaitSingleOrNull()
}
```

`isolation = IsolationLevel.Serializable` also makes the commit fail when another transaction changed what this one read. The in-memory store offers
it. RocksDB and SurrealKV do not, and answer with an error.

### Write raw SurrealQL

```kotlin
val minimumAge = 18

val rows = db.query(surqlTemplate { "SELECT * FROM person WHERE age >= ${bind(minimumAge)}" })
```

> [!WARNING]
> Wrap every value in `bind(...)`, and never put quotes around it. A value interpolated without `bind` becomes part of the query text, which is how
> SurrealQL injection happens.

### Run PostgreSQL or MySQL

SurrealDB 4.0.0 or later also takes both SQL dialects. `$1` in PostgreSQL and `?` in MySQL take the values that follow the text, in order:

```kotlin
val adults = db.pgsql("SELECT name, age FROM person WHERE age > $1", 18).rows()
val names = adults.map { it["name"] }

val inserted = db.mysql("INSERT INTO person (id, name, age) VALUES (?, ?, ?)", "eve", "Eve", 30).orThrow()
```

A statement that fails does not throw by itself. It is an entry in `statements`, with its SQLSTATE. `rows()` and `orThrow()` throw it as a
`SurrealSqlException`. Call one of them for every write, above all inside a transaction, which commits unless something throws:

```kotlin
db.transaction {
    pgsql("UPDATE person SET age = age + 1 WHERE name = $1", "Ada").orThrow()
    pgsql("DELETE FROM person WHERE name = $1", "Eve").orThrow()
}
```

> [!WARNING]
> `BEGIN; INSERT ...; COMMIT` in one text is not a transaction, and the insert stays even when a later statement fails. Use `db.transaction`.

### Trace a query

On SurrealDB 4.0.0 or later, `queryTraced` also reports the edges, references and record links each statement went through:

```kotlin
val (posts) = db.queryTraced(surql("SELECT ->wrote->post AS posts FROM person:ada"))

posts.rows
posts.trace.relations.forEach { println("${it.from} -> ${it.edge} -> ${it.to}") }
```

A query built with the typed builders goes in through its `compile()`.

### Authenticate

```kotlin
db.signin(Credentials.RootUser("root", "root"))

db.signin(Credentials.DatabaseUser(Namespace("main"), Database("main"), user = "reader", pass = "secret"))

val tokens =
    db.signin(
        Credentials.RecordUser(
            namespace = Namespace("main"),
            database = Database("main"),
            access = "account",
            vars = buildJsonObject {
                put("email", "ada@example.com")
                put("pass", "secret")
            },
        ),
    )
```

`signup` takes the same `RecordUser`. For a token you already have, call `authenticate(token)` and then `useDefaults()`, which selects the namespace
and database the token was issued for.

The driver renews a token before it expires if the access method issues refresh tokens. A failed renewal shows up in `client.connectionEvents` as
`ConnectionEvent.Error`.

A key from `ACCESS ... GRANT` signs in through its bearer access method. Name the namespace and the database the method is defined on, or neither for
a method on root:

```kotlin
db.signin(Credentials.BearerAccess("service", key, Namespace("main")))
```

A bearer key comes without a refresh token, but it signs in again until its grant expires or is revoked. Set `autoAuthenticate` and return the key
from `credentialProvider` in `Surreal.Config`, and the driver does that when the token expires.

### Use several sessions

Each `Session` has its own user, namespace, database and variables, and they all share the client's connection. `forkSession()` starts one as a copy
of another instead of signed out:

```kotlin
val report = db.forkSession()
report.use(Database("reports"))

client.sessions()            // the ids of db and any other session the server knows
client.closeSession(report)
```

A session and its fork change independently after that, except that a token renewal reaches both. Live queries and transactions stay with the session
that started them.

Over WebSocket the server keeps a session from its first request until you close it, and the driver brings it back after a reconnect. SurrealDB holds
255 per connection by default, so close the ones you no longer need.

### Export and import

Over HTTP, a session can dump its database as SurrealQL and load it into another:

```kotlin
val backup = db.exportSurql()

db.use(Namespace("main"), Database("restored"))
db.importSurql(backup)
```

An import is not a transaction. If a statement fails, the others still run, and the exception's `data` lists every failure.

> [!WARNING]
> SurrealDB exports the signing key of every access method as `[REDACTED]`. SurrealDB 4.1.5 refuses to import that. SurrealDB 3.2.4 accepts it and
> then signs tokens with the literal text `[REDACTED]`, so anyone can forge one. Define your access methods again after restoring on 3.x.

### Handle errors

Errors from the server extend `SurrealException`, and the common ones have their own type:

```kotlin
try {
    db.signin(Credentials.RootUser("root", password))
} catch (cause: SurrealAuthenticationException) {
    println("wrong password: ${cause.isInvalidAuth}")
}
```

A statement that fails inside a query, such as a `create` for a record that exists, throws `SurrealRpcException`. The server's reply for that
statement is in `data`, including its error `kind`.

A server the driver cannot reach surfaces as the platform's own exception, such as `java.net.ConnectException` on the JVM, or as a timeout.

Requests have no time limit by default. Set `requestTimeoutMillis` in `Surreal.Config` to add one.

## Limitations

> [!CAUTION]
> SurrealDB turns a bound string that looks like a record id, such as `note:remember`, into a record. SurrealDB 3.x also cuts
> `note: remember the milk` down to `note:remember`, while 4.x keeps it whole. The JSON protocol causes this, and the driver cannot prevent it.

- `Duration` and `Decimal` values are unsupported, because JSON cannot carry either without changing its type.
- After a reconnect, the driver sends unanswered requests again. If the server had already run one, a write can happen twice.
- On SurrealDB 3.x a bearer key granted on a database signs in, and then the server refuses the token it issued. On 4.x it works. 3.x also accepts
  the token of a revoked grant until it expires.
- SurrealDB 2.x and the embedded engines are unsupported. With `versionCheck = false`, 2.x answers over HTTP only, because the driver's WebSocket
  needs the sessions that 3.0 added.
- The API is `suspend` functions only. Java callers need their own adapter.

## Agent Memory

`com.surrealdb:kotlin-memory` is an HTTP client for [Agent Memory](https://surrealdb.com/agent-memory), SurrealDB's memory and knowledge service for
agents. It doesn't depend on the driver.

```kotlin
val memory = AgentMemory(contextId = "my-context", apiKey = apiKey, endpoint = endpoint)

memory.remember("Ada prefers tea over coffee")
val answer = memory.recall("What does Ada drink?")
```

## Development

You need JDK 25, which `mise install` sets up, and the Android SDK. The iOS tests need a Mac.

```bash
./gradlew jvmTest
./gradlew ktlintCheck apiCheck
./gradlew :surrealdb-kotlin-core:iosSimulatorArm64Test :surrealdb-kotlin-query:iosSimulatorArm64Test
```

If you change the public API on purpose, run `./gradlew apiDump` and commit the updated `.api` files.

`jvmTest` skips the tests that need a server unless you ask for them. With the container from the [quick start](#quick-start) running:

```bash
SURREAL_RUN_INTEGRATION=true SURREAL_JVM_ENDPOINT=ws://127.0.0.1:8000 ./gradlew jvmTest --rerun-tasks
```

CI runs that suite against SurrealDB 3.2.4 and 4.1.5.
