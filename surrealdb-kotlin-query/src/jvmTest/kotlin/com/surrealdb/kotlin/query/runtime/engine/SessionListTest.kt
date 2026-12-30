package com.surrealdb.kotlin.query.runtime.engine

import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe

class SessionListTest :
    ShouldSpec(
        {
            context("Surreal.sessions") {
                should("ask for the connection as a whole, without a session or a token") {
                    withServer { server, client, _ ->
                        client.sessions().shouldBeEmpty()

                        server.received.map { it.method() } shouldBe listOf("version", "sessions")
                        server.received.last().session() shouldBe ""
                    }
                }

                should("list a session from its first request until it is closed") {
                    withServer { _, client, db ->
                        val other = client.session()
                        listOf(db, other).forEach { it.ping() }
                        client.session()

                        client.sessions() shouldBe setOf(db.id, other.id)
                        client.closeSession(other)
                        client.sessions() shouldBe setOf(db.id)
                    }
                }

                should("list the same ones after a reconnect, by waiting until they are restored") {
                    withServer { server, client, db ->
                        val sessions = listOf(db) + List(20) { client.session() }
                        sessions.forEach { it.ping() }
                        server.connections.receive()

                        server.dropConnection()
                        server.connections.receive()

                        client.sessions() shouldBe sessions.map { it.id }.toSet()
                    }
                }
            }
        },
    )
