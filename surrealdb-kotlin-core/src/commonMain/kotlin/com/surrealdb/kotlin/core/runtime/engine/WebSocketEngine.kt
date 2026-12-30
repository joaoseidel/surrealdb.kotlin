package com.surrealdb.kotlin.core.runtime.engine

import com.surrealdb.kotlin.core.api.ConnectionEvent
import com.surrealdb.kotlin.core.api.Feature
import com.surrealdb.kotlin.core.api.Surreal
import com.surrealdb.kotlin.core.api.error.SurrealLiveQueryException
import com.surrealdb.kotlin.core.api.error.SurrealProtocolException
import com.surrealdb.kotlin.core.api.error.SurrealTransportException
import com.surrealdb.kotlin.core.api.live.LiveNotification
import com.surrealdb.kotlin.core.api.live.LiveQueryFailure
import com.surrealdb.kotlin.core.api.live.LiveQuerySubscription
import com.surrealdb.kotlin.core.api.query.firstQueryResult
import com.surrealdb.kotlin.core.runtime.RpcRequest
import com.surrealdb.kotlin.core.runtime.RpcResponse
import com.surrealdb.kotlin.core.runtime.codec.Codec
import com.surrealdb.kotlin.core.runtime.codec.parseLiveNotification
import com.surrealdb.kotlin.core.runtime.deriveWsEndpoint
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

internal class WebSocketEngine(
    config: Surreal.Config,
    httpClient: HttpClient,
    codec: Codec,
    private val scope: CoroutineScope,
) : RpcEngine(config, httpClient, codec) {
    override val features: Set<Feature> =
        setOf(
            Feature.LiveQueries,
            Feature.Sessions,
            Feature.Transactions,
            Feature.RefreshTokens,
        )

    private val reconnect = ReconnectContext(config.reconnect)
    private val startMutex = Mutex()
    private var connectLoopJob: Job? = null
    private var reissueJob: Job? = null

    private val state = MutableStateFlow<State>(State.Connecting)

    private val live = LiveNotificationRouter()
    override val liveNotifications: SharedFlow<LiveNotification> = live.notifications

    override val liveFailures: SharedFlow<LiveQueryFailure> = live.failures

    override val activeLiveQueries: StateFlow<Set<String>> = live.activeQueries

    override suspend fun trackLiveQuery(
        liveQueryId: String,
        source: LiveQuerySource,
    ): Unit = live.track(liveQueryId, source)

    private sealed interface State {
        data object Connecting : State

        class Open(
            val connection: Connection,
        ) : State

        class Closed(
            val message: String,
            val cause: Throwable? = null,
        ) : State
    }

    private class ConnectionLost : Exception("The socket closed before the request was answered")

    private class Connection(
        private val socket: DefaultClientWebSocketSession,
        private val codec: Codec,
    ) {
        val contextMutex = Mutex()
        var appliedToken: String? = null
        var appliedNamespace: String? = null
        var appliedDatabase: String? = null

        private val callsMutex = Mutex()
        private val calls = mutableMapOf<String, CompletableDeferred<RpcResponse>>()
        private var lost = false

        suspend fun call(request: RpcRequest): RpcResponse {
            val reply = CompletableDeferred<RpcResponse>()
            callsMutex.withLock {
                if (lost) throw ConnectionLost()
                calls[request.id] = reply
            }
            return try {
                runCatching { socket.send(Frame.Text(codec.encodeWsText(request))) }
                reply.await()
            } finally {
                callsMutex.withLock { calls.remove(request.id) }
            }
        }

        suspend fun answer(
            requestId: String,
            response: RpcResponse,
        ) {
            callsMutex.withLock { calls.remove(requestId) }?.complete(response)
        }

        suspend fun lose() {
            callsMutex
                .withLock {
                    lost = true
                    calls.values.toList().also { calls.clear() }
                }.forEach { it.completeExceptionally(ConnectionLost()) }
        }

        suspend fun close(reason: CloseReason) = socket.close(reason)
    }

    override suspend fun start() {
        startMutex.withLock {
            if (connectLoopJob == null && state.value !is State.Closed) {
                connectLoopJob = scope.launch { connectLoop() }
            }
        }
    }

    override suspend fun dispatch(
        request: RpcRequest,
        session: SessionSnapshot,
    ): RpcResponse =
        withinRequestTimeout {
            resending { connection ->
                applyContext(connection, session)
                connection.call(request)
            }
        }

    override suspend fun liveQuery(
        table: String,
        diff: Boolean?,
        session: suspend () -> SessionSnapshot,
    ): LiveQuerySubscription {
        val spec = LiveQuerySpec.Table(table, diff)

        return withinRequestTimeout {
            resending { connection ->
                applyContext(connection, session())

                live.attributing {
                    val response = connection.call(requestFor(spec))
                    response.error?.let { throw mapRpcError(it) }
                    val id =
                        response.result?.jsonPrimitive?.content
                            ?: throw SurrealProtocolException("Live query did not return a subscription id")

                    val events = live.register(id, LiveQuerySource(spec, session))
                    LiveQuerySubscription(id = id, events = events) {
                        runCatching { kill(id, session()) }
                        live.untrack(id)
                    }
                }
            }
        }
    }

    override suspend fun kill(
        liveQueryId: String,
        session: SessionSnapshot,
    ): JsonElement {
        val result = super.kill(live.serverIdFor(liveQueryId), session)
        live.untrack(liveQueryId)
        return result
    }

    private suspend fun connectLoop() {
        try {
            while (state.value !is State.Closed) {
                publishEvent(ConnectionEvent.Connecting)
                var connected = false
                val cause =
                    runCatching {
                        httpClient.webSocket(
                            urlString = deriveWsEndpoint(config.url),
                            request = { header(HttpHeaders.SecWebSocketProtocol, WIRE_FORMAT) },
                        ) {
                            connected = true
                            serve(this)
                        }
                    }.exceptionOrNull()

                if (state.value is State.Closed) return
                if (connected) {
                    publishEvent(ConnectionEvent.Disconnected)
                } else if (cause is CancellationException) {
                    throw cause
                }
                if (cause != null && cause !is CancellationException) {
                    publishEvent(ConnectionEvent.Error(cause))
                }

                if (!reconnect.allowed) {
                    val message = if (connected) "WebSocket terminated" else "Failed to connect"
                    stop(message, cause)
                    live.closeAll(SurrealTransportException(message, cause))
                    return
                }

                val delayMs = reconnect.nextDelay()
                publishEvent(ConnectionEvent.Reconnecting(reconnect.attempt, delayMs))
                delay(delayMs)
            }
        } finally {
            stop("Engine has been closed")
        }
    }

    private suspend fun serve(socket: DefaultClientWebSocketSession) {
        // Before anything is sent on the new socket, so a pass left over from the
        // previous one cannot issue a second copy of a live query.
        reissueJob?.cancelAndJoin()

        val connection = Connection(socket, codec)
        val lost = live.reissuable()
        publishEvent(ConnectionEvent.Connected)
        moveUnlessClosed(State.Open(connection))
        reconnect.reset()

        // Launched rather than awaited: re-issuing sends RPCs whose replies only
        // arrive once this coroutine is inside readLoop.
        reissueJob = scope.launch { reissueLiveQueries(connection, lost) }

        try {
            readLoop(socket, connection)
        } finally {
            moveUnlessClosed(State.Connecting)
            withContext(NonCancellable) { connection.lose() }
        }
    }

    private fun moveUnlessClosed(next: State): State = state.getAndUpdate { if (it is State.Closed) it else next }

    private fun stop(
        message: String,
        cause: Throwable? = null,
    ): State = moveUnlessClosed(State.Closed(message, cause))

    private suspend fun openConnection(): Connection {
        if (connectLoopJob == null) start()
        val settled = state.first { it !is State.Connecting }
        if (settled is State.Closed) throw SurrealTransportException(settled.message, settled.cause)
        return (settled as State.Open).connection
    }

    private suspend fun <T> resending(block: suspend (Connection) -> T): T {
        while (true) {
            val connection = openConnection()
            try {
                return block(connection)
            } catch (_: ConnectionLost) {
                continue
            }
        }
    }

    private suspend fun <T> withinRequestTimeout(block: suspend () -> T): T =
        withTimeout(config.requestTimeoutMillis) { block() }

    private suspend fun reissueLiveQueries(
        connection: Connection,
        lost: List<LiveNotificationRouter.TrackedLiveQuery>,
    ) {
        for (tracked in lost) {
            try {
                withinRequestTimeout {
                    applyContext(connection, tracked.source.session())
                    live.attributing {
                        val response = connection.call(requestFor(tracked.source.spec))
                        response.error?.let { throw mapRpcError(it) }
                        live.rebind(tracked.id, readSubscriptionId(tracked.source.spec, response))
                    }
                }
            } catch (_: ConnectionLost) {
                return
            } catch (cause: Throwable) {
                currentCoroutineContext().ensureActive()
                live.fail(
                    tracked.id,
                    SurrealLiveQueryException(
                        "Live query ${tracked.id} could not be re-established after reconnecting",
                        cause,
                    ),
                )
            }
        }
    }

    private fun requestFor(spec: LiveQuerySpec) =
        when (spec) {
            is LiveQuerySpec.Table -> {
                newRequest(
                    "live",
                    buildList {
                        add(JsonPrimitive(spec.table))
                        if (spec.diff != null) add(JsonPrimitive(spec.diff))
                    },
                )
            }

            is LiveQuerySpec.Statement -> {
                newRequest(
                    "query",
                    buildList {
                        add(JsonPrimitive(spec.surql))
                        if (spec.bindings.isNotEmpty()) add(spec.bindings)
                    },
                )
            }
        }

    private fun readSubscriptionId(
        spec: LiveQuerySpec,
        response: RpcResponse,
    ): String {
        val result =
            when (spec) {
                is LiveQuerySpec.Table -> response.result ?: JsonNull
                is LiveQuerySpec.Statement -> firstQueryResult(response.result ?: JsonNull)
            }

        return (result as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw SurrealProtocolException("Live query did not return a subscription id (got $result)")
    }

    private suspend fun readLoop(
        socket: DefaultClientWebSocketSession,
        connection: Connection,
    ) {
        for (frame in socket.incoming) {
            when (frame) {
                is Frame.Text -> routeIncoming(connection, codec.decodeWsText(frame.readText()))
                is Frame.Close -> throw SurrealTransportException("WebSocket closed by server")
                else -> Unit
            }
        }
        throw SurrealTransportException("WebSocket closed unexpectedly")
    }

    private suspend fun routeIncoming(
        connection: Connection,
        response: RpcResponse,
    ) {
        val responseId = response.id
        if (responseId != null) {
            connection.answer(responseId, response)
            return
        }
        parseLiveNotification(response)?.let { live.route(it) }
    }

    private suspend fun applyContext(
        connection: Connection,
        session: SessionSnapshot,
    ) = with(connection) {
        contextMutex.withLock {
            if (session.token != appliedToken) {
                if (session.token != null) {
                    unwrap(call(newRequest("authenticate", listOf(JsonPrimitive(session.token)))))
                }
                appliedToken = session.token
                appliedNamespace = null
                appliedDatabase = null
            }
            if (session.namespace != appliedNamespace || session.database != appliedDatabase) {
                if (session.namespace != null) {
                    unwrap(call(useRequest(session.namespace, session.database)))
                }
                appliedNamespace = session.namespace
                appliedDatabase = session.database
            }
        }
    }

    override suspend fun close() {
        val open = stop("Engine has been closed") as? State.Open
        reissueJob?.cancel()
        open?.connection?.lose()
        live.closeAll()
        withTimeoutOrNull(config.requestTimeoutMillis) {
            open?.connection?.close(CloseReason(CloseReason.Codes.NORMAL, "Client closed"))
        }
        connectLoopJob?.cancelAndJoin()
        publishEvent(ConnectionEvent.Disconnected)
    }

    private companion object {
        /**
         * The wire format this engine reads and writes, named on the way in.
         *
         * A connection that leaves it out still works today, but SurrealDB infers the format and
         * logs that it is doing so: "automatic inference of the protocol format is deprecated in
         * SurrealDB 2.0 and will be removed in SurrealDB 3.0". Saying which format this is costs a
         * header and does not rely on that inference outliving the warning.
         */
        const val WIRE_FORMAT = "json"
    }
}
