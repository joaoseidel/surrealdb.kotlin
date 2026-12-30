package com.surrealdb.kotlin.core.runtime.engine

import com.surrealdb.kotlin.core.api.ConnectionEvent
import com.surrealdb.kotlin.core.api.IsolationLevel
import com.surrealdb.kotlin.core.api.Surreal
import com.surrealdb.kotlin.core.api.error.SurrealFeatureNotSupportedException
import com.surrealdb.kotlin.core.api.error.SurrealLiveQueryException
import com.surrealdb.kotlin.core.api.error.SurrealProtocolException
import com.surrealdb.kotlin.core.api.error.SurrealTransportException
import com.surrealdb.kotlin.core.api.live.LiveNotification
import com.surrealdb.kotlin.core.api.live.LiveQueryFailure
import com.surrealdb.kotlin.core.api.live.LiveQuerySubscription
import com.surrealdb.kotlin.core.runtime.RpcRequest
import com.surrealdb.kotlin.core.runtime.RpcResponse
import com.surrealdb.kotlin.core.runtime.codec.Codec
import com.surrealdb.kotlin.core.runtime.connectLimitMillis
import com.surrealdb.kotlin.core.runtime.httpBaseUrl
import com.surrealdb.kotlin.core.runtime.randomId
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.uuid.Uuid

/**
 * Base for JSON-RPC transports. Translates each `Protocol` call into a
 * JSON-RPC envelope and delegates wire delivery to a single [dispatch] hook
 * provided by the subclass. This keeps every JSON-RPC method name in exactly
 * one place; adding a new protocol operation only needs a method here, not
 * changes scattered across the controller and session layers.
 */
internal abstract class RpcEngine(
    protected val config: Surreal.Config,
    protected val httpClient: HttpClient,
    protected val codec: Codec,
) : Engine {
    // replay=1 so a subscriber that joins after the connection has already been
    // established still sees the most recent connection state. extraBufferCapacity
    // absorbs bursts (e.g. a quick Connecting → Connected → Disconnected sequence)
    // without dropping events.
    private val _events =
        MutableSharedFlow<ConnectionEvent>(
            replay = 1,
            extraBufferCapacity = 16,
        )

    final override val events: SharedFlow<ConnectionEvent> = _events.asSharedFlow()

    override val liveNotifications: SharedFlow<LiveNotification> =
        MutableSharedFlow<LiveNotification>()
            .asSharedFlow()

    override val liveFailures: SharedFlow<LiveQueryFailure> =
        MutableSharedFlow<LiveQueryFailure>()
            .asSharedFlow()

    override val activeLiveQueries: StateFlow<Set<String>> = MutableStateFlow(emptySet())

    // Nothing to track on an engine that cannot receive a notification; overridden
    // where there is a connection to hold the subscription.
    override suspend fun trackLiveQuery(
        liveQueryId: String,
        source: LiveQuerySource,
    ): Unit = Unit

    override suspend fun closeSession(sessionId: String): Unit = Unit

    override suspend fun failLiveQueries(
        sessionId: String,
        cause: SurrealLiveQueryException,
    ): Unit = Unit

    final override fun publishEvent(event: ConnectionEvent) {
        _events.tryEmit(event)
    }

    protected fun newRequest(
        method: String,
        params: List<JsonElement>,
        txn: String? = null,
    ): RpcRequest = RpcRequest(id = randomId(), method = method, params = params, txn = txn)

    protected fun unwrap(response: RpcResponse): JsonElement {
        response.error?.let { throw mapRpcError(it) }
        return response.result ?: JsonNull
    }

    /**
     * Transport hook implemented by subclasses (`WebSocketEngine`, `HttpEngine`).
     * Receives a fully-formed JSON-RPC request and the session snapshot and
     * returns the raw response; the protocol methods below funnel through here.
     */
    protected abstract suspend fun dispatch(
        request: RpcRequest,
        session: SessionSnapshot,
    ): RpcResponse

    override suspend fun health(): Boolean {
        val response =
            withTimeoutOrNull(config.connectLimitMillis) { httpClient.get("${httpBaseUrl(config.url)}/health") }
                ?: throw SurrealTransportException("No answer to GET /health within ${config.connectLimitMillis} ms")
        if (response.status in CANNOT_SERVE) return false
        response.bytesOrThrow()
        return true
    }

    override suspend fun ping(session: SessionSnapshot) {
        unwrap(dispatch(newRequest("ping", emptyList()), session))
    }

    protected fun versionRequest(): RpcRequest = newRequest("version", emptyList())

    protected fun readVersion(response: RpcResponse): String {
        val result = unwrap(response)
        val primitive = result as? JsonPrimitive
        return if (primitive != null && primitive.isString) {
            primitive.content
        } else {
            throw SurrealProtocolException("version did not return a string (got $result)")
        }
    }

    override suspend fun sessions(): Set<Uuid> =
        throw SurrealFeatureNotSupportedException(
            "Sessions are not supported by ${this::class.simpleName}; use a ws:// or wss:// URL",
        )

    override suspend fun use(
        namespace: String?,
        database: String?,
        session: SessionSnapshot,
    ): JsonElement = unwrap(dispatch(useRequest(namespace, database), session))

    protected fun useRequest(
        namespace: String?,
        database: String?,
    ): RpcRequest = newRequest("use", listOf(namespace.toJsonOrNull(), database.toJsonOrNull()))

    private fun String?.toJsonOrNull(): JsonElement = if (this == null) JsonNull else JsonPrimitive(this)

    override suspend fun signup(
        params: JsonObject,
        session: SessionSnapshot,
    ): JsonElement = unwrap(dispatch(newRequest("signup", listOf(params)), session))

    override suspend fun signin(
        params: JsonObject,
        session: SessionSnapshot,
    ): JsonElement = unwrap(dispatch(newRequest("signin", listOf(params)), session))

    override suspend fun authenticate(
        token: String,
        session: SessionSnapshot,
    ): JsonElement = unwrap(dispatch(newRequest("authenticate", listOf(JsonPrimitive(token))), session))

    override suspend fun refresh(
        tokens: JsonObject,
        session: SessionSnapshot,
    ): JsonElement = unwrap(dispatch(newRequest("refresh", listOf(tokens)), session))

    override suspend fun invalidate(session: SessionSnapshot): JsonElement =
        unwrap(dispatch(newRequest("invalidate", emptyList()), session))

    override suspend fun reset(session: SessionSnapshot): JsonElement =
        unwrap(dispatch(newRequest("reset", emptyList()), session))

    override suspend fun begin(
        readOnly: Boolean,
        isolation: IsolationLevel?,
        session: SessionSnapshot,
    ): String {
        val options =
            buildJsonObject {
                if (readOnly) putJsonObject("read_only") {}
                if (isolation != null) put("isolation", isolation.name.lowercase())
            }
        val result = unwrap(dispatch(newRequest("begin", listOf(options).filter { it.isNotEmpty() }), session))
        val id = (if (result is JsonObject) result["id"] else result) as? JsonPrimitive
        if (id == null || !id.isString) {
            throw SurrealProtocolException("begin did not return a transaction id (got $result)")
        }
        val ignoredOptions = options.isNotEmpty() && result !is JsonObject
        if (ignoredOptions) {
            cancel(id.content, session)
            throw SurrealFeatureNotSupportedException(
                "The server ignored the transaction's options, so it was cancelled; they need SurrealDB 4.0.0 or later",
            )
        }
        return id.content
    }

    override suspend fun commit(
        txnId: String,
        session: SessionSnapshot,
    ) {
        unwrap(dispatch(newRequest("commit", listOf(JsonPrimitive(txnId))), session))
    }

    override suspend fun cancel(
        txnId: String,
        session: SessionSnapshot,
    ) {
        unwrap(dispatch(newRequest("cancel", listOf(JsonPrimitive(txnId))), session))
    }

    override suspend fun query(
        sql: String,
        vars: JsonObject?,
        session: SessionSnapshot,
        txn: String?,
        trace: List<String>,
    ): JsonElement =
        unwrap(
            dispatch(
                newRequest(
                    method = "query",
                    params =
                        buildList {
                            add(JsonPrimitive(sql))
                            if (vars != null || trace.isNotEmpty()) add(vars ?: JsonNull)
                            if (trace.isNotEmpty()) {
                                add(buildJsonObject { put("trace", JsonArray(trace.map(::JsonPrimitive))) })
                            }
                        },
                    txn = txn,
                ),
                session,
            ),
        )

    override suspend fun sql(
        method: String,
        sql: String,
        params: JsonObject,
        session: SessionSnapshot,
        txn: String?,
    ): JsonElement =
        unwrap(dispatch(newRequest(method, listOf(JsonPrimitive(sql), params, ROWS_AS_ARRAYS), txn), session))

    /**
     * Default implementation throws; engines that don't support live queries
     * should leave this alone; engines that do support them must override.
     */
    override suspend fun liveQuery(
        table: String,
        diff: Boolean?,
        session: suspend () -> SessionSnapshot,
    ): LiveQuerySubscription =
        throw SurrealFeatureNotSupportedException(
            "Live queries are not supported by ${this::class.simpleName}; use a ws:// or wss:// URL",
        )

    override suspend fun kill(
        liveQueryId: String,
        session: SessionSnapshot,
    ): JsonElement = unwrap(dispatch(newRequest("kill", listOf(JsonPrimitive(liveQueryId))), session))

    override suspend fun exportSurql(session: SessionSnapshot): String = throw exportImportNotSupported()

    override suspend fun importSurql(
        surql: String,
        session: SessionSnapshot,
    ): Unit = throw exportImportNotSupported()

    private fun exportImportNotSupported() =
        SurrealFeatureNotSupportedException(
            "Export and import are not supported by ${this::class.simpleName}; use an http:// or https:// URL",
        )

    private companion object {
        val ROWS_AS_ARRAYS = buildJsonObject { put("rowMode", "array") }

        val CANNOT_SERVE = setOf(HttpStatusCode.InternalServerError, HttpStatusCode.ServiceUnavailable)
    }
}
