package com.surrealdb.kotlin.query.runtime.engine

import com.surrealdb.kotlin.core.api.Database
import com.surrealdb.kotlin.core.api.Namespace
import com.surrealdb.kotlin.core.api.beginTransaction
import com.surrealdb.kotlin.core.api.error.SurrealTransportException
import com.surrealdb.kotlin.query.api.query.surql
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.async
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

private const val NAMESPACE_TOKEN = "h.eyJOUyI6Im4ifQ.s"

private fun sqlAnswer(
    tag: String,
    status: String = "idle",
): JsonObject =
    Json
        .parseToJsonElement(
            """{"result":{"statements":[{"columns":[],"command":{"tag":"$tag","rows_affected":null},"rows":[],
                "status":"OK"}],"transaction":{"status":"$status"}}}""",
        ).jsonObject

private fun FakeSurrealServer.sent(method: String): List<JsonObject> = received.filter { it.method() == method }

private fun FakeSurrealServer.uses(): List<JsonElement?> = sent("use").map { it["params"] }

private suspend fun FakeSurrealServer.reconnected() {
    connections.receive()
    dropConnection()
    connections.receive()
}

class SqlSessionTest :
    ShouldSpec(
        {
            context("a MySQL USE, which moves the server session to another database") {
                should("be followed by the session's own database before the next request") {
                    withServer { server, _, db ->
                        db.use(Namespace("n"), Database("d"))
                        db.ping()
                        server.scripted["mysql"] = sqlAnswer("USE")
                        val before = server.uses().size

                        db.mysql("USE other")
                        db.query(surql("RETURN 1"))

                        server.uses().drop(before) shouldBe listOf(Json.parseToJsonElement("""["n","d"]"""))
                    }
                }

                should("be followed by the scope of the token when the session never chose a database") {
                    withServer { server, _, db ->
                        db.authenticate(NAMESPACE_TOKEN)
                        server.scripted["mysql"] = sqlAnswer("USE")

                        db.mysql("USE other")
                        repeat(2) { db.query(surql("RETURN 1")) }

                        server.uses() shouldBe listOf(Json.parseToJsonElement("""["n",null]"""))
                    }
                }

                should("cost nothing when the statement was another one") {
                    withServer { server, _, db ->
                        db.use(Namespace("n"), Database("d"))
                        db.ping()
                        server.scripted["mysql"] = sqlAnswer("SELECT")
                        val before = server.uses().size

                        db.mysql("SELECT 1")
                        db.query(surql("RETURN 1"))

                        server.uses().size shouldBe before
                    }
                }
            }

            context("a SQL BEGIN whose connection drops") {
                should("fail the next SQL call once and send nothing, because it would commit on its own") {
                    withServer { server, _, db ->
                        server.scripted["pgsql"] = sqlAnswer("BEGIN", status = "active")
                        db.pgsql("BEGIN")

                        server.reconnected()

                        shouldThrow<SurrealTransportException> { db.pgsql("INSERT INTO t (id) VALUES (1)") }
                            .message!! shouldContain "Start again from BEGIN"
                        server.sent("pgsql").size shouldBe 1

                        db.pgsql("BEGIN")
                        server.sent("pgsql").size shouldBe 2
                    }
                }

                should("not resend a statement that was in flight inside it") {
                    withServer { server, _, db ->
                        server.scripted["mysql"] = sqlAnswer("BEGIN", status = "active")
                        db.mysql("BEGIN")
                        server.unansweredMethod = "mysql"
                        server.connections.receive()

                        val insert = async { runCatching { db.mysql("INSERT INTO t (id) VALUES (1)") } }
                        awaiting { server.sent("mysql").size == 2 }
                        server.dropConnection()

                        (insert.await().exceptionOrNull() is SurrealTransportException) shouldBe true
                        server.sent("mysql").size shouldBe 2
                    }
                }

                should("leave the next SQL call alone when it had ended before") {
                    withServer { server, _, db ->
                        server.scripted["pgsql"] = sqlAnswer("BEGIN", status = "active")
                        db.pgsql("BEGIN")
                        server.scripted["pgsql"] = sqlAnswer("COMMIT")
                        db.pgsql("COMMIT")

                        server.reconnected()
                        db.pgsql("SELECT 1")

                        server.sent("pgsql").size shouldBe 3
                    }
                }

                should(
                    "still fail the next SQL call after one inside a driver transaction, which always reports idle",
                ) {
                    withServer { server, _, db ->
                        server.scripted["pgsql"] = sqlAnswer("BEGIN", status = "active")
                        db.pgsql("BEGIN")
                        server.scripted["pgsql"] = sqlAnswer("SELECT 1")
                        db.beginTransaction().pgsql("SELECT 1")

                        server.reconnected()

                        shouldThrow<SurrealTransportException> { db.pgsql("COMMIT") }
                    }
                }

                should("be forgotten by a reset, which ends it on the server") {
                    withServer { server, _, db ->
                        server.scripted["pgsql"] = sqlAnswer("BEGIN", status = "active")
                        db.pgsql("BEGIN")
                        db.reset()

                        server.reconnected()
                        db.pgsql("SELECT 1")

                        server.sent("pgsql").size shouldBe 2
                    }
                }
            }

            context("the calls of a transaction") {
                should("carry its id, for SQL and for a traced query") {
                    withServer { server, _, db ->
                        server.scripted["pgsql"] = sqlAnswer("SELECT 1")
                        server.scripted["mysql"] = sqlAnswer("SELECT")
                        val transaction = db.beginTransaction()

                        transaction.pgsql("SELECT 1")
                        transaction.mysql("SELECT 1")
                        transaction.queryTraced(surql("RETURN 1"))

                        listOf("pgsql", "mysql", "query").map { server.sent(it).single()["txn"] } shouldBe
                            List(3) { JsonPrimitive(transaction.txnId) }
                    }
                }
            }
        },
    )
