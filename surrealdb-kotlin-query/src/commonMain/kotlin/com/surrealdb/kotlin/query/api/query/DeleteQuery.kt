package com.surrealdb.kotlin.query.api.query

import com.surrealdb.kotlin.core.api.data.Target
import com.surrealdb.kotlin.core.api.query.BoundQuery
import com.surrealdb.kotlin.core.api.query.QueryContext
import com.surrealdb.kotlin.query.api.data.Condition
import com.surrealdb.kotlin.query.api.data.Table

/**
 * Builder for `DELETE` queries. Answers with the records it deleted, `RETURN BEFORE`,
 * unless [returnMode] says otherwise.
 */
public class DeleteQuery<S : Table> internal constructor(
    context: QueryContext,
    private val schema: S,
    private val what: Target,
    private val cond: Condition? = null,
    private val returnMode: ReturnMode = ReturnMode.Before,
    private val forceOnly: Boolean = false,
) : Query(context) {
    public fun where(build: S.() -> Condition): DeleteQuery<S> = copy(cond = schema.build())

    public fun returnMode(mode: ReturnMode): DeleteQuery<S> = copy(returnMode = mode)

    /**
     * Emit `ONLY`, so the statement answers with the record itself instead of a
     * list of one. A record-id target already does. On a table or range target
     * the server rejects the statement the moment a second record matches.
     */
    public fun only(): DeleteQuery<S> = copy(forceOnly = true)

    override fun compile(): BoundQuery {
        val q = BoundQuery()
        q.appendLiteral("DELETE ")
        q.appendStatementTarget(what, forceOnly)
        cond?.let {
            q.appendLiteral(" WHERE ")
            q.appendCondition(it)
        }
        returnMode.render(q)
        return q
    }

    private fun copy(
        cond: Condition? = this.cond,
        returnMode: ReturnMode = this.returnMode,
        forceOnly: Boolean = this.forceOnly,
    ): DeleteQuery<S> = DeleteQuery(context, schema, what, cond, returnMode, forceOnly)
}
