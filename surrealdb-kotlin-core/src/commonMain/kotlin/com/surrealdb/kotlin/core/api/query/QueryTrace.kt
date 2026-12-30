package com.surrealdb.kotlin.core.api.query

import com.surrealdb.kotlin.core.api.data.RecordId
import com.surrealdb.kotlin.core.api.data.Row
import com.surrealdb.kotlin.core.api.error.SurrealProtocolException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

/** Something a query can report about the graph it walked. */
public enum class TraceKind {
    /** The edges a walk such as `->wrote->post` went over. */
    Relations,

    /** The references a `<~` lookup found. */
    References,

    /** The record links a path such as `author.name` read through. A `FETCH` is not reported. */
    Links,
}

/** The rows one statement answered with, and what it reported about the graph behind them. */
public class TracedStatement internal constructor(
    public val rows: List<Row>,
    public val trace: QueryTrace,
)

/**
 * What a statement reported. A list is empty when nothing of its kind was
 * walked, and when that kind was not asked for.
 *
 * [partial] says that a walk also fed something SurrealDB does not trace, such
 * as `count(->wrote)`, so the lists may not hold everything behind the result.
 * [truncated] names the kinds that reached a limit of the server.
 */
public data class QueryTrace(
    public val relations: List<TraceRelation> = emptyList(),
    public val references: List<TraceReference> = emptyList(),
    public val links: List<TraceLink> = emptyList(),
    public val partial: Boolean = false,
    public val truncated: Set<TraceKind> = emptySet(),
)

/** An [edge] that was walked. An end is null when SurrealDB leaves it out. */
public data class TraceRelation(
    public val from: RecordId?,
    public val edge: RecordId,
    public val to: RecordId?,
)

/** [referrer] holds a reference to [referenced]. */
public data class TraceReference(
    public val referrer: RecordId,
    public val referenced: RecordId,
)

/** [field] of [record] points at [target]. */
public data class TraceLink(
    public val record: RecordId,
    public val field: String,
    public val target: RecordId,
)

internal val TraceKind.wireName: String get() = name.lowercase()

internal fun tracedStatements(
    json: Json,
    response: JsonElement,
): List<TracedStatement> =
    statementObjects(response).map {
        TracedStatement(Row.fromResult(json, unwrapStatement(it)), queryTrace(it["trace"]))
    }

private fun queryTrace(trace: JsonElement?): QueryTrace {
    if (trace !is JsonObject) return QueryTrace()

    fun <T> entries(
        kind: TraceKind,
        size: Int,
        read: (JsonArray) -> T,
    ): List<T> =
        (trace[kind.wireName] as? JsonArray).orEmpty().map {
            if (it !is JsonArray || it.size != size) throw SurrealProtocolException("Unexpected trace entry: $it")
            read(it)
        }

    return QueryTrace(
        relations =
            entries(TraceKind.Relations, 3) { (from, edge, to) ->
                TraceRelation(from.recordIdOrNull(), edge.recordId(), to.recordIdOrNull())
            },
        references =
            entries(TraceKind.References, 2) { (referrer, referenced) ->
                TraceReference(referrer.recordId(), referenced.recordId())
            },
        links =
            entries(TraceKind.Links, 3) { (record, field, target) ->
                TraceLink(record.recordId(), field.jsonPrimitive.content, target.recordId())
            },
        partial = trace["partial"] == JsonPrimitive(true),
        truncated =
            (trace["truncated"] as? JsonArray)
                .orEmpty()
                .mapNotNull { name -> TraceKind.entries.find { it.wireName == name.jsonPrimitive.content } }
                .toSet(),
    )
}

private fun JsonElement.recordId(): RecordId = RecordId.parse(jsonPrimitive.content)

private fun JsonElement.recordIdOrNull(): RecordId? = if (this is JsonNull) null else recordId()
