package com.surrealdb.kotlin.core.api

import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

private const val YEAR_2100 = 4_102_444_800
private const val LONG_AGO = 1L

@OptIn(ExperimentalEncodingApi::class)
private fun jwt(exp: Long): String {
    fun part(text: String) = Base64.UrlSafe.encode(text.encodeToByteArray()).trimEnd('=')
    return "${part("""{"alg":"HS256"}""")}.${part("""{"exp":$exp}""")}.${part("sig")}"
}

private fun pair(
    access: String,
    refresh: String,
) = buildJsonObject {
    put("access", access)
    put("refresh", refresh)
}

private data class Call(
    val method: String,
    val params: JsonArray,
    val authorization: String?,
)

private fun clientAnswering(answer: (Call) -> JsonElement?): Surreal {
    val engine =
        MockEngine { request ->
            val body = (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
            val rpc = Json.parseToJsonElement(body).jsonObject
            val call =
                Call(
                    method = rpc.getValue("method").jsonPrimitive.content,
                    params = rpc["params"]?.jsonArray ?: JsonArray(emptyList()),
                    authorization = request.headers[HttpHeaders.Authorization],
                )
            val result = if (call.method == "version") JsonPrimitive("surrealdb-3.2.4") else answer(call)
            respond(
                content =
                    if (result != null) {
                        """{"id":"1","result":$result}"""
                    } else {
                        """{"id":"1","error":{"code":-32000,"message":"${call.method} refused"}}"""
                    },
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }
    return Surreal(
        Surreal.Config(
            url = "http://localhost:8000",
            autoConnect = false,
            httpClientFactory = { _ -> HttpClient(engine) },
        ),
    )
}

private suspend fun <T> inRealTime(block: suspend () -> T): T =
    withContext(Dispatchers.Default) { withTimeout(5_000) { block() } }

private suspend fun Session.heldRefreshToken(): String? {
    var held: String? = null
    controller.update(sessionId) { held = refreshToken }
    return held
}

private val ROOT = Credentials.RootUser("root", "root")

class TokenRenewalTest :
    ShouldSpec(
        {
            context("a session whose access token has expired") {
                should("exchange the pair over the refresh RPC, without the token the server would refuse") {
                    runTest {
                        val expired = jwt(LONG_AGO)
                        val renewed = jwt(YEAR_2100)
                        val sent = CompletableDeferred<Call>()
                        val client =
                            clientAnswering { call ->
                                when (call.method) {
                                    "signin" -> pair(expired, "r1")
                                    "refresh" -> pair(renewed, "r2").also { sent.complete(call) }
                                    else -> JsonNull
                                }
                            }
                        val db = client.session()

                        db.signin(ROOT)

                        val refresh = inRealTime { sent.await() }
                        refresh.params.single() shouldBe pair(expired, "r1")
                        refresh.authorization.shouldBeNull()
                        inRealTime { while (db.accessToken() != renewed) delay(10) }
                        client.close()
                    }
                }

                should("publish a renewal the server refuses, rather than leave the token to expire in silence") {
                    runTest {
                        val client =
                            clientAnswering { call ->
                                if (call.method ==
                                    "signin"
                                ) {
                                    pair(jwt(LONG_AGO), "spent")
                                } else {
                                    null
                                }
                            }

                        client.session().signin(ROOT)

                        val event = inRealTime { client.connectionEvents.first { it is ConnectionEvent.Error } }
                        event.shouldBeInstanceOf<ConnectionEvent.Error>().cause.message shouldBe "refresh refused"
                        client.close()
                    }
                }

                should("publish a renewal that answers without a token") {
                    runTest {
                        val client =
                            clientAnswering { call ->
                                if (call.method == "signin") pair(jwt(LONG_AGO), "r1") else JsonObject(emptyMap())
                            }

                        client.session().signin(ROOT)

                        val event = inRealTime { client.connectionEvents.first { it is ConnectionEvent.Error } }
                        event.shouldBeInstanceOf<ConnectionEvent.Error>().cause.message shouldBe
                            "refresh did not return a token"
                        client.close()
                    }
                }
            }

            context("a session that signs in as someone else") {
                val someone = jwt(YEAR_2100)
                val someoneElse = jwt(YEAR_2100 + 1)

                should(
                    "forget the first user's refresh token, which the server refuses beside another's access token",
                ) {
                    runTest {
                        val answers = ArrayDeque(listOf(pair(someone, "r1"), JsonPrimitive(someoneElse)))
                        val client = clientAnswering { answers.removeFirst() }
                        val db = client.session()
                        db.signin(ROOT)
                        db.heldRefreshToken() shouldBe "r1"

                        db.signin(ROOT)

                        db.accessToken() shouldBe someoneElse
                        db.heldRefreshToken().shouldBeNull()
                        client.close()
                    }
                }

                should("forget it when the other token comes from authenticate") {
                    runTest {
                        val answers = ArrayDeque(listOf(pair(someone, "r1"), JsonNull))
                        val client = clientAnswering { answers.removeFirst() }
                        val db = client.session()
                        db.signin(ROOT)

                        db.authenticate(someoneElse)

                        db.heldRefreshToken().shouldBeNull()
                        client.close()
                    }
                }
            }
        },
    )
