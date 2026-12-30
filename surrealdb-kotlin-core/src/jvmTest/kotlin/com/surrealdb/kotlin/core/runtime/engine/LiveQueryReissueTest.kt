package com.surrealdb.kotlin.core.runtime.engine

import com.surrealdb.kotlin.core.api.ConnectionEvent
import com.surrealdb.kotlin.core.api.Surreal
import com.surrealdb.kotlin.core.runtime.codec.Codec
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.CoroutineContext
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.server.cio.CIO as ServerCIO
import io.ktor.server.websocket.WebSockets as ServerWebSockets

private val NO_SESSION = SessionSnapshot(id = "s1", token = null, namespace = null, database = null)

private class HoldingDispatcher : CoroutineDispatcher() {
    @Volatile
    private var holdNextFrom: Thread? = null

    @Volatile
    var held: Runnable? = null
        private set

    fun holdNextFromThisThread() {
        holdNextFrom = Thread.currentThread()
    }

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        if (holdNextFrom === Thread.currentThread()) {
            holdNextFrom = null
            held = block
        } else {
            Dispatchers.Default.dispatch(context, block)
        }
    }
}

class LiveQueryReissueTest :
    ShouldSpec(
        {
            context("a live query started before the first connection's re-issuing pass has run") {
                should("be started once, because that connection has lost no live query") {
                    val methods = CopyOnWriteArrayList<String>()
                    val server =
                        embeddedServer(ServerCIO, port = 0) {
                            install(ServerWebSockets)
                            routing {
                                webSocket("/rpc") {
                                    for (frame in incoming) {
                                        if (frame !is Frame.Text) continue
                                        val request = Json.parseToJsonElement(frame.readText()).jsonObject
                                        methods += request.getValue("method").jsonPrimitive.content
                                        send(Frame.Text("""{"id":${request["id"]},"result":"lq-${methods.size}"}"""))
                                    }
                                }
                            }
                        }.start(wait = false)
                    val http = HttpClient(ClientCIO) { install(ClientWebSockets) }
                    val dispatcher = HoldingDispatcher()
                    val scope = CoroutineScope(SupervisorJob() + dispatcher)
                    try {
                        runBlocking {
                            val port =
                                server.engine
                                    .resolvedConnectors()
                                    .single()
                                    .port
                            val config = Surreal.Config(url = "ws://127.0.0.1:$port")
                            val engine = WebSocketEngine(config, http, Codec(config), scope) { null }
                            val watcher =
                                launch(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) {
                                    engine.events.collect {
                                        if (it is ConnectionEvent.Connected) dispatcher.holdNextFromThisThread()
                                    }
                                }

                            withTimeout(10_000) {
                                engine.liveQuery("book", null) { NO_SESSION }
                                checkNotNull(dispatcher.held) { "the re-issuing pass was not held" }.run()
                                engine.ping(NO_SESSION)
                            }

                            methods.toList() shouldBe listOf("version", "attach", "live", "ping")
                            watcher.cancel()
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
