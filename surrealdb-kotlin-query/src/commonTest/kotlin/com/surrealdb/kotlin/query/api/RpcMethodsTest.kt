package com.surrealdb.kotlin.query.api

import com.surrealdb.kotlin.core.api.Credentials
import com.surrealdb.kotlin.core.api.Database
import com.surrealdb.kotlin.core.api.Namespace
import com.surrealdb.kotlin.core.api.Session
import com.surrealdb.kotlin.core.api.Surreal
import com.surrealdb.kotlin.core.api.data.RecordId
import com.surrealdb.kotlin.core.api.error.SurrealProtocolException
import com.surrealdb.kotlin.query.api.data.Table
import com.surrealdb.kotlin.query.api.query.People
import com.surrealdb.kotlin.query.api.query.ReturnMode
import com.surrealdb.kotlin.query.api.query.create
import com.surrealdb.kotlin.query.api.query.delete
import com.surrealdb.kotlin.query.api.query.insert
import com.surrealdb.kotlin.query.api.query.insertRelation
import com.surrealdb.kotlin.query.api.query.merge
import com.surrealdb.kotlin.query.api.query.patch
import com.surrealdb.kotlin.query.api.query.relate
import com.surrealdb.kotlin.query.api.query.run
import com.surrealdb.kotlin.query.api.query.select
import com.surrealdb.kotlin.query.api.query.surqlTemplate
import com.surrealdb.kotlin.query.api.query.update
import com.surrealdb.kotlin.query.api.query.upsert
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private val harnessJson = Json { ignoreUnknownKeys = true }

private suspend fun readBody(request: HttpRequestData): String =
    when (val body = request.body) {
        is OutgoingContent.ByteArrayContent -> body.bytes().decodeToString()
        else -> error("unsupported body type: ${body::class.simpleName}")
    }

private class RpcHarness {
    var lastMethod: String? = null
    var lastParams: JsonArray? = null
    var stubResult: String = queryEnvelope("null")

    val engine =
        MockEngine { request ->
            val parsed = harnessJson.parseToJsonElement(readBody(request)).jsonObject
            lastMethod = parsed["method"]?.jsonPrimitive?.content
            lastParams = parsed["params"]?.jsonArray
            respond(
                content = stubResult,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }

    val client =
        Surreal(
            Surreal.Config(
                url = "http://localhost:8000",
                autoConnect = false,
                httpClientFactory = { _ -> HttpClient(engine) },
            ),
        )

    lateinit var db: Session
        private set

    suspend fun open(): RpcHarness = apply { db = client.session() }

    fun lastSurql(): String = lastParams?.get(0)?.jsonPrimitive?.content ?: error("no SurrealQL in last params")

    fun paramCount(): Int = lastParams?.size ?: 0

    fun param(index: Int) = lastParams?.get(index)
}

private fun queryEnvelope(stub: String = "null") =
    """{"id":"1","result":[{"status":"OK","time":"1ms","result":$stub}]}"""

private suspend fun openRpcHarness() = RpcHarness().open()

private suspend fun builderHarness() = RpcHarness().apply { stubResult = queryEnvelope() }.open()

/**
 * Wire-format specs for every public RPC method: what method name and params reach the transport.
 *
 * Builder-style CRUD all compiles down to the `query` RPC, so those cases assert the SurrealQL
 * fragment and its bindings rather than a dedicated RPC name.
 */
class RpcMethodsTest :
    ShouldSpec(
        {
            context("server methods") {
                should("send ping with no params") {
                    runTest {
                        val h = openRpcHarness()

                        h.db.ping()

                        h.lastMethod shouldBe "ping"
                        h.paramCount() shouldBe 0
                    }
                }

                should("send version with no params and answer the server's build string") {
                    runTest {
                        val h = openRpcHarness()
                        h.stubResult = """{"id":"1","result":"surrealdb-3.2.4+20260803.93ab219"}"""

                        h.db.version() shouldBe "surrealdb-3.2.4+20260803.93ab219"

                        h.lastMethod shouldBe "version"
                        h.paramCount() shouldBe 0
                    }
                }

                should("refuse a version answer that is not a string, so a caller never reads null as a version") {
                    runTest {
                        val h = openRpcHarness()
                        h.stubResult = """{"id":"1","result":null}"""

                        shouldThrow<SurrealProtocolException> { h.db.version() }
                    }
                }

                should("answer true to ping once the server answered, since the RPC carries nothing else") {
                    runTest {
                        val h = openRpcHarness()

                        h.db.ping() shouldBe true
                    }
                }

                should("send namespace and database as two params, not one pair") {
                    runTest {
                        val h = openRpcHarness()

                        h.db.use(Namespace("ns1"), Database("db1"))

                        h.lastMethod shouldBe "use"
                        h.paramCount() shouldBe 2
                        h.param(0)?.jsonPrimitive?.content shouldBe "ns1"
                        h.param(1)?.jsonPrimitive?.content shouldBe "db1"
                    }
                }

                should("answer who-am-I through query, because there is no auth RPC") {
                    runTest {
                        val h = openRpcHarness()
                        h.stubResult = """{"id":"1","result":[{"status":"OK","result":{"id":"u:1"}}]}"""

                        h.db.whoami()

                        h.lastMethod shouldBe "query"
                        h.lastSurql() shouldBe "SELECT * FROM ONLY \$auth"
                    }
                }
            }

            context("auth methods") {
                should("send signup with the credentials object intact") {
                    runTest {
                        val h = openRpcHarness()

                        h.db.signup(Credentials.Raw(buildJsonObject { put("user", JsonPrimitive("u")) }))

                        h.lastMethod shouldBe "signup"
                        h
                            .param(0)
                            ?.jsonObject
                            ?.get("user")
                            ?.jsonPrimitive
                            ?.content shouldBe "u"
                    }
                }

                should("send signin with the credentials object intact") {
                    runTest {
                        val h = openRpcHarness()

                        h.db.signin(Credentials.Raw(buildJsonObject { put("user", JsonPrimitive("u")) }))

                        h.lastMethod shouldBe "signin"
                        h
                            .param(0)
                            ?.jsonObject
                            ?.get("user")
                            ?.jsonPrimitive
                            ?.content shouldBe "u"
                    }
                }

                should("send authenticate with the raw token string") {
                    runTest {
                        val h = openRpcHarness()

                        h.db.authenticate("jwt-here")

                        h.lastMethod shouldBe "authenticate"
                        h.param(0)?.jsonPrimitive?.content shouldBe "jwt-here"
                    }
                }

                should("send invalidate with no params") {
                    runTest {
                        val h = openRpcHarness()

                        h.db.invalidate()

                        h.lastMethod shouldBe "invalidate"
                        h.paramCount() shouldBe 0
                    }
                }

                should("send reset with no params") {
                    runTest {
                        val h = openRpcHarness()

                        h.db.reset()

                        h.lastMethod shouldBe "reset"
                        h.paramCount() shouldBe 0
                    }
                }
            }

            context("session variables") {
                should("send nothing for let or unset, since a variable travels with each query") {
                    runTest {
                        val h = openRpcHarness()

                        h.db.`let`("k", "v") shouldBe JsonNull
                        h.db.unset("k") shouldBe JsonNull

                        h.lastMethod shouldBe null
                    }
                }

                should("encode the value by its Kotlin type, so a variable is bound without assembling JSON") {
                    runTest {
                        val h = openRpcHarness()
                        h.db.`let`("k", 18)

                        h.db.query(surqlTemplate { "RETURN \$k" })

                        h.param(1)?.jsonObject?.get("k") shouldBe JsonPrimitive(18)
                    }
                }

                should("stay on the session that bound them") {
                    runTest {
                        val h = openRpcHarness()
                        h.db.`let`("k", "v")

                        h.client.session().query(surqlTemplate { "SELECT 1" })

                        h.paramCount() shouldBe 1
                    }
                }

                should("carry a bound variable on every later query") {
                    runTest {
                        val h = openRpcHarness()
                        h.db.`let`("tb", "person")

                        h.db.query(surqlTemplate { "SELECT * FROM type::table(\$tb)" })

                        h.lastMethod shouldBe "query"
                        h
                            .param(1)
                            ?.jsonObject
                            ?.get("tb")
                            ?.jsonPrimitive
                            ?.content shouldBe "person"
                    }
                }

                should("let a query binding win over the session variable of the same name") {
                    runTest {
                        val h = openRpcHarness()
                        h.db.`let`("_0", "session")

                        h.db.query(surqlTemplate { "SELECT type::table(${bind("query")})" })

                        h
                            .param(1)
                            ?.jsonObject
                            ?.get("_0")
                            ?.jsonPrimitive
                            ?.content shouldBe "query"
                    }
                }

                should("stop carrying a variable once it is unset") {
                    runTest {
                        val h = openRpcHarness()
                        h.db.`let`("tb", "person")
                        h.db.unset("tb")

                        h.db.query(surqlTemplate { "SELECT 1" })

                        h.paramCount() shouldBe 1
                    }
                }
            }

            context("query") {
                should("omit the vars param when the caller passed none") {
                    runTest {
                        val h = openRpcHarness()

                        h.db.query(surqlTemplate { "SELECT 1" })

                        h.lastMethod shouldBe "query"
                        h.paramCount() shouldBe 1
                        h.param(0)?.jsonPrimitive?.content shouldBe "SELECT 1"
                    }
                }

                should("send bindings as a second param, so they are never inlined into the SQL") {
                    runTest {
                        val h = openRpcHarness()

                        h.db.query(surqlTemplate { "SELECT type::table(${bind("person")})" })

                        h.lastMethod shouldBe "query"
                        h.paramCount() shouldBe 2
                        h
                            .param(1)
                            ?.jsonObject
                            ?.get("_0")
                            ?.jsonPrimitive
                            ?.content shouldBe "person"
                    }
                }
            }

            context("builder CRUD compiles to the query RPC") {
                should("bind the table name rather than inline it, so it cannot be injected") {
                    runTest {
                        val h = builderHarness()

                        h.db.select(Table("person")).await()

                        h.lastMethod shouldBe "query"
                        h.lastSurql() shouldStartWith "SELECT * FROM type::table("
                        h
                            .param(1)
                            ?.jsonObject
                            ?.values
                            ?.firstOrNull()
                            ?.jsonPrimitive
                            ?.content shouldBe "person"
                    }
                }

                should("render a where clause into the statement") {
                    runTest {
                        val h = builderHarness()

                        h.db
                            .select(People)
                            .where { age eq 30 }
                            .await()

                        h.lastSurql() shouldContain "WHERE"
                        h.lastSurql() shouldContain "age"
                    }
                }

                should("compile create to CREATE ONLY with a bound CONTENT") {
                    runTest {
                        val h = builderHarness()

                        h.db
                            .create(RecordId("person", "1"))
                            .content(buildJsonObject { put("name", JsonPrimitive("Ada")) })
                            .await()

                        h.lastSurql() shouldStartWith "CREATE ONLY type::record("
                        h.lastSurql() shouldContain " CONTENT "
                    }
                }

                should("compile update to UPDATE ONLY") {
                    runTest {
                        val h = builderHarness()

                        h.db
                            .update(RecordId("person", "1"))
                            .content(buildJsonObject { put("name", JsonPrimitive("New")) })
                            .await()

                        h.lastSurql() shouldStartWith "UPDATE ONLY type::record("
                    }
                }

                should("compile upsert to UPSERT ONLY") {
                    runTest {
                        val h = builderHarness()

                        h.db
                            .upsert(RecordId("person", "1"))
                            .content(buildJsonObject { put("name", JsonPrimitive("X")) })
                            .await()

                        h.lastSurql() shouldStartWith "UPSERT ONLY type::record("
                    }
                }

                should("compile merge to UPDATE ONLY MERGE, not a dedicated merge RPC") {
                    runTest {
                        val h = builderHarness()

                        h.db
                            .merge(RecordId("person", "1"), buildJsonObject { put("active", JsonPrimitive(true)) })
                            .await()

                        h.lastSurql() shouldStartWith "UPDATE ONLY type::record("
                        h.lastSurql() shouldContain " MERGE "
                    }
                }

                should("compile patch to UPDATE ONLY PATCH") {
                    runTest {
                        val h = builderHarness()

                        h.db
                            .patch(RecordId("person", "1"), buildJsonObject { put("op", JsonPrimitive("replace")) })
                            .await()

                        h.lastSurql() shouldStartWith "UPDATE ONLY type::record("
                        h.lastSurql() shouldContain " PATCH "
                    }
                }

                should("append the RETURN clause a patch's returnMode names") {
                    runTest {
                        val h = builderHarness()

                        h.db
                            .patch(RecordId("person", "1"), buildJsonObject {})
                            .returnMode(ReturnMode.Diff)
                            .await()

                        h.lastSurql() shouldEndWith " RETURN DIFF"
                    }
                }

                should("compile delete to DELETE ONLY") {
                    runTest {
                        val h = builderHarness()

                        h.db.delete(RecordId("person", "1")).await()

                        h.lastSurql() shouldStartWith "DELETE ONLY type::record("
                        h.lastSurql() shouldEndWith " RETURN BEFORE"
                    }
                }

                should("leave a delete's return mode to the caller") {
                    runTest {
                        val h = builderHarness()

                        h.db
                            .delete(RecordId("person", "1"))
                            .returnMode(ReturnMode.None)
                            .await()

                        h.lastSurql() shouldEndWith " RETURN NONE"
                    }
                }
            }

            context("graph") {
                should("compile relate to a RELATE arrow chain") {
                    runTest {
                        val h = builderHarness()

                        h.db.relate(RecordId("person", "a"), Table("likes"), RecordId("person", "b")).await()

                        h.lastSurql() shouldStartWith "RELATE "
                        h.lastSurql() shouldContain "->"
                    }
                }

                should("compile insert to INSERT INTO with the data bound") {
                    runTest {
                        val h = builderHarness()

                        h.db.insert(Table("person"), buildJsonObject { put("name", JsonPrimitive("A")) }).await()

                        h.lastSurql() shouldStartWith "INSERT INTO $"
                    }
                }

                should("compile insertRelation to INSERT RELATION INTO") {
                    runTest {
                        val h = builderHarness()

                        h.db
                            .insertRelation(Table("likes"), buildJsonObject { put("in", JsonPrimitive("p:a")) })
                            .await()

                        h.lastSurql() shouldStartWith "INSERT RELATION INTO $"
                    }
                }

                should("compile run to a function call with bound args") {
                    runTest {
                        val h = builderHarness()

                        h.db
                            .run("fn::greet")
                            .args("world")
                            .await()

                        h.lastMethod shouldBe "query"
                        h.lastSurql() shouldStartWith "fn::greet("
                    }
                }

                should("emit the angle-bracket form when a function version is named") {
                    runTest {
                        val h = builderHarness()

                        h.db
                            .run("fn::greet")
                            .version("1.0")
                            .args("world")
                            .await()

                        h.lastSurql() shouldStartWith "fn::greet<1.0>("
                    }
                }
            }

            context("result propagation") {
                should("hand back JsonNull rather than null, so callers need no null check") {
                    runTest {
                        val h = openRpcHarness()
                        h.stubResult = """{"id":"1","result":null}"""

                        h.db.invalidate().shouldBeInstanceOf<JsonNull>()
                    }
                }

                should("hand back a complex result verbatim, without reshaping it") {
                    runTest {
                        val h = openRpcHarness()
                        h.stubResult = """{"id":"1","result":[{"a":1},{"b":2}]}"""

                        h.db.invalidate().jsonArray shouldHaveSize 2
                    }
                }

                should("tolerate a response with no id, which live-capable servers may send") {
                    runTest {
                        val h = openRpcHarness()
                        h.stubResult = """{"result":{"ok":true}}"""

                        h.db
                            .invalidate()
                            .jsonObject["ok"]
                            ?.jsonPrimitive
                            ?.content shouldBe "true"
                    }
                }
            }
        },
    )
