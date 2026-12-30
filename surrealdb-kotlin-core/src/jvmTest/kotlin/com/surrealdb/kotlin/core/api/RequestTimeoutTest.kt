package com.surrealdb.kotlin.core.api

import com.surrealdb.kotlin.core.api.error.SurrealTransportException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.http.ContentType
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.net.InetAddress
import java.net.ServerSocket
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.server.cio.CIO as ServerCIO
import io.ktor.server.websocket.WebSockets as ServerWebSockets

private const val SLOW_ANSWER_MILLIS = 400L
private const val PATIENCE_MILLIS = 10_000L

private suspend fun withSlowServer(block: suspend (port: Int, closeCode: CompletableDeferred<Short?>) -> Unit) {
    val closeCode = CompletableDeferred<Short?>()
    val server =
        embeddedServer(ServerCIO, port = 0) {
            install(ServerWebSockets)
            routing {
                webSocket("/rpc") {
                    for (frame in incoming) {
                        if (frame !is Frame.Text) continue
                        val id = Json.parseToJsonElement(frame.readText()).jsonObject["id"]
                        delay(SLOW_ANSWER_MILLIS)
                        send(Frame.Text("""{"id":$id,"result":null}"""))
                    }
                    closeCode.complete(closeReason.await()?.code)
                }
                post("/rpc") {
                    delay(SLOW_ANSWER_MILLIS)
                    call.respondText("""{"id":"1","result":null}""", ContentType.Application.Json)
                }
            }
        }.start(wait = false)
    try {
        block(
            server.engine
                .resolvedConnectors()
                .single()
                .port,
            closeCode,
        )
    } finally {
        server.stop(gracePeriodMillis = 0, timeoutMillis = 500)
    }
}

class RequestTimeoutTest :
    ShouldSpec(
        {
            context("Surreal.Config.requestTimeoutMillis") {
                should("be 0 unless set, so a long query is not cut off") {
                    Surreal.Config(url = "http://localhost").requestTimeoutMillis shouldBe 0
                }

                listOf("http", "ws").forEach { scheme ->
                    should("wait for a slow answer over $scheme when it is 0") {
                        runBlocking {
                            withSlowServer { port, _ ->
                                Surreal(Surreal.Config(url = "$scheme://127.0.0.1:$port")).use { client ->
                                    withTimeout(PATIENCE_MILLIS) { client.session().ping() } shouldBe true
                                }
                            }
                        }
                    }
                }

                should("fail a request that takes longer than it") {
                    runBlocking {
                        withSlowServer { port, _ ->
                            val config = Surreal.Config(url = "ws://127.0.0.1:$port", requestTimeoutMillis = 100)
                            Surreal(config).use { client ->
                                shouldThrow<TimeoutCancellationException> { client.session().ping() }
                            }
                        }
                    }
                }
            }

            context("the parts of a connection that no request waits on") {
                should("still say goodbye when requests have no limit, so the server is not left with a dead socket") {
                    runBlocking {
                        withSlowServer { port, closeCode ->
                            Surreal(Surreal.Config(url = "ws://127.0.0.1:$port")).use { it.session().ping() }

                            withTimeout(PATIENCE_MILLIS) { closeCode.await() } shouldBe 1000
                        }
                    }
                }

                should("give up on a handshake the server never answers, or the client would never try again") {
                    val http = HttpClient(ClientCIO) { install(ClientWebSockets) }
                    ServerSocket(0, 5, InetAddress.getLoopbackAddress()).use { silent ->
                        val config =
                            Surreal.Config(
                                url = "ws://127.0.0.1:${silent.localPort}",
                                requestTimeoutMillis = 200,
                                httpClientFactory = { http },
                            )
                        Surreal(config).use { client ->
                            runBlocking {
                                withTimeout(PATIENCE_MILLIS) {
                                    client.connectionEvents
                                        .first { it is ConnectionEvent.Error }
                                        .shouldBeInstanceOf<ConnectionEvent.Error>()
                                        .cause
                                        .shouldBeInstanceOf<SurrealTransportException>()
                                    client.connectionEvents.first { it is ConnectionEvent.Reconnecting }
                                }
                            }
                        }
                    }
                    http.close()
                }
            }
        },
    )
