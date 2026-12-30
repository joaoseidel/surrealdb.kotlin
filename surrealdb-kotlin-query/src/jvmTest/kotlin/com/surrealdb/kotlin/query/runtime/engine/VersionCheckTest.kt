package com.surrealdb.kotlin.query.runtime.engine

import com.surrealdb.kotlin.core.api.ConnectionEvent
import com.surrealdb.kotlin.core.api.Session
import com.surrealdb.kotlin.core.api.Surreal
import com.surrealdb.kotlin.core.api.beginTransaction
import com.surrealdb.kotlin.core.api.error.SurrealFeatureNotSupportedException
import com.surrealdb.kotlin.core.api.error.SurrealUnsupportedVersionException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

private fun withVersion(
    version: String,
    versionCheck: Boolean = true,
    block: suspend (FakeSurrealServer, Surreal, Session) -> Unit,
) {
    val server = FakeSurrealServer()
    server.version = version
    server.start()
    try {
        clientFor(server, versionCheck = versionCheck).use { client ->
            runBlocking { block(server, client, client.session()) }
        }
    } finally {
        server.stop()
    }
}

private fun FakeSurrealServer.methods() = received.map { it.method() }

class VersionCheckTest :
    ShouldSpec(
        {
            context("a WebSocket that has just opened") {
                should("ask for the version first and once, whatever the requests waiting for it") {
                    withServer { server, client, db ->
                        val other = client.session()

                        List(10) { async(Dispatchers.IO) { if (it % 2 == 0) db.ping() else other.ping() } }.awaitAll()

                        server.methods().first() shouldBe "version"
                        server.methods().count { it == "version" } shouldBe 1
                    }
                }

                should("ask again on the next socket, because another server may be behind it") {
                    withServer { server, client, db ->
                        db.ping()
                        server.connections.receive()
                        server.version = "surrealdb-5.0.0"

                        server.dropConnection()
                        server.connections.receive()

                        shouldThrow<SurrealUnsupportedVersionException> { db.ping() }.version shouldBe "surrealdb-5.0.0"
                        server.methods().count { it == "version" } shouldBe 2
                    }
                }
            }

            context("a server the driver does not support") {
                should("be reported as an event on connect, before any request") {
                    withVersion("surrealdb-2.7.0") { server, client, _ ->
                        val event =
                            withTimeout(PATIENCE_MILLIS) {
                                client.connectionEvents.first { it is ConnectionEvent.Error }
                            } as ConnectionEvent.Error

                        (event.cause as SurrealUnsupportedVersionException).version shouldBe "surrealdb-2.7.0"
                        server.methods() shouldContainExactly listOf("version")
                    }
                }

                should("be sent nothing but the version, and still name it") {
                    withVersion("surrealdb-2.7.0") { server, _, db ->
                        shouldThrow<SurrealUnsupportedVersionException> { db.ping() }
                        shouldThrow<SurrealUnsupportedVersionException> { db.live("book") }
                        shouldThrow<SurrealUnsupportedVersionException> { db.beginTransaction() }

                        db.version() shouldBe "surrealdb-2.7.0"

                        server.methods().toSet() shouldBe setOf("version")
                    }
                }
            }

            context("versionCheck = false") {
                should("refuse a transaction on a server too old for one, before begin is sent") {
                    withVersion("surrealdb-2.7.0", versionCheck = false) { server, _, db ->
                        shouldThrow<SurrealFeatureNotSupportedException> { db.beginTransaction() }
                            .message!! shouldContain "Transactions needs SurrealDB 3.0.0 or later"

                        server.methods() shouldContainExactly listOf("version")
                    }
                }

                should("refuse to list sessions on a server without them, before asking for the list") {
                    withVersion("surrealdb-2.7.0", versionCheck = false) { server, client, _ ->
                        shouldThrow<SurrealFeatureNotSupportedException> { client.sessions() }
                            .message!! shouldContain "Sessions needs SurrealDB 3.0.0 or later"

                        server.methods() shouldContainExactly listOf("version")
                    }
                }

                should("refuse any request on a server without sessions, which this transport is built on") {
                    withVersion("surrealdb-2.7.0", versionCheck = false) { server, _, db ->
                        shouldThrow<SurrealFeatureNotSupportedException> { db.ping() }
                            .message!! shouldContain "Sessions needs SurrealDB 3.0.0 or later"

                        server.methods() shouldContainExactly listOf("version")
                    }
                }

                should("use a server newer than the driver knows") {
                    withVersion("surrealdb-5.0.0", versionCheck = false) { _, _, db ->
                        db.ping() shouldBe true
                        db.beginTransaction().cancel()
                    }
                }
            }
        },
    )
