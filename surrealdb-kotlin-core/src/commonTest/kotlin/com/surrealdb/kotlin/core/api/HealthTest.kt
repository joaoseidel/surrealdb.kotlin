package com.surrealdb.kotlin.core.api

import com.surrealdb.kotlin.core.api.error.SurrealAuthenticationException
import com.surrealdb.kotlin.core.api.error.SurrealTransportException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext

private fun clientOn(
    url: String,
    status: HttpStatusCode,
    requests: MutableList<HttpRequestData> = mutableListOf(),
) = Surreal(
    Surreal.Config(
        url = url,
        autoConnect = false,
        httpClientFactory = {
            HttpClient(
                MockEngine { request ->
                    requests += request
                    respond("", status)
                },
            )
        },
    ),
)

private suspend fun Surreal.healthInRealTime(): Boolean = withContext(Dispatchers.Default) { health() }

class HealthTest :
    ShouldSpec(
        {
            context("Surreal.health") {
                mapOf(
                    "http://localhost:8000" to "http://localhost:8000/health",
                    "http://localhost:8000/surreal/rpc" to "http://localhost:8000/surreal/health",
                    "ws://localhost:8000" to "http://localhost:8000/health",
                    "wss://db.example.com/rpc" to "https://db.example.com/health",
                ).forEach { (url, health) ->
                    should("ask $health and nothing else for $url") {
                        runTest {
                            val requests = mutableListOf<HttpRequestData>()

                            clientOn(url, HttpStatusCode.OK, requests).healthInRealTime() shouldBe true

                            val request = requests.single()
                            request.method shouldBe HttpMethod.Get
                            request.url.toString() shouldBe health
                            request.headers[HttpHeaders.Authorization].shouldBeNull()
                        }
                    }
                }

                listOf(HttpStatusCode.InternalServerError, HttpStatusCode.ServiceUnavailable).forEach { status ->
                    should("answer false for ${status.value}, which SurrealDB sends when it cannot serve") {
                        runTest {
                            clientOn("http://localhost:8000", status).healthInRealTime() shouldBe false
                        }
                    }
                }

                should("throw when the server denies the route, because that says nothing about its health") {
                    runTest {
                        shouldThrow<SurrealAuthenticationException> {
                            clientOn("http://localhost:8000", HttpStatusCode.Forbidden).healthInRealTime()
                        }
                    }
                }

                should("throw for an answer SurrealDB does not send, such as a proxy's 502") {
                    runTest {
                        shouldThrow<SurrealTransportException> {
                            clientOn("http://localhost:8000", HttpStatusCode.BadGateway).healthInRealTime()
                        }
                    }
                }

                should("give up on a server that never answers, though requests have no limit") {
                    runTest {
                        val client =
                            Surreal(
                                Surreal.Config(
                                    url = "http://localhost:8000",
                                    autoConnect = false,
                                    httpClientFactory = { HttpClient(MockEngine { awaitCancellation() }) },
                                ),
                            )

                        shouldThrow<SurrealTransportException> { client.health() }
                    }
                }
            }
        },
    )
