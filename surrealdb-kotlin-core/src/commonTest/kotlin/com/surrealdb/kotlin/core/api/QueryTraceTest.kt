package com.surrealdb.kotlin.core.api

import com.surrealdb.kotlin.core.api.data.RecordId
import com.surrealdb.kotlin.core.api.error.SurrealFeatureNotSupportedException
import com.surrealdb.kotlin.core.api.error.SurrealRpcException
import com.surrealdb.kotlin.core.api.query.BoundQuery
import com.surrealdb.kotlin.core.api.query.QueryTrace
import com.surrealdb.kotlin.core.api.query.TraceKind
import com.surrealdb.kotlin.core.api.query.TraceLink
import com.surrealdb.kotlin.core.api.query.TraceReference
import com.surrealdb.kotlin.core.api.query.TraceRelation
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive

private val QUERY = BoundQuery().appendLiteral("SELECT ->wrote->post AS posts FROM person")

private fun statement(trace: String?) =
    """{"result":[{"posts":["post:1"]}],"status":"OK","time":"1ms","type":null${trace?.let {
        ",\"trace\":$it"
    }.orEmpty()}}"""

private suspend fun traceOf(trace: String?): QueryTrace =
    ScriptedServer("[${statement(trace)}]")
        .session()
        .queryTraced(QUERY)
        .single()
        .trace

private fun id(text: String) = RecordId.parse(text)

class QueryTraceTest :
    ShouldSpec(
        {
            context("the params of a traced query") {
                should("ask for every kind, with null where there are no variables") {
                    runTest {
                        val server = ScriptedServer("[${statement(null)}]")

                        server.session().queryTraced(QUERY)

                        server.lastParams shouldBe
                            json("""["${QUERY.surql}",null,{"trace":["relations","references","links"]}]""")
                    }
                }

                should("ask for the kinds named, beside the bindings") {
                    runTest {
                        val server = ScriptedServer("[${statement(null)}]")
                        val adults =
                            BoundQuery().appendLiteral("SELECT * FROM person WHERE age > ").bind(JsonPrimitive(18))

                        server.session().queryTraced(adults, setOf(TraceKind.Links))

                        server.lastParams shouldBe json("""["${adults.surql}",{"_0":18},{"trace":["links"]}]""")
                    }
                }

                should("leave a plain query as it was, because 3.x refuses a third param") {
                    runTest {
                        val server = ScriptedServer("[${statement(null)}]")

                        server.session().query(QUERY)

                        server.lastParams shouldBe json("""["${QUERY.surql}"]""")
                    }
                }

                should("be refused without a kind") {
                    runTest {
                        val server = ScriptedServer("[]")

                        shouldThrow<IllegalArgumentException> { server.session().queryTraced(QUERY, emptySet()) }

                        server.methods.shouldBeEmpty()
                    }
                }
            }

            context("a statement's trace") {
                should("hold the relations, references and links by name") {
                    runTest {
                        traceOf(
                            """{"relations":[["person:ann","wrote:w1","post:1"]],
                                "references":[["comment:c","post:1"]],
                                "links":[["post:1","author","person:ann"]]}""",
                        ) shouldBe
                            QueryTrace(
                                relations = listOf(TraceRelation(id("person:ann"), id("wrote:w1"), id("post:1"))),
                                references = listOf(TraceReference(id("comment:c"), id("post:1"))),
                                links = listOf(TraceLink(id("post:1"), "author", id("person:ann"))),
                            )
                    }
                }

                should("be empty for a statement that reported nothing") {
                    runTest { traceOf(null) shouldBe QueryTrace() }
                }

                should("say when it is partial and which kinds the server cut short") {
                    runTest {
                        traceOf("""{"partial":true,"truncated":["relations","variables"]}""") shouldBe
                            QueryTrace(partial = true, truncated = setOf(TraceKind.Relations))
                    }
                }

                should("have a null end where the server leaves it out") {
                    runTest {
                        traceOf("""{"relations":[[null,"wrote:w1","post:1"]]}""").relations shouldBe
                            listOf(TraceRelation(null, id("wrote:w1"), id("post:1")))
                    }
                }
            }

            context("a query of several statements") {
                should("keep the rows and the trace of each apart") {
                    runTest {
                        val links = """{"links":[["post:1","author","person:ann"]]}"""
                        val statements =
                            ScriptedServer("[${statement(links)},${statement(null)}]").session().queryTraced(QUERY)

                        statements.map { it.rows.size to it.trace.links.size } shouldBe listOf(1 to 1, 1 to 0)
                    }
                }

                should("throw when one of them failed, as query does") {
                    runTest {
                        val thrown = """{"kind":"Thrown","result":"An error occurred: no","status":"ERR"}"""
                        val db = ScriptedServer("[${statement(null)},$thrown]").session()

                        shouldThrow<SurrealRpcException> { db.queryTraced(QUERY) }
                            .message shouldBe "An error occurred: no"
                    }
                }
            }

            context("a 3.x server") {
                should("not be sent a traced query") {
                    runTest {
                        val server = ScriptedServer("[]", version = "3.3.4")

                        shouldThrow<SurrealFeatureNotSupportedException> { server.session().queryTraced(QUERY) }

                        server.methods shouldBe listOf("version")
                    }
                }
            }
        },
    )
