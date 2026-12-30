package com.surrealdb.kotlin.query.runtime.engine

import com.surrealdb.kotlin.core.api.IsolationLevel
import com.surrealdb.kotlin.core.api.beginTransaction
import com.surrealdb.kotlin.core.api.error.SurrealFeatureNotSupportedException
import com.surrealdb.kotlin.core.api.error.SurrealQueryException
import com.surrealdb.kotlin.core.api.transaction
import com.surrealdb.kotlin.query.api.query.surql
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

private const val SERIALIZABLE_REFUSED =
    "The isolation level SERIALIZABLE is not available on this datastore; it offers SNAPSHOT"

private fun answer(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject

private fun FakeSurrealServer.sent(method: String): List<JsonObject> = received.filter { it.method() == method }

class TransactionOptionsTest :
    ShouldSpec(
        {
            context("the params of begin") {
                listOf(
                    Triple(false, null, null),
                    Triple(true, null, """[{"read_only":{}}]"""),
                    Triple(false, IsolationLevel.Snapshot, """[{"isolation":"snapshot"}]"""),
                    Triple(false, IsolationLevel.Serializable, """[{"isolation":"serializable"}]"""),
                    Triple(true, IsolationLevel.Serializable, """[{"read_only":{},"isolation":"serializable"}]"""),
                ).forEach { (readOnly, isolation, params) ->
                    should("be ${params ?: "absent"} for readOnly = $readOnly and isolation = $isolation") {
                        withServer { server, _, db ->
                            db.beginTransaction(readOnly, isolation)

                            server.sent("begin").single()["params"] shouldBe params?.let(Json::parseToJsonElement)
                        }
                    }
                }
            }

            context("a transaction begun with options") {
                should("run and commit under the id inside the answer, which is an object and not the id alone") {
                    withServer { server, _, db ->
                        server.scripted["begin"] =
                            answer(
                                """{"result":{"id":"txn-options","isolation":"snapshot","snapshot":{"stale":false}}}""",
                            )

                        db.transaction(readOnly = true) { query(surql("SELECT * FROM book")) }

                        server.sent("query").single()["txn"] shouldBe JsonPrimitive("txn-options")
                        server.sent("commit").single()["params"] shouldBe Json.parseToJsonElement("""["txn-options"]""")
                    }
                }

                should("fail with the server's own error when its store does not offer the level") {
                    withServer { server, _, db ->
                        server.scripted["begin"] =
                            answer(
                                """{"error":{"code":-32000,"kind":"Query","details":null,"message":"$SERIALIZABLE_REFUSED"}}""",
                            )

                        val refused =
                            shouldThrow<SurrealQueryException> {
                                db.transaction(isolation = IsolationLevel.Serializable) {}
                            }

                        refused.message shouldBe SERIALIZABLE_REFUSED
                        refused.code shouldBe -32000
                        refused.isTransactionConflict shouldBe false
                    }
                }
            }

            context("a 3.x server, which ignores the options and begins a writable transaction") {
                should("not be sent begin with any of them") {
                    withServer { server, _, db ->
                        server.scripted["version"] = answer("""{"result":"surrealdb-3.2.4"}""")

                        listOf(true to null, false to IsolationLevel.Snapshot, true to IsolationLevel.Serializable)
                            .forEach { (readOnly, isolation) ->
                                shouldThrow<SurrealFeatureNotSupportedException> {
                                    db.beginTransaction(readOnly, isolation)
                                }.message!! shouldContain "TransactionOptions needs SurrealDB 4.0.0 or later"
                            }

                        server.sent("begin") shouldBe emptyList()
                    }
                }

                should("still begin a transaction without options") {
                    withServer { server, _, db ->
                        server.scripted["version"] = answer("""{"result":"surrealdb-3.2.4"}""")

                        db.beginTransaction(readOnly = false).txnId shouldNotBe ""

                        server.sent("begin").size shouldBe 1
                    }
                }

                should("have that transaction cancelled when it hid its version, so nothing is written in it") {
                    withServer { server, _, db ->
                        server.scripted["version"] =
                            answer("""{"error":{"code":-32602,"message":"Method not allowed","kind":"NotAllowed"}}""")
                        server.scripted["begin"] = answer("""{"result":"txn-writable"}""")
                        var ran = false

                        shouldThrow<SurrealFeatureNotSupportedException> {
                            db.transaction(readOnly = true) { ran = true }
                        }.message!! shouldContain "ignored the transaction's options"

                        ran shouldBe false
                        server.sent("cancel").single()["params"] shouldBe
                            Json.parseToJsonElement("""["txn-writable"]""")
                    }
                }
            }
        },
    )
