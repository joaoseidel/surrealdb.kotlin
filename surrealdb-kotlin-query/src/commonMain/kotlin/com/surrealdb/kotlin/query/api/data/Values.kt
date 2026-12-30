package com.surrealdb.kotlin.query.api.data

import com.surrealdb.kotlin.core.api.data.FileRef
import com.surrealdb.kotlin.core.api.data.Geometry
import com.surrealdb.kotlin.core.api.data.Range
import com.surrealdb.kotlin.core.api.data.RecordId
import com.surrealdb.kotlin.core.api.data.RecordIdRange
import com.surrealdb.kotlin.core.api.data.Target
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * Write [value] as SurrealQL. What JSON carries is bound as it is, and a kind
 * JSON has no form for is named by the function that builds it around a bound
 * part: SurrealDB reads a bound string as text or guesses at it, and a cast
 * would stop SurrealDB 3.x from using an index.
 *
 * Conditions, assignments, function arguments and `surqlTemplate` all come
 * through here, so a value is spelled the same in each.
 */
internal fun renderValue(
    value: Any?,
    literal: (String) -> Unit,
    bind: (JsonElement) -> Unit,
    target: (Target) -> Unit = { renderTarget(it, literal, bind) },
) {
    when (value) {
        is Target -> {
            target(value)
        }

        is Instant -> {
            literal("type::datetime(")
            bind(JsonPrimitive(value.toString()))
            literal(")")
        }

        is Uuid -> {
            literal("type::uuid(")
            bind(JsonPrimitive(value.toString()))
            literal(")")
        }

        is Geometry -> {
            literal("type::geometry(")
            bind(Json.encodeToJsonElement(Geometry.serializer(), value))
            literal(")")
        }

        is FileRef -> {
            literal("type::file(type::string(")
            bind(JsonPrimitive(value.bucket))
            literal("), ")
            bind(JsonPrimitive(value.key))
            literal(")")
        }

        is Range<*> -> {
            literal("(")
            value.start?.let {
                renderValue(it, literal, bind, target)
                if (!value.includeStart) literal(">")
            }
            literal("..")
            value.end?.let {
                if (value.includeEnd) literal("=")
                renderValue(it, literal, bind, target)
            }
            literal(")")
        }

        is Collection<*> if value.any { it.isSurql() } -> {
            literal("[")
            value.forEachIndexed { index, element ->
                if (index > 0) literal(", ")
                renderValue(element, literal, bind, target)
            }
            literal("]")
        }

        else -> {
            bind(toJson(value))
        }
    }
}

private fun Any?.isSurql(): Boolean =
    when (this) {
        is Target, is Instant, is Uuid, is Geometry, is FileRef, is Range<*> -> true
        is Collection<*> -> any { it.isSurql() }
        else -> false
    }

@PublishedApi
internal fun Any?.holdsNoJsonForm(): Boolean =
    when (this) {
        is FileRef, is Range<*> -> true
        is Collection<*> -> any { it.holdsNoJsonForm() }
        else -> false
    }

/**
 * Write [target] as the SurrealQL expression naming it. Every statement and
 * condition that names a target renders it here, so what `select` and `delete`
 * point at is described in exactly one place.
 */
internal fun renderTarget(
    target: Target,
    literal: (String) -> Unit,
    bind: (JsonElement) -> Unit,
) {
    when (target) {
        is Table -> {
            literal("type::table(")
            bind(JsonPrimitive(target.tableName))
            literal(")")
        }

        is RecordId -> {
            literal("type::record(")
            bind(JsonPrimitive(target.table))
            literal(", ")
            target.key.render(literal, bind)
            literal(")")
        }

        is TableRecord<*> -> {
            renderTarget(target.record, literal, bind)
        }

        is Walk<*> -> {
            target.render(literal) { renderTarget(it, literal, bind) }
        }

        is RecordIdRange -> {
            literal("type::record(")
            bind(JsonPrimitive(target.table))
            literal(", ")
            target.start?.render(literal, bind)
            literal(if (target.includeEnd) "..=" else "..")
            target.end?.render(literal, bind)
            literal(")")
        }

        else -> {
            throw IllegalArgumentException("Unsupported query target: ${target::class.simpleName}")
        }
    }
}

private fun toJson(value: Any?): JsonElement =
    when (value) {
        null -> {
            JsonNull
        }

        is JsonElement -> {
            value
        }

        is String -> {
            JsonPrimitive(value)
        }

        is Boolean -> {
            JsonPrimitive(value)
        }

        is Number -> {
            JsonPrimitive(value)
        }

        is Collection<*> -> {
            JsonArray(value.map(::toJson))
        }

        else -> {
            throw IllegalArgumentException(
                "Cannot bind '$value' as JSON. Its type is ${value::class.simpleName}; pass a JsonElement or a primitive.",
            )
        }
    }
