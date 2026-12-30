package com.surrealdb.kotlin.core.api

import com.surrealdb.kotlin.core.api.data.LiveQueryFilter
import com.surrealdb.kotlin.core.api.data.LiveQueryTarget
import com.surrealdb.kotlin.core.api.data.Row
import com.surrealdb.kotlin.core.api.error.SurrealFeatureNotSupportedException
import com.surrealdb.kotlin.core.api.error.SurrealLiveQueryException
import com.surrealdb.kotlin.core.api.error.SurrealRpcException
import com.surrealdb.kotlin.core.api.live.LiveMode
import com.surrealdb.kotlin.core.api.live.LiveQueryEvent
import com.surrealdb.kotlin.core.api.live.LiveQuerySubscription
import com.surrealdb.kotlin.core.api.live.liveEventFlow
import com.surrealdb.kotlin.core.api.live.toLiveStatement
import com.surrealdb.kotlin.core.api.query.BoundQuery
import com.surrealdb.kotlin.core.api.query.QueryContext
import com.surrealdb.kotlin.core.api.query.SqlResult
import com.surrealdb.kotlin.core.api.query.TraceKind
import com.surrealdb.kotlin.core.api.query.TracedStatement
import com.surrealdb.kotlin.core.api.query.firstQueryResult
import com.surrealdb.kotlin.core.api.query.queryRows
import com.surrealdb.kotlin.core.api.query.sqlParameters
import com.surrealdb.kotlin.core.api.query.sqlResult
import com.surrealdb.kotlin.core.api.query.tracedStatements
import com.surrealdb.kotlin.core.api.query.wireName
import com.surrealdb.kotlin.core.runtime.ConnectionController
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.serializer
import kotlin.uuid.Uuid

/**
 * A namespace, database, auth token and set of variables on a [Surreal]
 * connection.
 *
 * Obtained from [Surreal.session]. Sessions on one client share the transport
 * and nothing else, so signing in on one leaves the others untouched.
 *
 * A session that signs in as another user loses the live queries it started
 * before: their collectors fail with a [SurrealLiveQueryException]. Signing in as
 * the same user keeps them.
 */
public class Session internal constructor(
    internal val controller: ConnectionController,
    internal val sessionId: String,
) : QueryContext {
    /** What the server calls this session over WebSocket, as listed by [Surreal.sessions]. */
    public val id: Uuid get() = Uuid.parse(sessionId)

    /**
     * Open a session that starts as a copy of this one: its namespace, database,
     * token and variables. From then on each changes on its own, and signing out of
     * one leaves the other signed in. Live queries and transactions stay with this
     * session.
     *
     * The two hold the same refresh token, which SurrealDB takes only once, so a
     * renewal by either gives both the new tokens.
     *
     * Nothing is sent here, over HTTP as over WebSocket. Close the fork with
     * [Surreal.closeSession], as any session.
     */
    public suspend fun forkSession(): Session = Session(controller, controller.forkSession(sessionId))

    /** Current namespace for this session, or null if none has been selected. */
    public suspend fun namespace(): String? = controller.snapshot(sessionId).namespace

    /** Current database for this session, or null if none has been selected. */
    public suspend fun database(): String? = controller.snapshot(sessionId).database

    /** Current access token for this session, or null if not authenticated. */
    public suspend fun accessToken(): String? = controller.snapshot(sessionId).token

    /**
     * Answer true once the server has answered the `ping` RPC. It never answers
     * false: a transport, authentication or RPC failure throws instead.
     */
    public suspend fun ping(): Boolean {
        withAutoAuthRetry { controller.ping(sessionId) }
        return true
    }

    /**
     * The server's build string, `surrealdb-3.2.4+…`. Sends no token, namespace or
     * database, and answers for a server the driver does not support too.
     */
    public suspend fun version(): String = controller.version()

    /** A name that is not there is not an error. See [Namespace]. */
    public suspend fun use(
        namespace: Namespace,
        database: Database,
    ): JsonElement = select(namespace.value, database.value)

    /**
     * Select [namespace] and leave no database selected, which is what SurrealDB
     * does for `use [ns, null]`: a database belongs to a namespace, so choosing
     * one drops the other. Read the pair back with [Session.namespace] and
     * [Session.database]. As root, a namespace that does not exist is defined.
     */
    public suspend fun use(namespace: Namespace) {
        select(namespace.value, null)
    }

    /**
     * Select [database] inside the namespace this session already has, sending
     * `use [namespace, db]`. Throws [IllegalStateException] before anything is
     * sent when no namespace is selected: SurrealDB clears the namespace before it
     * refuses `use [null, db]`, and the driver would have no record of that.
     */
    public suspend fun use(database: Database) {
        val namespace =
            checkNotNull(namespace()) {
                "use(Database) needs a namespace on this session; call use(Namespace), use(Namespace, Database) or useDefaults() first"
            }
        select(namespace, database.value)
    }

    /**
     * Select the namespace and database this session's token was issued for, when
     * nothing is selected yet. A pair chosen with [use] stays. A token without a
     * namespace claim (root) selects the server's `DEFINE CONFIG DEFAULT` pair, read
     * from `INFO FOR ROOT`, and nothing when the server has none. Read the outcome
     * with [Session.namespace] and [Session.database]. Throws [IllegalStateException]
     * when the session holds no token.
     */
    public suspend fun useDefaults() {
        if (namespace() != null) return
        val claims =
            checkNotNull(controller.tokenNamespaceAndDatabase(sessionId)) {
                "useDefaults() reads the namespace and database from this session's token; sign in or authenticate first"
            }
        val (namespace, database) = claims.takeIf { it.first != null } ?: serverDefaults()
        if (namespace == null) return
        select(namespace, database)
    }

    private suspend fun serverDefaults(): Pair<String?, String?> {
        val defaults =
            query(BoundQuery().appendLiteral("INFO FOR ROOT"))
                .firstOrNull()
                ?.content
                ?.get("defaults") as? JsonObject
                ?: return null to null

        fun name(key: String): String? = (defaults[key] as? JsonPrimitive)?.contentOrNull
        return name("namespace") to name("database")
    }

    private suspend fun select(
        namespace: String?,
        database: String?,
    ): JsonElement {
        val result = withAutoAuthRetry { controller.use(sessionId, namespace, database) }
        controller.update(sessionId) {
            this.namespace = namespace
            this.database = database
        }
        return result
    }

    public suspend fun whoami(): Row? =
        try {
            query(BoundQuery().appendLiteral("SELECT * FROM ONLY \$auth")).firstOrNull()
        } catch (cause: com.surrealdb.kotlin.core.api.error.SurrealRpcException) {
            // v3.0.5 emits this when `$auth` resolves to zero rows; the
            // semantically-correct return is "no auth record bound".
            if (cause.message?.contains("single result output", ignoreCase = true) == true) {
                null
            } else {
                throw cause
            }
        }

    /**
     * Register a record through its access method and hold the token it
     * returns, or null where the method issues none. A refusal is an error
     * rather than a null.
     */
    public suspend fun signup(credentials: Credentials.ForSignUp): AuthTokens? {
        val result = withAutoAuthRetry { controller.signup(sessionId, credentials.toParams()) }
        applyTokenResult(result)
        return result.asAuthTokensOrNull()
    }

    /**
     * Authenticate this session and hold the token it returns.
     *
     * Answers with the token the session now holds, or null where the access
     * method issues none — a system user on some versions. A refusal is an
     * error rather than a null.
     *
     * A password containing something the parser reads as a record id, such as
     * `note: remember the milk`, cannot be used at all. The RPC turns a bound
     * string into a record before anything type-checks it, so the call fails
     * with `Expected string, got record`.
     */
    public suspend fun signin(credentials: Credentials.ForSignIn): AuthTokens? {
        val result = withAutoAuthRetry { controller.signin(sessionId, credentials.toParams()) }
        applyTokenResult(result)
        return result.asAuthTokensOrNull()
    }

    public suspend fun authenticate(token: String): JsonElement {
        val result = withAutoAuthRetry { controller.authenticate(sessionId, token) }
        holdTokens(AuthTokens(token, null))
        return result
    }

    /**
     * Sign out. SurrealDB ends the session's live queries without saying so, so
     * their collectors fail with a [SurrealLiveQueryException]. Signing in again
     * does not bring them back.
     */
    public suspend fun invalidate(): JsonElement {
        val result = withAutoAuthRetry { controller.invalidate(sessionId) }
        controller.failLiveQueries(sessionId, "The session signed out, which ends its live queries")
        return result
    }

    /**
     * Clear the session's token, namespace, database and variables. Ends its
     * live queries, as [invalidate] does.
     */
    public suspend fun reset(): JsonElement {
        val result = withAutoAuthRetry { controller.reset(sessionId) }
        controller.failLiveQueries(sessionId, "The session was reset, which ends its live queries")
        return result
    }

    @PublishedApi
    internal suspend fun setVariable(
        key: String,
        value: JsonElement,
    ): JsonElement {
        controller.update(sessionId) { variables[key] = value }
        return JsonNull
    }

    /**
     * Bind [value] to the session variable [key], so `$key` names it in every
     * statement this session sends until [unset] removes it or [reset] clears
     * them all. A statement that binds the same name itself uses its own value.
     *
     * Nothing is sent here and the answer is always [JsonNull]: the driver keeps
     * the variable and sends it with each query. A name SurrealDB reserves, such as
     * `auth`, is therefore refused by the first query rather than by this call.
     *
     * The value is encoded by its Kotlin type with this session's serializer,
     * so a variable is bound the way a field is assigned rather than assembled
     * as a [JsonElement].
     *
     * Written in backticks at the call site as well, because it is named for
     * the `let` RPC method and `let` is a soft keyword in Kotlin.
     */
    @Suppress("ktlint:standard:function-naming")
    public suspend inline fun <reified V> `let`(
        key: String,
        value: V,
    ): JsonElement = setVariable(key, json.encodeToJsonElement(serializer<V>(), value))

    /** Stop sending the variable [key] that [let] bound. Always answers [JsonNull]. */
    public suspend fun unset(key: String): JsonElement {
        controller.update(sessionId) { variables.remove(key) }
        return JsonNull
    }

    /**
     * The namespace and database this session is using, as the SurrealQL text
     * SurrealDB writes for `GET /export`: an `OPTION IMPORT;` first, then each
     * table's definitions and an `INSERT` of its records. Feed it back through
     * [importSurql]. HTTP only; over WebSocket it throws
     * [SurrealFeatureNotSupportedException] before anything is sent. A database
     * the server does not have exports as an empty string.
     */
    public suspend fun exportSurql(): String = withAutoAuthRetry { controller.exportSurql(sessionId) }

    /**
     * Run [surql] through `POST /import` against this session's namespace and
     * database. SurrealDB accepts an import only when its first statement is
     * `OPTION IMPORT;`, which switches off events, field processing and result
     * output for the run; text without it is refused with the server's message.
     * Statements run one by one and are not a transaction: a statement that fails
     * at runtime is reported and the rest still run, one that cannot parse stops
     * the rest. Throws the first failed statement typed by its kind, with every
     * failed statement in [SurrealRpcException.data]. HTTP only, as [exportSurql].
     */
    public suspend fun importSurql(surql: String): Unit = withAutoAuthRetry { controller.importSurql(sessionId, surql) }

    /** Dispatch a pre-built [BoundQuery] via the `query` RPC. */
    override suspend fun queryValues(bound: BoundQuery): List<Row> = queryRows(json, queryJson(bound))

    private suspend fun queryJson(bound: BoundQuery): JsonElement =
        withAutoAuthRetry {
            controller.query(
                sessionId = sessionId,
                sql = bound.surql,
                vars = bound.bindingsAsJsonObject(),
            )
        }

    /**
     * As [query], keeping the statements apart and answering with what each one
     * reported about the graph it walked. [kinds] is what to report, and every
     * kind when left out. A query built with the typed builders goes in through its
     * `compile()`.
     *
     * Needs [Feature.QueryTrace].
     */
    public suspend fun queryTraced(
        bound: BoundQuery,
        kinds: Set<TraceKind> = TraceKind.entries.toSet(),
    ): List<TracedStatement> = tracedStatements(json, withAutoAuthRetry { queryTracedJson(bound, kinds) })

    internal suspend fun queryTracedJson(
        bound: BoundQuery,
        kinds: Set<TraceKind>,
        txn: String? = null,
    ): JsonElement {
        require(kinds.isNotEmpty()) { "Name at least one kind to trace, or use query()" }
        return controller.query(
            sessionId = sessionId,
            sql = bound.surql,
            vars = bound.bindingsAsJsonObject(),
            txn = txn,
            trace = kinds.map { it.wireName },
        )
    }

    /**
     * Run PostgreSQL text on this session. `$1` takes the first of [params], `$2`
     * the second. A parameter without a value is NULL and not an error.
     *
     * ```
     * db.pgsql("SELECT name FROM person WHERE age > $1", 18).rows()
     * ```
     *
     * A statement that fails does not throw here. It is an entry of the result with
     * its SQLSTATE, and [SqlResult.rows] and [SqlResult.orThrow] throw it.
     *
     * Several statements in one text run one by one and are not a transaction, not
     * even between `BEGIN` and `COMMIT`. For a transaction use
     * [com.surrealdb.kotlin.core.api.transaction], or send `BEGIN`, each statement and
     * `COMMIT` as calls of their own. Both need a WebSocket. If the connection drops
     * after such a `BEGIN`, the next call throws a
     * [com.surrealdb.kotlin.core.api.error.SurrealTransportException].
     *
     * On a table without defined fields, `SELECT *` has the columns of its first row
     * only, so name the columns to read. SurrealDB reads a string that looks like a
     * record id, a date or a uuid as one.
     *
     * Needs [Feature.SqlDialects].
     */
    public suspend fun pgsql(
        sql: String,
        vararg params: Any?,
    ): SqlResult = sqlResult(json, withAutoAuthRetry { sqlJson("pgsql", sql, params) })

    /**
     * Run MySQL text on this session. Each `?` takes the next of [params]. The rest
     * is as in [pgsql].
     *
     * `USE` does not last: the next request runs on this session's own database
     * again. Switch with [use].
     */
    public suspend fun mysql(
        sql: String,
        vararg params: Any?,
    ): SqlResult = sqlResult(json, withAutoAuthRetry { sqlJson("mysql", sql, params) })

    internal suspend fun sqlJson(
        method: String,
        sql: String,
        params: Array<out Any?>,
        txn: String? = null,
    ): JsonElement = controller.sql(sessionId, method, sql, sqlParameters(params), txn)

    public suspend fun live(
        table: LiveQueryTarget,
        mode: LiveMode = LiveMode.Records,
    ): LiveQuerySubscription =
        withAutoAuthRetry { controller.live(sessionId, table.liveQueryTableName, mode.wantsDiff) }

    public suspend fun live(
        table: String,
        mode: LiveMode = LiveMode.Records,
    ): LiveQuerySubscription = withAutoAuthRetry { controller.live(sessionId, table, mode.wantsDiff) }

    public fun <S : LiveQueryTarget> live(
        table: S,
        filter: S.() -> LiveQueryFilter,
    ): Flow<LiveQueryEvent<Row>> {
        controller.requireTransport(Feature.LiveQueries)
        val compiledFilter = table.filter()
        val statement =
            BoundQuery()
                .appendLiteral("LIVE SELECT * FROM type::table(")
                .bind(kotlinx.serialization.json.JsonPrimitive(table.liveQueryTableName))
                .appendLiteral(")")
                .appendLiteral(" WHERE ")
                .appendFragment(
                    compiledFilter.liveQuerySurql,
                    compiledFilter.liveQueryBindings,
                )
        return liveEvents(statement) { Row(json, it.jsonObject) }
    }

    public fun <T> liveEvents(
        spec: String,
        decode: (JsonElement) -> T,
    ): Flow<LiveQueryEvent<T>> {
        controller.requireTransport(Feature.LiveQueries)
        return liveEvents(BoundQuery().appendLiteral(toLiveStatement(spec)), decode)
    }

    /**
     * As [liveEvents] with a text, for a complete `LIVE SELECT` that carries bindings.
     * The bindings are sent again with it when the connection comes back.
     */
    public fun <T> liveEvents(
        statement: BoundQuery,
        decode: (JsonElement) -> T,
    ): Flow<LiveQueryEvent<T>> {
        controller.requireTransport(Feature.LiveQueries)
        return liveEventFlow(
            notifications = controller.liveNotifications,
            failures = controller.liveFailures,
            start = {
                val id = firstQueryResult(queryJson(statement)).jsonPrimitive.content
                controller.trackLive(sessionId, id, statement)
                id
            },
            stop = { id -> kill(id) },
            decode = decode,
        )
    }

    /** As [liveEvents], decoding each record with this session's serializer. */
    public inline fun <reified T> liveEvents(spec: String): Flow<LiveQueryEvent<T>> = liveEvents(spec) { decode(it) }

    public suspend fun kill(liveQueryId: String): JsonElement =
        withAutoAuthRetry { controller.kill(sessionId, liveQueryId) }

    override val json: kotlinx.serialization.json.Json get() = controller.config.json

    public inline fun <reified T> decode(element: JsonElement): T = json.decodeFromJsonElement(element)

    private suspend fun applyTokenResult(result: JsonElement) {
        holdTokens(result.asAuthTokensOrNull() ?: return)
    }

    private suspend fun holdTokens(tokens: AuthTokens) {
        controller.holdTokens(sessionId, tokens)
    }

    private suspend fun <T> withAutoAuthRetry(
        allowRetry: Boolean = true,
        block: suspend () -> T,
    ): T =
        try {
            block()
        } catch (cause: com.surrealdb.kotlin.core.api.error.SurrealAuthenticationException) {
            if (!allowRetry || !controller.config.autoAuthenticate) throw cause
            val provider = controller.config.credentialProvider ?: throw cause
            val credential = provider() ?: throw cause
            applyAuthInput(credential)
            withAutoAuthRetry(allowRetry = false, block = block)
        }

    private suspend fun applyAuthInput(authInput: Credentials) {
        when (authInput) {
            is Credentials.ForSignIn -> {
                val result = controller.signin(sessionId, authInput.toParams())
                applyTokenResult(result)
            }

            is Credentials.Token -> {
                controller.authenticate(sessionId, authInput.token)
                holdTokens(AuthTokens(authInput.token, null))
            }
        }
    }
}

private val LiveMode.wantsDiff: Boolean
    get() =
        when (this) {
            LiveMode.Records -> false
            LiveMode.Diffs -> true
        }
