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
import kotlin.time.Clock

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

private fun clientAnswering(answer: suspend (Call) -> JsonElement?): Surreal {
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

private fun soon() = Clock.System.now().epochSeconds + 2

private class SharedRenewal(
    refused: Boolean = false,
    beforeSignOutIsAnswered: suspend SharedRenewal.() -> Unit = {},
) {
    val renewed = jwt(YEAR_2100)
    val refreshes = mutableListOf<Call>()
    var signOuts = 0
    val asked = CompletableDeferred<Unit>()
    val answered = CompletableDeferred<Unit>()
    private var signIns = 0

    val client =
        clientAnswering { call ->
            when (call.method) {
                "signin" -> {
                    if (signIns++ == 0) pair(jwt(soon()), "r1") else pair(jwt(YEAR_2100 + 1), "other")
                }

                "refresh" -> {
                    refreshes += call
                    asked.complete(Unit)
                    answered.await()
                    if (refreshes.size == 1 && !refused) pair(renewed, "r2") else null
                }

                else -> {
                    if (call.method == "invalidate" && signOuts++ == 0) beforeSignOutIsAnswered()
                    JsonNull
                }
            }
        }
}

private suspend fun Session.holds(
    access: String,
    refresh: String,
) {
    inRealTime { while (accessToken() != access) delay(10) }
    heldRefreshToken() shouldBe refresh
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

            context("a session that signs out while it renews") {
                should("be signed out again, since the refresh signs its server session back in") {
                    runTest {
                        val shared = SharedRenewal()
                        val db = shared.client.session().also { it.signin(ROOT) }
                        inRealTime { shared.asked.await() }

                        db.invalidate()
                        shared.answered.complete(Unit)

                        inRealTime { while (shared.signOuts < 2) delay(10) }
                        db.accessToken().shouldBeNull()
                        shared.client.close()
                    }
                }
            }

            context("a session that signs out around a renewal") {
                should("be signed out again when the refresh fails, since the server may have carried it out") {
                    runTest {
                        val shared = SharedRenewal(refused = true)
                        val db = shared.client.session().also { it.signin(ROOT) }
                        inRealTime { shared.asked.await() }

                        db.invalidate()
                        shared.answered.complete(Unit)

                        inRealTime { while (shared.signOuts < 2) delay(10) }
                        shared.client.close()
                    }
                }

                should("be signed out again when the new pair arrives before the sign-out is answered") {
                    runTest {
                        lateinit var db: Session
                        val shared =
                            SharedRenewal {
                                answered.complete(Unit)
                                while (db.accessToken() != renewed) delay(10)
                            }
                        db = shared.client.session().also { it.signin(ROOT) }
                        inRealTime { shared.asked.await() }

                        inRealTime { db.invalidate() }

                        db.accessToken().shouldBeNull()
                        shared.signOuts shouldBe 2
                        shared.client.close()
                    }
                }
            }

            context("a session and its fork, which hold one refresh token that works once") {
                should("both hold the new pair after a single renewal") {
                    runTest {
                        val shared = SharedRenewal().apply { answered.complete(Unit) }
                        val source = shared.client.session().also { it.signin(ROOT) }
                        val fork = source.forkSession()

                        listOf(source, fork).forEach { it.holds(shared.renewed, "r2") }

                        inRealTime { delay(200) }
                        shared.refreshes.size shouldBe 1
                        shared.client.close()
                    }
                }

                should("renew the fork after the source is closed") {
                    runTest {
                        val shared = SharedRenewal().apply { answered.complete(Unit) }
                        val source = shared.client.session().also { it.signin(ROOT) }
                        val fork = source.forkSession()

                        shared.client.closeSession(source)

                        fork.holds(shared.renewed, "r2")
                        shared.client.close()
                    }
                }

                should(
                    "give the fork the new pair when the source is closed while it renews, as the old one is spent",
                ) {
                    runTest {
                        val shared = SharedRenewal()
                        val source = shared.client.session().also { it.signin(ROOT) }
                        inRealTime { shared.asked.await() }
                        val fork = source.forkSession()

                        shared.client.closeSession(source)
                        shared.answered.complete(Unit)

                        fork.holds(shared.renewed, "r2")
                        shared.refreshes.size shouldBe 1
                        shared.client.close()
                    }
                }

                should("leave alone the one that signed out or signed in again while the other renewed") {
                    runTest {
                        val shared = SharedRenewal()
                        val source = shared.client.session().also { it.signin(ROOT) }
                        val signedOut = source.forkSession()
                        val signedInAgain = source.forkSession()
                        inRealTime { shared.asked.await() }

                        signedOut.invalidate()
                        signedInAgain.signin(ROOT)
                        shared.answered.complete(Unit)

                        source.holds(shared.renewed, "r2")
                        signedOut.accessToken().shouldBeNull()
                        signedInAgain.heldRefreshToken() shouldBe "other"
                        shared.client.close()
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
