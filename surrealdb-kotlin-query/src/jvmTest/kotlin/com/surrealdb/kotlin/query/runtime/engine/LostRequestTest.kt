package com.surrealdb.kotlin.query.runtime.engine

import com.surrealdb.kotlin.core.api.Database
import com.surrealdb.kotlin.core.api.Namespace
import com.surrealdb.kotlin.core.api.error.SurrealTransportException
import com.surrealdb.kotlin.query.api.query.surql
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout

private const val TOKEN = "h.eyJJRCI6ImEifQ.s"

class LostRequestTest :
    ShouldSpec(
        {
            context("a request whose socket closes before the answer") {
                should("be sent again after its session's token and pair, not as an anonymous request") {
                    withServer { server, _, db ->
                        db.authenticate(TOKEN)
                        db.use(Namespace("n"), Database("d"))
                        server.connections.receive()
                        server.unansweredMethod = "query"
                        val query = async(Dispatchers.IO) { db.query(surql("RETURN 1")) }
                        awaiting { server.received.any { it.method() == "query" } }
                        val beforeDrop = server.received.size

                        server.unansweredMethod = null
                        server.dropConnection()

                        withTimeout(PATIENCE_MILLIS) { query.await() }
                        server.received.drop(beforeDrop).map { it.method() }.shouldContainExactly(
                            "version",
                            "attach",
                            "authenticate",
                            "use",
                            "query",
                        )
                    }
                }

                should("be sent once more for each socket that closes on it") {
                    withServer { server, _, db ->
                        server.unansweredMethod = "ping"
                        val ping = async(Dispatchers.IO) { db.ping() }
                        repeat(3) { drops ->
                            awaiting { server.received.count { it.method() == "ping" } == drops + 1 }
                            if (drops == 2) server.unansweredMethod = null
                            server.dropConnection()
                        }

                        withTimeout(PATIENCE_MILLIS) { ping.await() } shouldBe true
                        server.received.count { it.method() == "ping" } shouldBe 4
                    }
                }

                should("fail with the reason the socket closed when the client does not reconnect") {
                    withServer(reconnects = false) { server, _, db ->
                        server.unansweredMethod = "ping"
                        supervisorScope {
                            val ping = async(Dispatchers.IO) { db.ping() }
                            awaiting { server.received.any { it.method() == "ping" } }

                            server.dropConnection()

                            shouldThrow<SurrealTransportException> {
                                withTimeout(PATIENCE_MILLIS) { ping.await() }
                            }.message shouldBe "WebSocket terminated"
                            shouldThrow<SurrealTransportException> { db.ping() }.message shouldBe "WebSocket terminated"
                        }
                    }
                }
            }

            context("a live query whose restart is cut off by another closed socket") {
                should("be restarted on the socket after that one, rather than end") {
                    withServer { server, client, db ->
                        val subscription = db.live("book")
                        server.unansweredMethod = "live"
                        server.dropConnection()
                        awaiting { server.issued.size == 2 }

                        server.unansweredMethod = null
                        server.dropConnection()
                        awaiting { server.issued.size == 3 }

                        client.activeLiveQueries.value shouldContain subscription.id
                    }
                }
            }
        },
    )
