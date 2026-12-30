package com.surrealdb.kotlin.core.runtime.engine

import com.surrealdb.kotlin.core.api.ConnectionEvent
import com.surrealdb.kotlin.core.api.Feature
import com.surrealdb.kotlin.core.api.ServerVersion
import com.surrealdb.kotlin.core.api.Surreal
import com.surrealdb.kotlin.core.api.error.SurrealAlreadyExistsException
import com.surrealdb.kotlin.core.api.error.SurrealLiveQueryException
import com.surrealdb.kotlin.core.api.error.SurrealProtocolException
import com.surrealdb.kotlin.core.api.error.SurrealTransportException
import com.surrealdb.kotlin.core.api.error.SurrealUnsupportedVersionException
import com.surrealdb.kotlin.core.api.live.LiveNotification
import com.surrealdb.kotlin.core.api.live.LiveQueryFailure
import com.surrealdb.kotlin.core.api.live.LiveQuerySubscription
import com.surrealdb.kotlin.core.api.query.firstQueryResult
import com.surrealdb.kotlin.core.runtime.RpcRequest
import com.surrealdb.kotlin.core.runtime.RpcResponse
import com.surrealdb.kotlin.core.runtime.codec.Codec
import com.surrealdb.kotlin.core.runtime.codec.parseLiveNotification
import com.surrealdb.kotlin.core.runtime.connectLimitMillis
import com.surrealdb.kotlin.core.runtime.deriveWsEndpoint
import com.surrealdb.kotlin.core.runtime.jwtNamespaceAndDatabase
import com.surrealdb.kotlin.core.runtime.requestLimitMillis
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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlin.uuid.Uuid

internal class WebSocketEngine(
    config: Surreal.Config,
    httpClient: HttpClient,
    codec: Codec,
    private val scope: CoroutineScope,
    private val currentSession: suspend (String) -> SessionSnapshot?,
) : RpcEngine(config, httpClient, codec) {
    override val features: Set<Feature> =
        setOf(
            Feature.LiveQueries,
            Feature.Sessions,
            Feature.Transactions,
            Feature.TransactionOptions,
            Feature.RefreshTokens,
            Feature.SqlDialects,
            Feature.QueryTrace,
        )

    private val reconnect = ReconnectContext(config.reconnect)
    private val startMutex = Mutex()
    private var connectLoopJob: Job? = null
    private var reissueJob: Job? = null

    private val state = MutableStateFlow<State>(State.Connecting)
    private val attachedSessions = MutableStateFlow<Set<String>>(emptySet())
    private val sqlTransactions = MutableStateFlow<Map<String, Connection>>(emptyMap())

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

    private class ServerSession {
        val mutex = Mutex()
        var attached = false
        var closed = false
        var token: String? = null
        var namespace: String? = null
        var database: String? = null
        var movedByUse = false

        fun forgetSelection() {
            namespace = null
            database = null
        }

        fun forgetAuth() {
            token = null
            forgetSelection()
        }
    }

    private class ConnectionLost : Exception("The socket closed before the request was answered")

    private inner class Connection(
        private val socket: DefaultClientWebSocketSession,
    ) {
        val versionCheck = ServerVersionCheck(config, scope, ::askVersion)

        suspend fun askVersion(): String = readVersion(call(versionRequest()))

        var restoring: List<Job> = emptyList()

        private val sessionsMutex = Mutex()
        private val sessions = mutableMapOf<String, ServerSession>()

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

        suspend fun session(id: String): ServerSession =
            sessionsMutex.withLock { sessions.getOrPut(id, ::ServerSession) }

        suspend fun removeSession(id: String): ServerSession? = sessionsMutex.withLock { sessions.remove(id) }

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

    override suspend fun version(): String = withinRequestTimeout { resending { it.askVersion() } }

    override suspend fun serverVersion(): ServerVersion? =
        withinRequestTimeout { resending { it.versionCheck.version() } }

    override suspend fun sessions(): Set<Uuid> {
        val response =
            withinRequestTimeout {
                resending { connection ->
                    connection.restoring.joinAll()
                    connection.call(newRequest("sessions", emptyList()))
                }
            }
        return unwrap(response).jsonArray.map { Uuid.parse(it.jsonPrimitive.content) }.toSet()
    }

    override suspend fun dispatch(
        request: RpcRequest,
        session: SessionSnapshot,
    ): RpcResponse {
        val mayHoldSqlTransaction = request.method in SQL_METHODS && request.txn == null
        return withinRequestTimeout {
            resending { connection ->
                if (mayHoldSqlTransaction) refuseLostSqlTransaction(connection, session.id)
                val server = enter(connection, session)
                var response: RpcResponse? = null
                try {
                    connection.call(request.copy(session = session.id)).also { response = it }
                } finally {
                    if (request.method in AUTH_METHODS) server.forgetAuth()
                    if (request.method == "use") server.forgetSelection()
                    if (request.method == "mysql" && response.mayHaveUsed()) {
                        server.forgetSelection()
                        server.movedByUse = true
                    }
                    if (request.method == "reset") sqlTransactions.update { it - session.id }
                    if (mayHoldSqlTransaction) trackSqlTransaction(connection, session.id, response)
                }
            }
        }
    }

    private fun refuseLostSqlTransaction(
        connection: Connection,
        sessionId: String,
    ) {
        val holder = sqlTransactions.value[sessionId] ?: return
        if (holder === connection) return
        sqlTransactions.update { it - sessionId }
        throw SurrealTransportException(
            "The connection dropped while this session had a SQL transaction open. SurrealDB rolled it back, " +
                "unless a COMMIT had already reached it. Start again from BEGIN.",
        )
    }

    private fun trackSqlTransaction(
        connection: Connection,
        sessionId: String,
        response: RpcResponse?,
    ) {
        val transaction = (response?.result as? JsonObject)?.get("transaction") as? JsonObject ?: return
        val open = transaction["status"] != JsonPrimitive("idle")
        sqlTransactions.update { if (open) it + (sessionId to connection) else it - sessionId }
    }

    private fun RpcResponse?.mayHaveUsed(): Boolean {
        val statements = (this?.result as? JsonObject)?.get("statements") as? JsonArray ?: return true
        return statements.any {
            (
                (it as? JsonObject)?.get(
                    "command",
                ) as? JsonObject
            )?.get("tag") == JsonPrimitive("USE")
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
                val snapshot = session()
                enter(connection, snapshot)

                live.attributing {
                    val response = connection.call(requestFor(spec).copy(session = snapshot.id))
                    response.error?.let { throw mapRpcError(it) }
                    val id =
                        response.result?.jsonPrimitive?.content
                            ?: throw SurrealProtocolException("Live query did not return a subscription id")

                    val events = live.register(id, LiveQuerySource(spec, snapshot.id, session))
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
                        coroutineScope {
                            val handshakeLimit =
                                launch {
                                    delay(config.connectLimitMillis)
                                    throw SurrealTransportException(
                                        "No answer to the WebSocket handshake within ${config.connectLimitMillis} ms",
                                    )
                                }
                            httpClient.webSocket(
                                urlString = deriveWsEndpoint(config.url),
                                request = { header(HttpHeaders.SecWebSocketProtocol, WIRE_FORMAT) },
                            ) {
                                handshakeLimit.cancel()
                                connected = true
                                serve(this)
                            }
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

        val connection = Connection(socket)
        val lost = live.reissuable()
        publishEvent(ConnectionEvent.Connected)
        connection.restoring = attachedSessions.value.map { scope.launch { restoreSession(connection, it) } }
        moveUnlessClosed(State.Open(connection))
        reconnect.reset()

        // Launched rather than awaited: re-issuing sends RPCs whose replies only
        // arrive once this coroutine is inside readLoop.
        reissueJob = scope.launch { reissueLiveQueries(connection, lost) }
        scope.launch { reportUnsupportedServer(connection) }

        try {
            readLoop(socket, connection)
        } finally {
            moveUnlessClosed(State.Connecting)
            withContext(NonCancellable) { connection.lose() }
        }
    }

    private suspend fun restoreSession(
        connection: Connection,
        id: String,
    ) {
        runCatching {
            withinRequestTimeout { currentSession(id)?.let { enter(connection, it, onlyToRestore = true) } }
        }
    }

    private suspend fun reportUnsupportedServer(connection: Connection) {
        val failure = runCatching { connection.versionCheck.version() }.exceptionOrNull()
        if (failure is SurrealUnsupportedVersionException) publishEvent(ConnectionEvent.Error(failure))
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

    private suspend fun <T> withinRequestTimeout(block: suspend () -> T): T {
        val limit = config.requestLimitMillis ?: return block()
        return withTimeout(limit) { block() }
    }

    private suspend fun reissueLiveQueries(
        connection: Connection,
        lost: List<LiveNotificationRouter.TrackedLiveQuery>,
    ) {
        for (tracked in lost) {
            try {
                withinRequestTimeout {
                    val snapshot = tracked.source.session()
                    enter(connection, snapshot)
                    live.attributing {
                        val response = connection.call(requestFor(tracked.source.spec).copy(session = snapshot.id))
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

    private suspend fun enter(
        connection: Connection,
        session: SessionSnapshot,
        onlyToRestore: Boolean = false,
    ): ServerSession {
        suspend fun send(request: RpcRequest) = unwrap(connection.call(request.copy(session = session.id)))

        connection.versionCheck.version()?.let(Feature.Sessions::requireIn)

        val server = connection.session(session.id)
        server.mutex.withLock {
            check(!server.closed) { "Unknown session ${session.id}" }
            if (onlyToRestore && server.attached) return server
            if (!server.attached) {
                try {
                    send(newRequest("attach", emptyList()))
                } catch (attachedByACancelledCall: SurrealAlreadyExistsException) {
                }
                server.attached = true
                attachedSessions.update { it + session.id }
            }
            if (session.token != null && session.token != server.token) {
                send(newRequest("authenticate", listOf(JsonPrimitive(session.token))))
                server.token = session.token
                server.forgetSelection()
            }
            if (server.movedByUse && session.namespace == null) {
                val (namespace, database) = session.token?.let(::jwtNamespaceAndDatabase) ?: (null to null)
                send(useRequest(namespace, database))
            }
            server.movedByUse = false
            if (session.namespace != server.namespace || session.database != server.database) {
                if (session.namespace != null) send(useRequest(session.namespace, session.database))
                server.namespace = session.namespace
                server.database = session.database
            }
        }
        return server
    }

    override suspend fun failLiveQueries(
        sessionId: String,
        cause: SurrealLiveQueryException,
    ): Unit = live.failSession(sessionId, cause)

    override suspend fun closeSession(sessionId: String) {
        failLiveQueries(sessionId, SurrealLiveQueryException("The session this live query belongs to was closed"))
        try {
            (state.value as? State.Open)?.connection?.let { detach(it, sessionId) }
        } catch (_: ConnectionLost) {
            return
        } finally {
            attachedSessions.update { it - sessionId }
            sqlTransactions.update { it - sessionId }
        }
    }

    private suspend fun detach(
        connection: Connection,
        sessionId: String,
    ) {
        val server = connection.removeSession(sessionId) ?: return
        withinRequestTimeout {
            server.mutex.withLock { server.closed = true }
            connection.call(newRequest("detach", emptyList()).copy(session = sessionId))
        }
    }

    override suspend fun close() {
        val open = stop("Engine has been closed") as? State.Open
        reissueJob?.cancel()
        open?.connection?.lose()
        live.closeAll()
        withTimeoutOrNull(config.connectLimitMillis) {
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

        val SQL_METHODS = setOf("pgsql", "mysql")

        val AUTH_METHODS = setOf("signin", "signup", "authenticate", "refresh", "invalidate", "reset")
    }
}
