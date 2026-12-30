package com.surrealdb.kotlin.core.api

import com.surrealdb.kotlin.core.api.data.Row
import com.surrealdb.kotlin.core.api.query.BoundQuery
import com.surrealdb.kotlin.core.api.query.QueryContext
import com.surrealdb.kotlin.core.api.query.SqlResult
import com.surrealdb.kotlin.core.api.query.TraceKind
import com.surrealdb.kotlin.core.api.query.TracedStatement
import com.surrealdb.kotlin.core.api.query.queryRows
import com.surrealdb.kotlin.core.api.query.sqlResult
import com.surrealdb.kotlin.core.api.query.tracedStatements
import kotlinx.serialization.json.Json

/**
 * A client-side SurrealDB transaction.
 *
 * Created by [Session.beginTransaction] (or the [transaction] block
 * extension). It is a [QueryContext], so the full CRUD API is available
 * inside the block and every statement is automatically scoped to this
 * transaction; the SDK passes the transaction id in the JSON-RPC envelope's
 * `txn` field, and the server applies the statement inside the transaction
 * without an explicit `BEGIN` round-trip.
 *
 * Either call [commit] or [cancel] before discarding; leaving a transaction
 * open will keep server resources allocated until it times out.
 */
public class Transaction internal constructor(
    private val session: Session,
    public val txnId: String,
) : QueryContext {
    override val json: Json get() = session.json

    override suspend fun queryValues(bound: BoundQuery): List<Row> =
        queryRows(
            json,
            session.controller.query(
                sessionId = session.sessionId,
                sql = bound.surql,
                vars = bound.bindingsAsJsonObject(),
                txn = txnId,
            ),
        )

    /** As [Session.queryTraced], inside this transaction. */
    public suspend fun queryTraced(
        bound: BoundQuery,
        kinds: Set<TraceKind> = TraceKind.entries.toSet(),
    ): List<TracedStatement> = tracedStatements(json, session.queryTracedJson(bound, kinds, txnId))

    /**
     * As [Session.pgsql], inside this transaction.
     *
     * A statement that fails leaves the transaction open, and [transaction] commits
     * what the others wrote unless something throws, so call [SqlResult.orThrow].
     * End the transaction with [commit] or [cancel]: a SQL `COMMIT` or `ROLLBACK` does
     * nothing to it.
     */
    public suspend fun pgsql(
        sql: String,
        vararg params: Any?,
    ): SqlResult = sqlResult(json, session.sqlJson("pgsql", sql, params, txnId))

    /** As [Session.mysql], inside this transaction and with what [pgsql] says about it. */
    public suspend fun mysql(
        sql: String,
        vararg params: Any?,
    ): SqlResult = sqlResult(json, session.sqlJson("mysql", sql, params, txnId))

    /** Commit the transaction. */
    public suspend fun commit() {
        session.controller.commit(session.sessionId, txnId)
    }

    /** Cancel the transaction, discarding all changes. */
    public suspend fun cancel() {
        session.controller.cancel(session.sessionId, txnId)
    }
}

/** How far a transaction is kept apart from the ones that run beside it. */
public enum class IsolationLevel {
    /**
     * Two transactions that write the same record cannot both commit. What
     * SurrealDB uses when no level is named.
     */
    Snapshot,

    /**
     * A transaction cannot commit either when another one changed what it read.
     * [Transaction.commit] then throws an exception whose
     * `isTransactionConflict` is true, and the work can be tried again. As of
     * SurrealDB 4.1 the in-memory store offers this level, and RocksDB and
     * SurrealKV do not.
     */
    Serializable,
}

/**
 * Eagerly begin a transaction. The caller owns the lifecycle and must call
 * [Transaction.commit] or [Transaction.cancel].
 *
 * With [readOnly] the server refuses every write in the transaction. A null
 * [isolation] leaves the level to the server, and one its store does not offer
 * is refused with the server's own error. Either option needs
 * [Feature.TransactionOptions], and without it this throws
 * [com.surrealdb.kotlin.core.api.error.SurrealFeatureNotSupportedException].
 */
public suspend fun Session.beginTransaction(
    readOnly: Boolean = false,
    isolation: IsolationLevel? = null,
): Transaction = Transaction(this, controller.begin(sessionId, readOnly, isolation))

/**
 * Run [block] inside a transaction. Commits on normal completion; cancels and
 * rethrows if the block throws. [readOnly] and [isolation] are those of
 * [beginTransaction].
 */
public suspend fun Session.transaction(
    readOnly: Boolean = false,
    isolation: IsolationLevel? = null,
    block: suspend Transaction.() -> Unit,
) {
    val tx = beginTransaction(readOnly, isolation)
    try {
        tx.block()
        tx.commit()
    } catch (t: Throwable) {
        runCatching { tx.cancel() }
        throw t
    }
}
