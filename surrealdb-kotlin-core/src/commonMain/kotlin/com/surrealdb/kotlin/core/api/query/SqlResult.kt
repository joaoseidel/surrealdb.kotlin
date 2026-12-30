package com.surrealdb.kotlin.core.api.query

import com.surrealdb.kotlin.core.api.error.SurrealProtocolException
import com.surrealdb.kotlin.core.api.error.SurrealSqlException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.serializer
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * What SurrealDB answered to a `pgsql` or `mysql` call: one entry per SQL
 * statement, in the order they were written.
 *
 * A statement that failed is an entry too, and the call does not throw for it.
 * [rows] and [orThrow] do.
 */
public class SqlResult internal constructor(
    public val statements: List<SqlStatement>,
    /** The transaction a SQL `BEGIN` opened on the session, not one of [com.surrealdb.kotlin.core.api.transaction]. */
    public val transaction: SqlTransactionStatus,
) {
    /** This result, or a [SurrealSqlException] with the error of the first statement that failed. */
    public fun orThrow(): SqlResult {
        val failed = statements.firstNotNullOfOrNull { it as? SqlStatement.Failed } ?: return this
        throw SurrealSqlException(failed.error, this)
    }

    /** The rows of every statement, one after the other. Throws as [orThrow] does. */
    public fun rows(): List<SqlRow> =
        orThrow().statements.filterIsInstance<SqlStatement.Completed>().flatMap { it.rows }
}

/** Where the transaction a SQL `BEGIN` opened on a session stands. */
public enum class SqlTransactionStatus {
    /** None is open. */
    Idle,

    /** One is open. */
    Active,

    /**
     * One is open and a PostgreSQL statement failed in it. Every statement is
     * refused until it ends, and it ends rolled back: a `COMMIT` answers with
     * the tag `COMMIT` and keeps nothing.
     */
    Failed,
}

public sealed interface SqlStatement {
    /**
     * A statement that ran.
     *
     * [tag] is the dialect's command tag, `INSERT 0 2` in PostgreSQL and
     * `INSERT` in MySQL, and null for an empty text. [rowsAffected] counts the
     * rows read or written, and is null for a statement that has no such count.
     */
    public class Completed internal constructor(
        public val tag: String?,
        public val rowsAffected: Long?,
        public val columns: List<SqlColumn>,
        public val rows: List<SqlRow>,
    ) : SqlStatement

    /** A statement that failed, or did not run because one before it failed. */
    public class Failed internal constructor(
        public val error: SqlError,
    ) : SqlStatement
}

/**
 * A column of a result. [type] is the name of its SQL type, and null when the
 * field behind it has none defined. [typeCode] is PostgreSQL's type OID or
 * MySQL's type number. [table] and [column] name where a plain table column
 * comes from, and are null for anything computed.
 */
public data class SqlColumn(
    public val name: String,
    public val type: String?,
    public val typeCode: Int?,
    public val table: String?,
    public val column: String?,
)

/**
 * Why a statement failed. [sqlState] is the five-character SQLSTATE, such as
 * `23505` for a duplicate key in PostgreSQL. [errno] is MySQL's error number and
 * null in PostgreSQL. [position] is the character a PostgreSQL parse error points
 * at, counted from 1.
 */
public data class SqlError(
    public val message: String,
    public val sqlState: String,
    public val errno: Int?,
    public val position: Int?,
)

/**
 * One row, its [values] in the order of the statement's columns. When two
 * columns have the same name, the name reads the first of them.
 *
 * A `numeric` arrives as text, because a JSON number would lose digits, and
 * dates and times arrive as ISO 8601 text.
 */
public class SqlRow internal constructor(
    private val json: Json,
    private val columns: List<SqlColumn>,
    public val values: List<JsonElement>,
) {
    public operator fun get(index: Int): JsonElement = values[index]

    public operator fun get(column: String): JsonElement =
        named[column]
            ?: throw NoSuchElementException("No column '$column' in this row, which has ${columns.map { it.name }}")

    /** Decode the row as [T], matching its fields to the columns by name. */
    public inline fun <reified T> decode(): T = decode(serializer<T>())

    public fun <T> decode(serializer: KSerializer<T>): T = json.decodeFromJsonElement(serializer, JsonObject(named))

    private val named: Map<String, JsonElement> by lazy {
        columns.zip(values).distinctBy { (column) -> column.name }.associate { (column, value) -> column.name to value }
    }

    override fun toString(): String = JsonObject(named).toString()
}

internal fun sqlParameters(params: Array<out Any?>): JsonObject =
    JsonObject(params.withIndex().associate { (index, value) -> "_${index + 1}" to sqlParameter(value) })

private fun sqlParameter(value: Any?): JsonElement =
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

        is Instant, is Uuid -> {
            JsonPrimitive(value.toString())
        }

        is Collection<*> -> {
            JsonArray(value.map(::sqlParameter))
        }

        else -> {
            throw IllegalArgumentException(
                "Cannot bind '$value' to a SQL parameter. Its type is ${value::class.simpleName}; " +
                    "pass a JsonElement, a primitive, an Instant or a Uuid.",
            )
        }
    }

internal fun sqlResult(
    json: Json,
    answer: JsonElement,
): SqlResult {
    val wire =
        try {
            wireJson.decodeFromJsonElement(WireAnswer.serializer(), answer)
        } catch (cause: SerializationException) {
            throw SurrealProtocolException("Expected the answer of a SQL dialect, got: $answer", cause)
        }
    val status =
        SqlTransactionStatus.entries.find { it.name.equals(wire.transaction.status, ignoreCase = true) }
            ?: throw SurrealProtocolException("Unknown SQL transaction status '${wire.transaction.status}'")
    return SqlResult(wire.statements.map { it.toStatement(json) }, status)
}

private val wireJson = Json { ignoreUnknownKeys = true }

private fun WireStatement.toStatement(json: Json): SqlStatement {
    if (error != null) {
        return SqlStatement.Failed(SqlError(error.message, error.sqlState, error.errno, error.position))
    }
    val columns =
        columns.orEmpty().map { SqlColumn(it.name, it.type?.name, it.type?.oid ?: it.type?.mysql, it.table, it.column) }
    return SqlStatement.Completed(
        tag = command?.tag,
        rowsAffected = command?.rowsAffected,
        columns = columns,
        rows = rows.map { SqlRow(json, columns, it) },
    )
}

@Serializable
private class WireAnswer(
    val statements: List<WireStatement>,
    val transaction: WireTransaction,
)

@Serializable
private class WireTransaction(
    val status: String,
)

@Serializable
private class WireStatement(
    val command: WireCommand? = null,
    val columns: List<WireColumn>? = null,
    val rows: List<JsonArray> = emptyList(),
    val error: WireError? = null,
)

@Serializable
private class WireCommand(
    val tag: String,
    @SerialName("rows_affected") val rowsAffected: Long? = null,
)

@Serializable
private class WireColumn(
    val name: String,
    val type: WireType? = null,
    val table: String? = null,
    val column: String? = null,
)

@Serializable
private class WireType(
    val name: String? = null,
    val oid: Int? = null,
    @SerialName("mysql_type") val mysql: Int? = null,
)

@Serializable
private class WireError(
    val message: String,
    @SerialName("sqlstate") val sqlState: String,
    val errno: Int? = null,
    val position: Int? = null,
)
