package com.surrealdb.kotlin.query.runtime.engine

import com.surrealdb.kotlin.core.api.Database
import com.surrealdb.kotlin.core.api.Namespace
import com.surrealdb.kotlin.core.api.error.SurrealAuthenticationException
import com.surrealdb.kotlin.core.api.error.SurrealLiveQueryException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

private const val TOKEN_A = "h.eyJJRCI6ImEifQ.s"
private const val TOKEN_B = "h.eyJJRCI6ImIifQ.s"

private fun JsonObject.params(): JsonArray = this["params"]?.jsonArray ?: JsonArray(emptyList())

private fun List<JsonObject>.authenticatedAs(): Set<String> =
    filter { it.method() == "authenticate" }.map { it.params()[0].jsonPrimitive.content }.toSet()

private fun List<JsonObject>.uses(): List<JsonArray> = filter { it.method() == "use" }.map { it.params() }

private suspend fun FakeSurrealServer.reconnected() {
    connections.receive()
    dropConnection()
    connections.receive()
}

class SessionContextReplayTest :
    ShouldSpec(
        {
            context("a session whose connection drops") {
                should("re-send a namespace-only use on the new socket before the next request") {
                    withServer { server, _, db ->
                        db.use(Namespace("n"))
                        val before = server.received.size

                        server.reconnected()
                        db.ping()

                        val onNewSocket = server.received.drop(before)
                        onNewSocket.map { it.method() } shouldBe listOf("version", "attach", "use", "ping")
                        onNewSocket.uses().single() shouldBe JsonArray(listOf(JsonPrimitive("n"), JsonNull))
                    }
                }

                should("re-send a database selected on its own as the full pair") {
                    withServer { server, _, db ->
                        db.use(Namespace("n"))
                        db.use(Database("d"))
                        val before = server.received.size

                        server.reconnected()
                        db.ping()

                        server.received
                            .drop(before)
                            .uses()
                            .single() shouldBe
                            JsonArray(listOf(JsonPrimitive("n"), JsonPrimitive("d")))
                    }
                }
            }

            context("the sessions of a client whose connection drops") {
                should("all be restored on the new socket, without waiting for a request from each") {
                    withServer { server, client, a ->
                        val b = client.session()
                        a.authenticate(TOKEN_A)
                        a.use(Namespace("n"), Database("a"))
                        b.authenticate(TOKEN_B)
                        b.use(Namespace("n"), Database("b"))
                        listOf(a, b).forEach { it.ping() }
                        val before = server.received.size

                        server.reconnected()
                        awaiting {
                            server.received
                                .drop(before)
                                .uses()
                                .size == 2
                        }

                        val restored =
                            server.received
                                .drop(before)
                                .drop(1)
                                .groupBy { it.session() }
                                .values
                        restored.map { requests -> requests.map { it.method() } } shouldBe
                            List(2) { listOf("attach", "authenticate", "use") }
                        restored
                            .map {
                                it.authenticatedAs().single() to
                                    it
                                        .uses()
                                        .single()[1]
                                        .jsonPrimitive.content
                            }.shouldContainExactlyInAnyOrder(TOKEN_A to "a", TOKEN_B to "b")
                    }
                }

                should("be restored on the socket after one that closed before they were") {
                    withServer { server, _, db ->
                        db.use(Namespace("n"))
                        server.unansweredMethod = "attach"
                        server.reconnected()
                        awaiting { server.received.count { it.method() == "attach" } == 2 }

                        server.unansweredMethod = null
                        server.dropConnection()

                        awaiting { server.received.uses().size == 2 }
                        server.received.last().method() shouldBe "use"
                    }
                }

                should("leave out one that was closed and one that was never used") {
                    withServer { server, client, db ->
                        val closed = client.session()
                        listOf(db, closed).forEach { it.ping() }
                        client.closeSession(closed)
                        client.session()
                        val before = server.received.size

                        server.reconnected()
                        db.ping()

                        server.received.drop(before).map { it.method() } shouldBe listOf("version", "attach", "ping")
                    }
                }

                should("go on without one whose token the server no longer takes, which its next request reports") {
                    withServer { server, client, refused ->
                        refused.authenticate(TOKEN_A)
                        refused.ping()
                        val db = client.session()
                        db.use(Namespace("n"))
                        val before = server.received.size
                        server.invalidAuthOnceMethod = "authenticate"

                        server.reconnected()
                        awaiting { server.received.drop(before).count { it.method() == "attach" } == 2 }
                        awaiting { server.invalidAuthOnceMethod == null }
                        server.invalidAuthOnceMethod = "authenticate"

                        db.ping() shouldBe true
                        shouldThrow<SurrealAuthenticationException> { refused.ping() }
                        refused.ping() shouldBe true
                    }
                }
            }

            context("a forked session") {
                should("be attached and signed in by its first request, as a session of its own") {
                    withServer { server, _, source ->
                        source.authenticate(TOKEN_A)
                        source.use(Namespace("n"), Database("d"))
                        source.ping()
                        val before = server.received.size

                        val fork = source.forkSession()
                        fork.ping()

                        val sent = server.received.drop(before)
                        sent.map { it.method() } shouldBe listOf("attach", "authenticate", "use", "ping")
                        sent.map { it.session() }.toSet() shouldBe setOf(fork.id.toString())
                        sent.authenticatedAs() shouldBe setOf(TOKEN_A)
                    }
                }
            }

            context("two sessions on one socket") {
                should("each have their own session on the server, so one signing in changes nothing for the other") {
                    withServer { server, client, a ->
                        val b = client.session()
                        a.authenticate(TOKEN_A)
                        a.use(Namespace("n"), Database("d"))
                        a.ping()
                        b.authenticate(TOKEN_B)
                        b.use(Namespace("n"), Database("d"))
                        b.ping()
                        val before = server.received.size

                        a.ping()

                        server.received.drop(before).map { it.method() } shouldBe listOf("ping")
                        val (forA, forB) =
                            server.received
                                .filter { it.session().isNotEmpty() }
                                .groupBy { it.session() }
                                .values
                                .toList()
                        listOf(forA, forB).forEach { requests ->
                            requests.map { it.method() }.first() shouldBe "attach"
                            requests.count { it.method() == "attach" } shouldBe 1
                        }
                        forA.authenticatedAs() shouldBe setOf(TOKEN_A)
                        forB.authenticatedAs() shouldBe setOf(TOKEN_B)
                    }
                }

                should(
                    "never send use [null, null] for a session that selected nothing, so a token's own pair survives",
                ) {
                    withServer { server, client, a ->
                        val b = client.session()
                        a.use(Namespace("n"), Database("d"))
                        b.authenticate(TOKEN_B)
                        val before = server.received.size

                        b.ping()

                        server.received
                            .drop(before)
                            .uses()
                            .shouldBeEmpty()
                    }
                }
            }

            context("a session the client closes") {
                should("be dropped by the server and fail its live queries, which would otherwise go quiet") {
                    withServer { server, client, survivor ->
                        val closed = client.session()
                        val ended = closed.live("book")
                        val running = survivor.live("book")

                        client.closeSession(closed)

                        shouldThrow<SurrealLiveQueryException> {
                            withTimeout(PATIENCE_MILLIS) { ended.events.collect { } }
                        }
                        server.received.last().method() shouldBe "detach"
                        client.activeLiveQueries.value shouldBe setOf(running.id)
                    }
                }

                should("be dropped by the server even while it is attaching, rather than outlive its close") {
                    withServer { server, client, db ->
                        db.ping()
                        val closed = client.session()
                        val attached = CompletableDeferred<Unit>()
                        server.attachGate = attached
                        val ping = async(Dispatchers.IO) { runCatching { closed.ping() } }
                        awaiting { server.received.count { it.method() == "attach" } == 2 }

                        val closing = launch(Dispatchers.IO) { client.closeSession(closed) }
                        delay(50)
                        attached.complete(Unit)

                        withTimeout(PATIENCE_MILLIS) {
                            closing.join()
                            ping.await()
                        }
                        server.received.count { it.method() == "detach" } shouldBe 1
                    }
                }

                should("be dropped by the server after the call that was attaching it was cancelled") {
                    withServer { server, client, db ->
                        db.ping()
                        val closed = client.session()
                        val attached = CompletableDeferred<Unit>()
                        server.attachGate = attached
                        val ping = launch(Dispatchers.IO) { closed.ping() }
                        awaiting { server.received.count { it.method() == "attach" } == 2 }

                        ping.cancelAndJoin()
                        attached.complete(Unit)
                        client.closeSession(closed)

                        server.received.count { it.method() == "detach" } shouldBe 1
                    }
                }

                should("send nothing when it was never used") {
                    withServer { server, client, db ->
                        db.ping()
                        val before = server.received.size

                        client.closeSession(client.session())

                        server.received.drop(before).shouldBeEmpty()
                    }
                }
            }
        },
    )
