package com.surrealdb.kotlin.core.runtime.engine

import com.surrealdb.kotlin.core.api.ServerVersion
import com.surrealdb.kotlin.core.api.Surreal
import com.surrealdb.kotlin.core.api.error.ErrorKind
import com.surrealdb.kotlin.core.api.error.SurrealProtocolException
import com.surrealdb.kotlin.core.api.error.SurrealRpcException
import com.surrealdb.kotlin.core.api.error.SurrealTransportException
import com.surrealdb.kotlin.core.api.error.SurrealUnsupportedVersionException
import com.surrealdb.kotlin.core.runtime.connectLimitMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The version of one server, asked for once and shared by every request that
 * needs it. A failure reaches the requests waiting for it and is not kept.
 */
internal class ServerVersionCheck(
    private val config: Surreal.Config,
    private val scope: CoroutineScope,
    private val ask: suspend () -> String,
) {
    private val mutex = Mutex()
    private var answer: Deferred<String?>? = null

    /**
     * Null when the server refuses to name its version, or names none. Throws
     * [SurrealUnsupportedVersionException] unless [Surreal.Config.versionCheck]
     * is off.
     */
    suspend fun version(): ServerVersion? {
        val text = shared() ?: return null
        val version = ServerVersion.parse(text) ?: return null
        val supported = version >= ServerVersion.MINIMUM && version < ServerVersion.MAXIMUM
        if (config.versionCheck && !supported) {
            throw SurrealUnsupportedVersionException(
                version = text,
                minimum = ServerVersion.MINIMUM.toString(),
                maximum = ServerVersion.MAXIMUM.toString(),
            )
        }
        return version
    }

    private suspend fun shared(): String? {
        val asked =
            mutex.withLock {
                answer?.takeUnless { it.isCancelled } ?: scope.async { askWithinLimit() }.also { answer = it }
            }
        return try {
            asked.await()
        } catch (closed: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw SurrealTransportException("Engine has been closed", closed)
        }
    }

    private suspend fun askWithinLimit(): String? =
        try {
            withTimeoutOrNull(config.connectLimitMillis) { ask() }
                ?: throw SurrealTransportException(
                    "The server did not name its version within ${config.connectLimitMillis} ms",
                )
        } catch (refused: SurrealRpcException) {
            if (refused.kind is ErrorKind.NotAllowed || refused.kind is ErrorKind.NotFound) null else throw refused
        } catch (_: SurrealProtocolException) {
            null
        }
}
