package com.surrealdb.kotlin.core.api

import com.surrealdb.kotlin.core.api.error.SurrealFeatureNotSupportedException
import com.surrealdb.kotlin.core.api.error.SurrealProtocolException
import com.surrealdb.kotlin.core.api.error.SurrealSqlException
import com.surrealdb.kotlin.core.api.query.SqlColumn
import com.surrealdb.kotlin.core.api.query.SqlError
import com.surrealdb.kotlin.core.api.query.SqlResult
import com.surrealdb.kotlin.core.api.query.SqlStatement
import com.surrealdb.kotlin.core.api.query.SqlTransactionStatus
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Instant
import kotlin.uuid.Uuid

@Serializable
private data class Person(
    val name: String,
    val age: Int,
)

private const val PEOPLE =
    """{"columns":[
        {"column":"name","name":"name","nullable":null,"table":"person","type":{"name":null,"oid":0}},
        {"column":null,"name":"age","nullable":null,"table":null,"type":{"name":"bigint","oid":20}}],
        "command":{"last_insert_id":null,"rows_affected":2,"tag":"SELECT 2","warnings":0},
        "rows":[["Ann",41],["Bob",19]],"status":"OK","time":"742.92µs"}"""

private const val DUPLICATE_KEY =
    """{"error":{"errno":null,"message":"Database index `n` already contains 1, with record `e:1`","position":null,
        "severity":"ERROR","sqlstate":"23505"},"status":"ERR"}"""

private const val NOT_RUN =
    """{"error":{"errno":null,"message":"not run: an earlier statement of the text failed","position":null,
        "severity":"ERROR","sqlstate":"XX000"},"status":"ERR"}"""

private fun answer(
    vararg statements: String,
    status: String = "idle",
) = """{"statements":[${statements.joinToString()}],"transaction":{"status":"$status"}}"""

private suspend fun answered(
    vararg statements: String,
    status: String = "idle",
): SqlResult = ScriptedServer(answer(*statements, status = status)).session().pgsql("SELECT 1")

class SqlDialectTest :
    ShouldSpec(
        {
            context("the params of pgsql and mysql") {
                should("name the values by position, which is the only way either dialect binds them") {
                    runTest {
                        val server = ScriptedServer(answer(PEOPLE))
                        val db = server.session()

                        db.pgsql("SELECT name FROM person WHERE age > $1 AND name <> $2", 18, "Eve")
                        server.lastParams shouldBe
                            json(
                                """["SELECT name FROM person WHERE age > $1 AND name <> $2",
                                    {"_1":18,"_2":"Eve"},{"rowMode":"array"}]""",
                            )

                        db.mysql("SELECT name FROM person WHERE age > ?", 18)
                        server.lastParams shouldBe
                            json("""["SELECT name FROM person WHERE age > ?",{"_1":18},{"rowMode":"array"}]""")
                        server.methods shouldBe listOf("version", "pgsql", "mysql")
                    }
                }

                should("hold an empty object when there is nothing to bind") {
                    runTest {
                        val server = ScriptedServer(answer(PEOPLE))

                        server.session().pgsql("SELECT 1")

                        server.lastParams shouldBe json("""["SELECT 1",{},{"rowMode":"array"}]""")
                    }
                }

                should("carry null, booleans, lists, instants, uuids and JSON") {
                    runTest {
                        val server = ScriptedServer(answer(PEOPLE))
                        val uuid = "0191b0c4-5a3e-7c1f-9b2a-3d4e5f607182"

                        server.session().pgsql(
                            "SELECT $1, $2, $3, $4, $5, $6",
                            null,
                            true,
                            listOf(1, "a"),
                            Instant.parse("2026-01-02T03:04:05Z"),
                            Uuid.parse(uuid),
                            json("""{"a":1}"""),
                        )

                        server.lastParams shouldBe
                            json(
                                """["SELECT $1, $2, $3, $4, $5, $6",
                                    {"_1":null,"_2":true,"_3":[1,"a"],"_4":"2026-01-02T03:04:05Z","_5":"$uuid","_6":{"a":1}},
                                    {"rowMode":"array"}]""",
                            )
                    }
                }

                should("refuse a value JSON cannot carry before anything is sent") {
                    runTest {
                        val server = ScriptedServer(answer(PEOPLE))

                        shouldThrow<IllegalArgumentException> {
                            server.session().pgsql("SELECT $1", Person("Ann", 41))
                        }.message!! shouldContain "Its type is Person"

                        server.methods.shouldBeEmpty()
                    }
                }
            }

            context("a statement that ran") {
                should("carry its tag, its count and where each column comes from") {
                    runTest {
                        val result = answered(PEOPLE)

                        result.transaction shouldBe SqlTransactionStatus.Idle
                        val people = result.statements.single().shouldBeInstanceOf<SqlStatement.Completed>()
                        people.tag shouldBe "SELECT 2"
                        people.rowsAffected shouldBe 2
                        people.columns shouldBe
                            listOf(
                                SqlColumn("name", type = null, typeCode = 0, table = "person", column = "name"),
                                SqlColumn("age", type = "bigint", typeCode = 20, table = null, column = null),
                            )
                    }
                }

                should("have rows read by index, by name and as a class") {
                    runTest {
                        val ann = answered(PEOPLE).rows().first()

                        ann[0] shouldBe JsonPrimitive("Ann")
                        ann["age"] shouldBe JsonPrimitive(41)
                        ann.decode<Person>() shouldBe Person("Ann", 41)
                    }
                }

                should("name the columns there are when asked for one that is not") {
                    runTest {
                        val ann = answered(PEOPLE).rows().first()

                        shouldThrow<NoSuchElementException> { ann["nmae"] }.message shouldBe
                            "No column 'nmae' in this row, which has [name, age]"
                    }
                }

                should("keep both values of two columns with one name, where the name reads the first") {
                    runTest {
                        val twice =
                            """{"columns":[{"name":"a","type":{"name":"bigint","oid":20}},
                                {"name":"a","type":{"name":"bigint","oid":20}}],
                                "command":{"tag":"SELECT 1","rows_affected":1},"rows":[[1,2]],"status":"OK"}"""

                        val row = answered(twice).rows().single()

                        row.values shouldBe listOf(JsonPrimitive(1), JsonPrimitive(2))
                        row["a"] shouldBe JsonPrimitive(1)
                    }
                }

                should("carry MySQL's type number and bare tag") {
                    runTest {
                        val mysql =
                            """{"columns":[{"column":"name","name":"name","table":"person","type":{"mysql_type":253,"name":null}}],
                                "command":{"tag":"SELECT","rows_affected":1},"rows":[["Ann"]],"status":"OK"}"""

                        val people = answered(mysql).statements.single().shouldBeInstanceOf<SqlStatement.Completed>()

                        people.tag shouldBe "SELECT"
                        people.columns.single().typeCode shouldBe 253
                    }
                }

                should("have no tag, count or rows for an empty text") {
                    runTest {
                        val empty =
                            answered("""{"columns":[],"rows":[],"status":"OK"}""")
                                .statements
                                .single()
                                .shouldBeInstanceOf<SqlStatement.Completed>()

                        empty.tag.shouldBeNull()
                        empty.rowsAffected.shouldBeNull()
                        empty.rows.shouldBeEmpty()
                    }
                }
            }

            context("a statement that failed") {
                should("be an entry with its SQLSTATE and not fail the call, so the others can be read") {
                    runTest {
                        val result = answered(PEOPLE, DUPLICATE_KEY, NOT_RUN)

                        result.statements.map { (it as? SqlStatement.Failed)?.error?.sqlState } shouldBe
                            listOf(null, "23505", "XX000")
                    }
                }

                should("be thrown by orThrow and rows, with the first error and the whole result") {
                    runTest {
                        val result = answered(PEOPLE, DUPLICATE_KEY, NOT_RUN)

                        val failure = shouldThrow<SurrealSqlException> { result.orThrow() }

                        failure.message shouldBe
                            "Database index `n` already contains 1, with record `e:1` (SQLSTATE 23505)"
                        failure.error.sqlState shouldBe "23505"
                        failure.result shouldBeSameInstanceAs result
                        shouldThrow<SurrealSqlException> { result.rows() }.error shouldBe failure.error
                    }
                }

                should("carry MySQL's error number and PostgreSQL's position") {
                    runTest {
                        fun failed(
                            errno: Int?,
                            position: Int?,
                        ) = """{"error":{"errno":$errno,"message":"no","position":$position,"severity":"ERROR",
                            "sqlstate":"42601"},"status":"ERR"}"""

                        answered(failed(1146, null), failed(null, 8)).statements.map {
                            (it as SqlStatement.Failed).error
                        } shouldBe listOf(SqlError("no", "42601", 1146, null), SqlError("no", "42601", null, 8))
                    }
                }

                should("leave orThrow to answer with the result when nothing failed") {
                    runTest {
                        val result = answered(PEOPLE)

                        result.orThrow() shouldBeSameInstanceAs result
                    }
                }
            }

            context("the transaction status") {
                should("say that one is open, and that a failure doomed it") {
                    runTest {
                        answered(PEOPLE, status = "active").transaction shouldBe SqlTransactionStatus.Active
                        answered(PEOPLE, status = "failed").transaction shouldBe SqlTransactionStatus.Failed
                    }
                }

                should("be refused when it is one the driver does not know, because guessing could lose a rollback") {
                    runTest {
                        shouldThrow<SurrealProtocolException> { answered(PEOPLE, status = "prepared") }
                            .message!! shouldContain "prepared"
                    }
                }
            }

            context("a 3.x server") {
                should("be sent neither dialect") {
                    runTest {
                        val server = ScriptedServer("null", version = "3.3.4")
                        val db = server.session()

                        shouldThrow<SurrealFeatureNotSupportedException> { db.pgsql("SELECT 1") }
                        shouldThrow<SurrealFeatureNotSupportedException> { db.mysql("SELECT 1") }

                        server.methods.toSet() shouldBe setOf("version")
                    }
                }
            }
        },
    )
