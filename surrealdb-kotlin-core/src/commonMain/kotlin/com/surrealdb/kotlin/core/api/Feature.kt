package com.surrealdb.kotlin.core.api

import com.surrealdb.kotlin.core.api.error.SurrealFeatureNotSupportedException

/**
 * Something a connection may be able to do, depending on its transport and on
 * the version of the server. [Surreal.features] answers for the transport and
 * [Surreal.supports] for both.
 */
public enum class Feature(
    internal val since: ServerVersion? = null,
    internal val until: ServerVersion? = null,
) {
    LiveQueries,

    /** SurrealDB 3.0.0 or later. */
    Transactions(since = ServerVersion(3, 0, 0)),

    /**
     * A read-only transaction, or one at a chosen [IsolationLevel]. SurrealDB
     * 4.0.0 or later.
     */
    TransactionOptions(since = ServerVersion(4, 0, 0)),

    /** SurrealDB 3.0.0 or later. */
    Sessions(since = ServerVersion(3, 0, 0)),

    /** SurrealDB 3.0.0 or later. */
    RefreshTokens(since = ServerVersion(3, 0, 0)),

    ExportImport,

    @Deprecated("SurrealDB 4.0 removed SurrealML, and this driver never implemented it.")
    SurrealML(until = ServerVersion(4, 0, 0)),

    /** SurrealDB 3.3.0 or later. This driver does not implement it yet. */
    QueryStreaming(since = ServerVersion(3, 3, 0)),

    /** SurrealDB 4.0.0 or later. This driver does not implement it yet. */
    SqlDialects(since = ServerVersion(4, 0, 0)),

    /** SurrealDB 4.0.0 or later. This driver does not implement it yet. */
    QueryTrace(since = ServerVersion(4, 0, 0)),
    ;

    internal val dependsOnVersion: Boolean get() = since != null || until != null

    internal fun isIn(version: ServerVersion): Boolean =
        (since == null || version >= since) && (until == null || version < until)

    internal fun requireIn(version: ServerVersion) {
        if (isIn(version)) return
        val range = listOfNotNull(since?.let { "$it or later" }, until?.let { "below $it" })
        throw SurrealFeatureNotSupportedException(
            "$name needs SurrealDB ${range.joinToString(" and ")}; this server is $version",
        )
    }
}
