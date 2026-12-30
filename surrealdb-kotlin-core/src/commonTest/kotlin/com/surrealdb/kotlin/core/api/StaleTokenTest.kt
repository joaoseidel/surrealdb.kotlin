package com.surrealdb.kotlin.core.api

import com.surrealdb.kotlin.core.api.error.SurrealAuthenticationException
import com.surrealdb.kotlin.core.api.query.BoundQuery
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private val ADA = Credentials.RootUser("ada", "pass")

private class ServerRefusingStaleTokens {
    val calls = mutableListOf<Pair<String, String?>>()

    private val engine =
        MockEngine { request ->
            val body = (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
            val method =
                Json
                    .parseToJsonElement(body)
                    .jsonObject
                    .getValue("method")
                    .jsonPrimitive.content
            val token = request.headers[HttpHeaders.Authorization]?.removePrefix("Bearer ")
            calls += method to token
            if (token == "stale") {
                respond("There was a problem with authentication", HttpStatusCode.Unauthorized)
            } else {
                respond(
                    content =
                        if (method ==
                            "query"
                        ) {
                            """{"id":"1","result":[]}"""
                        } else {
                            """{"id":"1","result":"fresh"}"""
                        },
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            }
        }

    suspend fun sessionHoldingAStaleToken(autoAuthenticate: Boolean = false): Session {
        val config =
            Surreal.Config(
                url = "http://localhost:8000",
                autoConnect = false,
                autoAuthenticate = autoAuthenticate,
                credentialProvider = { ADA },
                httpClientFactory = { _ -> HttpClient(engine) },
            )
        return Surreal(config).session().also {
            it.authenticate("stale")
            calls.clear()
        }
    }
}

private suspend fun Session.returnOne() = query(BoundQuery().appendLiteral("RETURN 1"))

class StaleTokenTest :
    ShouldSpec(
        {
            context("a session whose token the server no longer accepts") {
                should("report the 401 as an authentication failure, so a caller can react to it") {
                    runTest {
                        val db = ServerRefusingStaleTokens().sessionHoldingAStaleToken()

                        val refused = shouldThrow<SurrealAuthenticationException> { db.returnOne() }

                        refused.isInvalidAuth shouldBe true
                        refused.message shouldBe "There was a problem with authentication"
                    }
                }

                should("be able to sign in again") {
                    runTest {
                        val server = ServerRefusingStaleTokens()
                        val db = server.sessionHoldingAStaleToken()

                        db.signin(ADA)
                        db.returnOne()

                        server.calls shouldBe listOf("signin" to null, "query" to "fresh")
                    }
                }

                should("sign in again by itself with autoAuthenticate") {
                    runTest {
                        val server = ServerRefusingStaleTokens()
                        val db = server.sessionHoldingAStaleToken(autoAuthenticate = true)

                        db.returnOne()

                        server.calls shouldBe listOf("query" to "stale", "signin" to null, "query" to "fresh")
                    }
                }
            }

            context("a call that replaces or clears the token") {
                val vars =
                    Credentials.RecordUser(
                        Namespace("n"),
                        Database("d"),
                        "account",
                        Json.parseToJsonElement("{}").jsonObject,
                    )
                val calls: Map<String, suspend Session.() -> Unit> =
                    mapOf(
                        "signup" to { signup(vars) },
                        "signin" to { signin(ADA) },
                        "authenticate" to { authenticate("other") },
                        "invalidate" to { invalidate() },
                        "reset" to { reset() },
                    )
                calls.forEach { (method, call) ->
                    should("send $method without the token, or the server refuses the call that would replace it") {
                        runTest {
                            val server = ServerRefusingStaleTokens()
                            val db = server.sessionHoldingAStaleToken()

                            db.call()

                            server.calls shouldBe listOf(method to null)
                        }
                    }
                }
            }
        },
    )
