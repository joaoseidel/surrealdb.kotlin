package com.surrealdb.kotlin.core.runtime.engine

import com.surrealdb.kotlin.core.api.ReconnectConfig
import com.surrealdb.kotlin.core.api.Surreal
import com.surrealdb.kotlin.core.runtime.codec.Codec
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.CopyOnWriteArrayList
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.server.cio.CIO as ServerCIO

private val SIGNED_IN = SessionSnapshot(id = "s", token = "t", namespace = null, database = null)
private val SIGNED_OUT = SIGNED_IN.copy(token = null)

class SessionRestoreTest :
    ShouldSpec(
        {
            context("a session being restored on a new socket") {
                should("stay as a request already left it, so an older token cannot sign it back in") {
                    val methods = CopyOnWriteArrayList<String>()
                    val sockets = CopyOnWriteArrayList<WebSocketSession>()
                    val server =
                        embeddedServer(ServerCIO, port = 0) {
                            install(WebSockets)
                            routing {
                                webSocket("/rpc") {
                                    sockets += this
                                    for (frame in incoming) {
                                        if (frame !is Frame.Text) continue
                                        val request = Json.parseToJsonElement(frame.readText()).jsonObject
                                        methods += request.getValue("method").jsonPrimitive.content
                                        send(Frame.Text("""{"id":${request.getValue("id")},"result":null}"""))
                                    }
                                }
                            }
                        }.start(wait = false)
                    val http = HttpClient(ClientCIO) { install(ClientWebSockets) }
                    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                    val asked = CompletableDeferred<Unit>()
                    val older = CompletableDeferred<SessionSnapshot>()
                    try {
                        runBlocking {
                            val port =
                                server.engine
                                    .resolvedConnectors()
                                    .single()
                                    .port
                            val config =
                                Surreal.Config(
                                    url = "ws://127.0.0.1:$port",
                                    reconnect = ReconnectConfig(initialDelayMillis = 10),
                                )
                            val engine =
                                WebSocketEngine(config, http, Codec(config), scope) {
                                    asked.complete(Unit)
                                    older.await()
                                }

                            withTimeout(10_000) {
                                engine.ping(SIGNED_IN)
                                sockets.single().close(CloseReason(CloseReason.Codes.INTERNAL_ERROR, "dropped"))
                                asked.await()
                                engine.invalidate(SIGNED_OUT)
                                val signedOut = methods.size

                                older.complete(SIGNED_IN)
                                delay(200)
                                engine.ping(SIGNED_OUT)

                                methods.drop(signedOut) shouldBe listOf("ping")
                            }
                        }
                    } finally {
                        scope.cancel()
                        http.close()
                        server.stop(gracePeriodMillis = 0, timeoutMillis = 500)
                    }
                }
            }
        },
    )
