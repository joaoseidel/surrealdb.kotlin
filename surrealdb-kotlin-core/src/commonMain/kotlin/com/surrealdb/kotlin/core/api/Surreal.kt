package com.surrealdb.kotlin.core.api

import com.surrealdb.kotlin.core.api.error.SurrealFeatureNotSupportedException
import com.surrealdb.kotlin.core.api.error.SurrealLiveQueryException
import com.surrealdb.kotlin.core.api.error.SurrealUnsupportedVersionException
import com.surrealdb.kotlin.core.runtime.ConnectionController
import io.ktor.client.HttpClient
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlin.uuid.Uuid

/**
 * A connection to SurrealDB.
 *
 * The client owns the transport and nothing else: it connects, reports what the
 * engine can do, and hands out sessions. Namespace, database, auth and session
 * variables all live on a [Session], obtained from [session]; the client is not
 * itself one, so there is no ambient context for a query to pick up by accident.
 */
public class Surreal private constructor(
    public val config: Config,
    private val controller: ConnectionController,
) : AutoCloseable {
    public constructor(config: Config) : this(config, ConnectionController(config))

    /** Stream of connection lifecycle events from the underlying engine. */
    public val connectionEvents: SharedFlow<ConnectionEvent>
        get() = controller.events

    /** The live queries running on this connection. */
    public val activeLiveQueries: StateFlow<Set<String>>
        get() = controller.activeLiveQueries

    /** What this driver can do over the transport the URL names, whatever the server. See [supports]. */
    public val features: Set<Feature>
        get() = controller.features

    /**
     * Whether [feature] works on this connection: the transport has it and the
     * server's version does too. Asks the server for its version when that is not
     * known yet. A server that refuses to name its version is taken to have it.
     */
    public suspend fun supports(feature: Feature): Boolean = controller.supports(feature)

    /**
     * Ask `GET /health`, over HTTP for a WebSocket connection too. False when the
     * server answers that it cannot serve, because its storage fails or it is out
     * of memory. Anything else throws, such as a server that cannot be reached or
     * one that denies the route. Sends no token. [Session.ping] asks through the
     * connection itself.
     */
    public suspend fun health(): Boolean = controller.health()

    /**
     * Eagerly establish the connection. Calling this is only required when the
     * client was constructed with `autoConnect = false`.
     */
    public suspend fun connect() {
        controller.connect()
    }

    /**
     * Open a session on this connection. Sessions share the transport and
     * nothing else; each has its own namespace, database, auth token and
     * variables.
     *
     * Nothing is sent here. Over WebSocket the server learns of the session with
     * its first request, and holds 255 of them per connection unless
     * `SURREAL_WEBSOCKET_MAX_ATTACHED_SESSIONS` says otherwise. Past that the
     * request fails with "Method not allowed", so close the ones you are done with.
     */
    public suspend fun session(): Session = Session(controller, controller.newSession())

    /**
     * Ask the server for the [Session.id] of every session it holds for this
     * connection. A session is one of them from its first request until
     * [closeSession], through a reconnect too. WebSocket only; over HTTP it throws
     * [SurrealFeatureNotSupportedException] before anything is sent.
     */
    public suspend fun sessions(): Set<Uuid> = controller.sessions()

    /**
     * Discard a session, cancelling any token-renewal job it scheduled. Over
     * WebSocket the server drops its side too, and with it the session's live
     * queries, whose collectors fail with a [SurrealLiveQueryException].
     */
    public suspend fun closeSession(session: Session) {
        controller.removeSession(session.sessionId)
    }

    public override fun close() {
        controller.close()
    }

    public data class Config(
        val url: String,
        val json: Json =
            Json {
                ignoreUnknownKeys = true
                isLenient = true
                explicitNulls = true
            },
        val autoAuthenticate: Boolean = false,
        val credentialProvider: (suspend () -> Credentials?)? = null,
        val httpClientFactory: ((Config) -> HttpClient)? = null,
        /**
         * How long a request may take before it fails, the wait for a connection
         * included. 0, the default, is no limit, so a long query is not cut off.
         * Connecting gives up after this long as well, or after 30 seconds when it
         * is 0.
         */
        val requestTimeoutMillis: Long = 0,
        /**
         * How a dropped WebSocket is opened again. A request still waiting for its
         * answer is sent again on the new socket, after its session's token,
         * namespace and database. The server may have run it before the socket
         * dropped, so a write can run twice.
         */
        val reconnect: ReconnectConfig = ReconnectConfig(),
        /**
         * Schedule automatic JWT renewal this many milliseconds before the access
         * token's `exp` claim, or halfway through what is left of a token that lives
         * no longer than this. Ignored when no refresh token is available. A renewal
         * that fails is published as [ConnectionEvent.Error].
         */
        val tokenRenewalLeadMillis: Long = 60_000,
        /**
         * Connect to the engine eagerly during `Surreal` construction.
         * Default is true to mirror surrealdb.js behavior.
         */
        val autoConnect: Boolean = true,
        /**
         * Refuse a server outside SurrealDB 3.0.0 to below 5.0.0 with a
         * [SurrealUnsupportedVersionException]. A pre-release or nightly build counts
         * as the release it leads to. The version is asked for when a WebSocket opens
         * and before the first HTTP request. A server that refuses to name its version
         * is let through.
         */
        val versionCheck: Boolean = true,
    )
}
