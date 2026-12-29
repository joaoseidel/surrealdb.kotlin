package com.surrealdb.kotlin.query.api.query

import com.surrealdb.kotlin.core.api.data.Projection
import com.surrealdb.kotlin.core.api.data.RecordId
import com.surrealdb.kotlin.core.api.data.RecordIdRange
import com.surrealdb.kotlin.core.api.data.Target
import com.surrealdb.kotlin.core.api.query.BoundQuery
import com.surrealdb.kotlin.query.api.data.AliasedWalk
import com.surrealdb.kotlin.query.api.data.Table
import com.surrealdb.kotlin.query.api.data.TableRecord
import com.surrealdb.kotlin.query.api.data.Walk
import com.surrealdb.kotlin.query.api.data.escapeIdent
import com.surrealdb.kotlin.query.api.data.render
import com.surrealdb.kotlin.query.api.data.renderTarget
import com.surrealdb.kotlin.query.api.data.renderValue

internal fun BoundQuery.appendTarget(target: Target): BoundQuery =
    apply {
        renderTarget(target, ::appendLiteral, ::bind)
    }

internal fun Target.matchesAtMostOneRecord(): Boolean =
    when (this) {
        is RecordId, is TableRecord<*> -> true

        // A walk reaches as many records as it has edges, an index on the last
        // step included: `…->author[0]` is one record of a list, not `ONLY`.
        is Table, is RecordIdRange, is Walk<*> -> false

        else -> false
    }

internal fun BoundQuery.appendStatementTarget(
    target: Target,
    forceOnly: Boolean,
): BoundQuery =
    apply {
        if (forceOnly || target.matchesAtMostOneRecord()) appendLiteral("ONLY ")
        appendTarget(target)
    }

/**
 * SurrealDB answers `SELECT tags[0]` with `{"tags": "cs"}`: it drops the index
 * and puts the value on the parent key, where the declaration does not name it
 * and a second index into the same array overwrites the first.
 */
internal fun BoundQuery.appendProjections(projections: List<Projection>): BoundQuery =
    apply {
        projections.forEachIndexed { index, projection ->
            if (index > 0) appendLiteral(", ")
            appendProjection(projection)
        }
    }

private fun BoundQuery.appendProjection(projection: Projection) {
    // A walk is written out rather than joined as text, because one that starts
    // at a named record carries a value to bind.
    if (projection is AliasedWalk<*>) {
        projection.walk.render(::appendLiteral) { appendTarget(it) }
        appendLiteral(" AS ${escapeIdent(projection.path.value)}")
        return
    }

    val path = projection.path.value
    appendLiteral(if (projection.holdsAnIndex) "$path AS ${escapeIdent(path)}" else path)
}

/**
 * Append [value], which is the value path: expression operands and function
 * arguments, where anything bindable is legitimate. A statement's target goes
 * through [appendTarget] instead.
 */
internal fun BoundQuery.appendValue(value: Any?): BoundQuery =
    apply {
        renderValue(value, ::appendLiteral, ::bind)
    }

internal fun surql(sql: String): BoundQuery = BoundQuery().appendLiteral(sql)
