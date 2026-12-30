package com.surrealdb.kotlin.memory

import com.surrealdb.kotlin.memory.model.MemoryCategory
import com.surrealdb.kotlin.memory.model.PageMeta
import com.surrealdb.kotlin.memory.model.ResultKind
import com.surrealdb.kotlin.memory.model.Tier
import com.surrealdb.kotlin.memory.model.TierCountsJson
import com.surrealdb.kotlin.memory.model.Triple
import com.surrealdb.kotlin.memory.model.TripleEntity
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private fun memoryAnswering(
    body: String,
    requests: MutableList<HttpRequestData> = mutableListOf(),
): AgentMemory =
    AgentMemory(
        "ctx",
        "sk",
        "https://api.memory.dev",
        httpClient =
            HttpClient(
                MockEngine { request ->
                    requests += request
                    respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                },
            ),
    )

class AgentMemoryWireTest :
    ShouldSpec(
        {
            context("a list the server wraps in an object with its page") {
                val page = """"page":{"hasMore":false}"""

                should("read principals") {
                    runTest {
                        val memory =
                            memoryAnswering(
                                """{"principals":[{"displayName":"Bot","id":"bot","kind":"agent"}],$page}""",
                            )

                        memory.principals.list().map { it.id } shouldBe listOf("bot")
                    }
                }

                should("read an empty list of scopes") {
                    runTest {
                        memoryAnswering("""{"scopes":[],$page}""").scopes.list() shouldBe emptyList()
                    }
                }

                should("read an empty list of keys") {
                    runTest {
                        memoryAnswering("""{"keys":[],$page}""").keys.list() shouldBe emptyList()
                    }
                }
            }

            context("DocumentsNamespace.list") {
                should("name its parameters as the server does, which ignores the ones it does not know") {
                    runTest {
                        val requests = mutableListOf<HttpRequestData>()

                        memoryAnswering("""{"documents":[]}""", requests)
                            .documents
                            .list(mimeType = "application/pdf", pageSize = 5)

                        val parameters = requests.single().url.parameters
                        parameters["mimeType"] shouldBe "application/pdf"
                        parameters["pageSize"] shouldBe "5"
                    }
                }

                should("give the cursor of the next page") {
                    runTest {
                        val memory = memoryAnswering("""{"documents":[],"page":{"hasMore":true,"nextCursor":"c2"}}""")

                        memory.documents.list().page shouldBe PageMeta(hasMore = true, nextCursor = "c2")
                    }
                }
            }

            context("names on the wire") {
                val json = defaultAgentMemoryJson

                should("send a triple's category as memory_category") {
                    val triple =
                        Triple(
                            TripleEntity("Ada", "person"),
                            "likes",
                            "tea",
                            memoryCategory = MemoryCategory.IDENTITY,
                        )

                    val sent = json.encodeToJsonElement(Triple.serializer(), triple).jsonObject

                    sent.getValue("memory_category").jsonPrimitive.content shouldBe "identity"
                }

                should("read the escalated tier and its count") {
                    json.decodeFromString(Tier.serializer(), "\"escalated\"") shouldBe Tier.ESCALATED
                    json.decodeFromString(TierCountsJson.serializer(), """{"escalated":3}""").escalated shouldBe 3
                }

                should("read action and turn results") {
                    json.decodeFromString(ResultKind.serializer(), "\"action\"") shouldBe ResultKind.ACTION
                    json.decodeFromString(ResultKind.serializer(), "\"turn\"") shouldBe ResultKind.TURN
                }
            }

            context("an answer the client cannot use") {
                listOf(409, 415).forEach { status ->
                    should("report HTTP $status as AgentMemoryHttpException, since the server did not fail") {
                        errorFromResponse(status, null, emptyMap()).shouldBeInstanceOf<AgentMemoryHttpException>()
                    }
                }

                should("report HTTP 503 as AgentMemoryServerException") {
                    errorFromResponse(503, null, emptyMap()).shouldBeInstanceOf<AgentMemoryServerException>()
                }

                listOf("an unexpected body" to """{"unexpected":true}""", "no body" to "").forEach { (what, body) ->
                    should("report $what as AgentMemoryTransportException") {
                        runTest {
                            shouldThrow<AgentMemoryTransportException> { memoryAnswering(body).documents.get("doc:1") }
                        }
                    }
                }
            }
        },
    )
