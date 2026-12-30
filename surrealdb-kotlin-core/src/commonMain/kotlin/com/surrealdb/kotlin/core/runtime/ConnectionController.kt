package com.surrealdb.kotlin.core.runtime

import com.surrealdb.kotlin.core.api.AuthTokens
import com.surrealdb.kotlin.core.api.ConnectionEvent
import com.surrealdb.kotlin.core.api.Feature
import com.surrealdb.kotlin.core.api.IsolationLevel
import com.surrealdb.kotlin.core.api.ServerVersion
import com.surrealdb.kotlin.core.api.Surreal
import com.surrealdb.kotlin.core.api.asAuthTokensOrNull
import com.surrealdb.kotlin.core.api.error.SurrealFeatureNotSupportedException
import com.surrealdb.kotlin.core.api.error.SurrealLiveQueryException
import com.surrealdb.kotlin.core.api.error.SurrealProtocolException
import com.surrealdb.kotlin.core.api.live.LiveNotification
import com.surrealdb.kotlin.core.api.live.LiveQueryFailure
import com.surrealdb.kotlin.core.api.live.LiveQuerySubscription
import com.surrealdb.kotlin.core.api.query.BoundQuery
import com.surrealdb.kotlin.core.runtime.codec.Codec
import com.surrealdb.kotlin.core.runtime.engine.Engine
import com.surrealdb.kotlin.core.runtime.engine.HttpEngine
import com.surrealdb.kotlin.core.runtime.engine.LiveQuerySource
import com.surrealdb.kotlin.core.runtime.engine.LiveQuerySpec
import com.surrealdb.kotlin.core.runtime.engine.SessionSnapshot
import com.surrealdb.kotlin.core.runtime.engine.WebSocketEngine
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.websocket.WebSockets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Clock
import kotlin.uuid.Uuid

internal class MutableSessionState {
    var namespace: String? = null
    var database: String? = null
    var accessToken: String? = null
    var refreshToken: String? = null
    var variables: MutableMap<String, JsonElement> = mutableMapOf()
    var renewalJob: Job? = null
    var renewalMutex = Mutex()

    fun fork(): MutableSessionState =
        MutableSessionState().also {
            it.namespace = namespace
            it.database = database
            it.accessToken = accessToken
            it.refreshToken = refreshToken
            it.variables = variables.toMutableMap()
            it.renewalMutex = renewalMutex
        }
}

private fun engineFor(
    config: Surreal.Config,
    httpClient: HttpClient,
    codec: Codec,
    scope: CoroutineScope,
    currentSession: suspend (String) -> SessionSnapshot?,
): Engine =
    when {
        isWsUrl(config.url) -> WebSocketEngine(config, httpClient, codec, scope, currentSession)
        else -> HttpEngine(config, httpClient, codec, scope)
    }

internal class ConnectionController(
    val config: Surreal.Config,
    engineFor: (
        Surreal.Config,
        HttpClient,
        Codec,
        CoroutineScope,
        suspend (String) -> SessionSnapshot?,
    ) -> Engine = ::engineFor,
) : AutoCloseable {
    private val ownsHttpClient = config.httpClientFactory == null
    private val httpClient: HttpClient = config.httpClientFactory?.invoke(config) ?: defaultHttpClient(config)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val engine: Engine = engineFor(config, httpClient, Codec(config), scope, ::snapshotOrNull)

    val features: Set<Feature> get() = engine.features
    val events: SharedFlow<ConnectionEvent> get() = engine.events
    val activeLiveQueries: StateFlow<Set<String>> get() = engine.activeLiveQueries
    val liveNotifications: SharedFlow<LiveNotification> get() = engine.liveNotifications
    val liveFailures: SharedFlow<LiveQueryFailure> get() = engine.liveFailures

    suspend fun trackLive(
        sessionId: String,
        liveQueryId: String,
        statement: BoundQuery,
    ) {
        val bindings = snapshot(sessionId).bind(statement.bindingsAsJsonObject())
        engine.trackLiveQuery(
            liveQueryId,
            LiveQuerySource(LiveQuerySpec.Statement(statement.surql, bindings), sessionId) { snapshot(sessionId) },
        )
    }

    private val sessionsMutex = Mutex()
    private val sessions = mutableMapOf<String, MutableSessionState>()

    init {
        if (config.autoConnect) {
            scope.launch { engine.start() }
        }
    }

    suspend fun connect() {
        engine.start()
    }

    suspend fun newSession(): String {
        val id = randomId()
        sessionsMutex.withLock { sessions[id] = MutableSessionState() }
        return id
    }

    suspend fun forkSession(sessionId: String): String {
        val id = randomId()
        sessionsMutex.withLock {
            val source = sessions[sessionId] ?: error("Unknown session $sessionId")
            sessions[id] = source.fork().also { it.scheduleRenewal(id) }
        }
        return id
    }

    suspend fun removeSession(sessionId: String) {
        sessionsMutex.withLock {
            sessions.remove(sessionId)?.renewalJob?.cancel()
        }
        engine.closeSession(sessionId)
    }

    suspend fun failLiveQueries(
        sessionId: String,
        reason: String,
    ): Unit = engine.failLiveQueries(sessionId, SurrealLiveQueryException(reason))

    suspend fun holdTokens(
        sessionId: String,
        tokens: AuthTokens,
    ) {
        var previous: String? = null
        update(sessionId) {
            previous = accessToken
            hold(sessionId, tokens)
        }
        if (previous?.let { isSameUser(it, tokens.accessToken) } != true) {
            failLiveQueries(sessionId, "The session signed in as another user, which ends its live queries")
        }
    }

    suspend fun supports(feature: Feature): Boolean =
        feature in engine.features && versionFor(feature)?.let(feature::isIn) != false

    fun requireTransport(feature: Feature) {
        if (feature in engine.features) return
        val other = if (isWsUrl(config.url)) "an http:// or https://" else "a ws:// or wss://"
        throw SurrealFeatureNotSupportedException(
            "${feature.name} needs $other connection; this client is on ${config.url}",
        )
    }

    suspend fun requireFeature(feature: Feature) {
        requireTransport(feature)
        versionFor(feature)?.let(feature::requireIn)
    }

    private suspend fun versionFor(feature: Feature): ServerVersion? =
        if (feature.dependsOnVersion) engine.serverVersion() else null

    suspend fun health(): Boolean = engine.health()

    suspend fun ping(sessionId: String): Unit = engine.ping(snapshot(sessionId))

    suspend fun version(): String = engine.version()

    suspend fun sessions(): Set<Uuid> {
        requireFeature(Feature.Sessions)
        return engine.sessions()
    }

    suspend fun use(
        sessionId: String,
        namespace: String?,
        database: String?,
    ): JsonElement = engine.use(namespace, database, snapshot(sessionId))

    suspend fun signup(
        sessionId: String,
        params: JsonObject,
    ): JsonElement = engine.signup(params, withoutToken(sessionId))

    suspend fun signin(
        sessionId: String,
        params: JsonObject,
    ): JsonElement = engine.signin(params, withoutToken(sessionId))

    suspend fun authenticate(
        sessionId: String,
        token: String,
    ): JsonElement = engine.authenticate(token, withoutToken(sessionId))

    private suspend fun refresh(
        sessionId: String,
        tokens: JsonObject,
    ): JsonElement {
        requireFeature(Feature.RefreshTokens)
        return engine.refresh(tokens, withoutToken(sessionId))
    }

    suspend fun invalidate(sessionId: String): JsonElement =
        signOut(sessionId, { engine.invalidate(withoutToken(sessionId)) })

    suspend fun reset(sessionId: String): JsonElement =
        signOut(sessionId, { engine.reset(withoutToken(sessionId)) }) {
            namespace = null
            database = null
            variables.clear()
        }

    private suspend fun signOut(
        sessionId: String,
        send: suspend () -> JsonElement,
        clear: MutableSessionState.() -> Unit = {},
    ): JsonElement {
        var before: String? = null
        update(sessionId) { before = refreshToken }
        val result = send()
        var renewedMeanwhile = false
        update(sessionId) {
            renewedMeanwhile = refreshToken != before
            accessToken = null
            refreshToken = null
            renewalJob?.cancel()
            renewalJob = null
            clear()
        }
        return if (renewedMeanwhile) send() else result
    }

    suspend fun query(
        sessionId: String,
        sql: String,
        vars: JsonObject,
        txn: String? = null,
        trace: List<String> = emptyList(),
    ): JsonElement {
        if (trace.isNotEmpty()) requireFeature(Feature.QueryTrace)
        val session = snapshot(sessionId)
        return engine.query(sql, session.bind(vars).takeIf { it.isNotEmpty() }, session, txn, trace)
    }

    suspend fun sql(
        sessionId: String,
        method: String,
        sql: String,
        params: JsonObject,
        txn: String? = null,
    ): JsonElement {
        requireFeature(Feature.SqlDialects)
        val session = snapshot(sessionId)
        return engine.sql(method, sql, session.bind(params), session, txn)
    }

    private fun SessionSnapshot.bind(vars: JsonObject) = JsonObject(variables + vars)

    suspend fun begin(
        sessionId: String,
        readOnly: Boolean,
        isolation: IsolationLevel?,
    ): String {
        requireFeature(Feature.Transactions)
        if (readOnly || isolation != null) requireFeature(Feature.TransactionOptions)
        return engine.begin(readOnly, isolation, snapshot(sessionId))
    }

    suspend fun commit(
        sessionId: String,
        txnId: String,
    ) {
        requireFeature(Feature.Transactions)
        engine.commit(txnId, snapshot(sessionId))
    }

    suspend fun cancel(
        sessionId: String,
        txnId: String,
    ) {
        requireFeature(Feature.Transactions)
        engine.cancel(txnId, snapshot(sessionId))
    }

    suspend fun live(
        sessionId: String,
        table: String,
        diff: Boolean?,
    ): LiveQuerySubscription {
        requireFeature(Feature.LiveQueries)
        return engine.liveQuery(table, diff) { snapshot(sessionId) }
    }

    suspend fun kill(
        sessionId: String,
        liveQueryId: String,
    ): JsonElement = engine.kill(liveQueryId, snapshot(sessionId))

    suspend fun exportSurql(sessionId: String): String {
        requireFeature(Feature.ExportImport)
        return engine.exportSurql(snapshot(sessionId))
    }

    suspend fun importSurql(
        sessionId: String,
        surql: String,
    ) {
        requireFeature(Feature.ExportImport)
        engine.importSurql(surql, snapshot(sessionId))
    }

    suspend fun snapshot(sessionId: String): SessionSnapshot =
        snapshotOrNull(sessionId) ?: error("Unknown session $sessionId")

    private suspend fun snapshotOrNull(sessionId: String): SessionSnapshot? =
        sessionsMutex.withLock {
            val s = sessions[sessionId] ?: return null
            SessionSnapshot(
                id = sessionId,
                token = s.accessToken,
                namespace = s.namespace,
                database = s.database,
                variables = s.variables.toMap(),
            )
        }

    private suspend fun withoutToken(sessionId: String): SessionSnapshot = snapshot(sessionId).copy(token = null)

    /**
     * The namespace and database the session's token was issued for, or null
     * when the session holds no token. Either half is null when the token does
     * not carry it.
     */
    suspend fun tokenNamespaceAndDatabase(sessionId: String): Pair<String?, String?>? =
        snapshot(sessionId).token?.let(::jwtNamespaceAndDatabase)

    suspend fun update(
        sessionId: String,
        block: MutableSessionState.() -> Unit,
    ) {
        sessionsMutex.withLock {
            sessions[sessionId]?.block()
        }
    }

    private fun MutableSessionState.hold(
        sessionId: String,
        tokens: AuthTokens,
    ) {
        accessToken = tokens.accessToken
        refreshToken = tokens.refreshToken
        scheduleRenewal(sessionId)
    }

    private fun MutableSessionState.scheduleRenewal(sessionId: String) {
        renewalJob?.cancel()
        if (refreshToken == null) return
        val expiryMs = accessToken?.let(::parseJwtExpiryMillis) ?: return
        val remainingMs = expiryMs - Clock.System.now().toEpochMilliseconds()
        val delayMs = renewalDelayMillis(remainingMs, config.tokenRenewalLeadMillis)
        renewalJob =
            scope.launch {
                delay(delayMs)
                try {
                    renewalMutex.withLock { withContext(NonCancellable) { renew(sessionId) } }
                } catch (cause: Throwable) {
                    ensureActive()
                    engine.publishEvent(ConnectionEvent.Error(cause))
                }
            }
    }

    private suspend fun renew(sessionId: String) {
        val (access, refresh) =
            sessionsMutex.withLock { sessions[sessionId]?.run { accessToken to refreshToken } }
                ?: return
        if (access == null || refresh == null) return
        val pair =
            buildJsonObject {
                put("access", access)
                put("refresh", refresh)
            }
        try {
            val renewed =
                withTimeout(config.connectLimitMillis) { refresh(sessionId, pair) }.asAuthTokensOrNull()
                    ?: throw SurrealProtocolException("refresh did not return a token")
            sessionsMutex.withLock {
                sessions.filterValues { it.refreshToken == refresh }.forEach { (id, holder) ->
                    holder.hold(id, renewed)
                }
            }
        } finally {
            val signedOutMeanwhile = snapshotOrNull(sessionId)?.let { it.token == null } ?: false
            if (signedOutMeanwhile) engine.invalidate(withoutToken(sessionId))
        }
    }

    private val shutdown =
        scope.launch(start = CoroutineStart.LAZY) {
            sessionsMutex.withLock {
                sessions.values.forEach { it.renewalJob?.cancel() }
                sessions.clear()
            }
            engine.close()
            if (ownsHttpClient) httpClient.close()
            scope.cancel()
        }

    override fun close() {
        shutdown.start()
    }

    private fun defaultHttpClient(config: Surreal.Config): HttpClient =
        HttpClient(defaultHttpClientEngine()) {
            install(WebSockets)
            install(HttpTimeout) {
                requestTimeoutMillis = config.requestLimitMillis ?: HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                connectTimeoutMillis = config.connectLimitMillis
                socketTimeoutMillis = config.requestLimitMillis ?: HttpTimeoutConfig.INFINITE_TIMEOUT_MS
            }
            expectSuccess = false
        }
}
