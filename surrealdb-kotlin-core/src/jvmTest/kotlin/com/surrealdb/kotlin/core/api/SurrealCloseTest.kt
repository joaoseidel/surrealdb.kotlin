package com.surrealdb.kotlin.core.api

import com.surrealdb.kotlin.core.api.error.SurrealTransportException
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.server.cio.CIO as ServerCIO
import io.ktor.server.websocket.WebSockets as ServerWebSockets

private val PATIENCE = 10.seconds
private const val CLIENTS = 20

private fun selectorThreads(): Int =
    Thread.getAllStackTraces().values.count { stack ->
        stack.any { it.className.startsWith("io.ktor.network.selector.ActorSelectorManager") }
    }

private suspend fun withRpcServer(
    onSocket: suspend DefaultWebSocketServerSession.() -> Unit,
    block: suspend (url: String) -> Unit,
) {
    val server =
        embeddedServer(ServerCIO, port = 0) {
            install(ServerWebSockets)
            routing { webSocket("/rpc") { onSocket() } }
        }.start(wait = false)
    try {
        val port =
            server.engine
                .resolvedConnectors()
                .single()
                .port
        block("ws://127.0.0.1:$port")
    } finally {
        server.stop(gracePeriodMillis = 0, timeoutMillis = 500)
    }
}

class SurrealCloseTest :
    ShouldSpec(
        {
            context("Surreal.close over a WebSocket") {
                should("leave no selector thread behind, because 64 of them use up Dispatchers.IO") {
                    runBlocking {
                        val opened = AtomicInteger()
                        withRpcServer(onSocket = {
                            opened.incrementAndGet()
                            for (frame in incoming) Unit
                        }) { url ->
                            val before = eventually(PATIENCE) { selectorThreads().also { it shouldBeGreaterThan 0 } }

                            repeat(CLIENTS) { index ->
                                val client = Surreal(Surreal.Config(url = url))
                                eventually(PATIENCE) { opened.get() shouldBe index + 1 }
                                client.close()
                            }

                            eventually(PATIENCE) { selectorThreads() shouldBeLessThanOrEqual before }
                        }
                    }
                }

                should("abandon a handshake the server has not answered, so its socket has an owner") {
                    val http = HttpClient(ClientCIO) { install(ClientWebSockets) }
                    try {
                        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
                            val config =
                                Surreal.Config(
                                    url = "ws://127.0.0.1:${server.localPort}",
                                    httpClientFactory = { http },
                                )
                            val client = Surreal(config)
                            server.accept().use { socket ->
                                socket.soTimeout = PATIENCE.inWholeMilliseconds.toInt()
                                val request = socket.getInputStream().bufferedReader()
                                generateSequence { request.readLine() }.takeWhile { it.isNotEmpty() }.count()

                                client.close()

                                request.readLine() shouldBe null
                            }
                        }
                    } finally {
                        http.close()
                    }
                }

                should("fail a call still waiting for its answer, rather than leave it to time out") {
                    runBlocking {
                        val asked = CompletableDeferred<Unit>()
                        withRpcServer(onSocket = {
                            for (frame in incoming) asked.complete(Unit)
                        }) { url ->
                            val client = Surreal(Surreal.Config(url = url))
                            supervisorScope {
                                val call = async { client.session().ping() }
                                withTimeout(PATIENCE) { asked.await() }

                                client.close()

                                shouldThrow<SurrealTransportException> { withTimeout(PATIENCE) { call.await() } }
                            }
                        }
                    }
                }
            }

            context("a frame the driver cannot read") {
                should("drop the socket it came over, so reconnecting does not keep both") {
                    runBlocking {
                        val opened = AtomicInteger()
                        val firstClosed = CompletableDeferred<Unit>()
                        withRpcServer(onSocket = {
                            val first = opened.incrementAndGet() == 1
                            if (first) send(Frame.Text("not json"))
                            for (frame in incoming) Unit
                            if (first) firstClosed.complete(Unit)
                        }) { url ->
                            val reconnect = ReconnectConfig(initialDelayMillis = 10, maxDelayMillis = 50)
                            val client = Surreal(Surreal.Config(url = url, reconnect = reconnect))
                            try {
                                eventually(PATIENCE) { opened.get() shouldBe 2 }

                                withTimeout(PATIENCE) { firstClosed.await() }
                            } finally {
                                client.close()
                            }
                        }
                    }
                }
            }
        },
    )
