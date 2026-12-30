package com.surrealdb.kotlin.query.api

import com.surrealdb.kotlin.core.api.Credentials
import com.surrealdb.kotlin.core.api.Database
import com.surrealdb.kotlin.core.api.Feature
import com.surrealdb.kotlin.core.api.Namespace
import com.surrealdb.kotlin.core.api.Session
import com.surrealdb.kotlin.core.api.Surreal
import com.surrealdb.kotlin.core.api.data.RecordId
import com.surrealdb.kotlin.core.api.error.SurrealFeatureNotSupportedException
import com.surrealdb.kotlin.core.api.error.SurrealSqlException
import com.surrealdb.kotlin.core.api.query.SqlStatement
import com.surrealdb.kotlin.core.api.query.SqlTransactionStatus
import com.surrealdb.kotlin.core.api.query.TraceLink
import com.surrealdb.kotlin.core.api.query.TraceReference
import com.surrealdb.kotlin.core.api.query.TraceRelation
import com.surrealdb.kotlin.core.api.transaction
import com.surrealdb.kotlin.query.api.query.surql
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive

private const val SCHEMA = """
    REMOVE TABLE IF EXISTS person; REMOVE TABLE IF EXISTS post;
    REMOVE TABLE IF EXISTS wrote; REMOVE TABLE IF EXISTS comment;
    DEFINE TABLE person SCHEMAFULL;
    DEFINE FIELD name ON person TYPE string; DEFINE FIELD age ON person TYPE int;
    DEFINE INDEX person_name ON person FIELDS name UNIQUE;
    DEFINE FIELD post ON comment TYPE record<post> REFERENCE;
    CREATE person:ann SET name = 'Ann', age = 41; CREATE person:bob SET name = 'Bob', age = 17;
    CREATE post:one SET author = person:ann; CREATE comment:c SET post = post:one;
    RELATE person:ann->wrote:w->post:one;
"""

private fun onSql(
    url: String = integrationEndpoint(),
    block: suspend (Session) -> Unit,
) = runBlocking {
    Surreal(Surreal.Config(url = url)).use { client ->
        val db = client.session()
        db.signin(Credentials.RootUser("root", "root"))
        db.use(Namespace("sql_dialects"), Database("sql_dialects"))
        db.query(surql(SCHEMA))
        if (client.supports(Feature.SqlDialects)) {
            block(db)
        } else {
            shouldThrow<SurrealFeatureNotSupportedException> { db.pgsql("SELECT 1") }
            shouldThrow<SurrealFeatureNotSupportedException> { db.mysql("SELECT 1") }
            shouldThrow<SurrealFeatureNotSupportedException> { db.queryTraced(surql("RETURN 1")) }
        }
    }
}

private fun webSocketEndpoint() = integrationEndpoint().replaceFirst("http", "ws")

private suspend fun Session.names(): List<String> =
    pgsql("SELECT name FROM person ORDER BY name").rows().map { (it["name"] as JsonPrimitive).content }

private fun id(text: String) = RecordId.parse(text)

class SqlDialectIntegrationTest :
    ShouldSpec(
        {
            defaultTestConfig = integrationTestConfig

            context("pgsql and mysql") {
                should("bind by position and answer with the matching rows") {
                    onSql { db ->
                        db.pgsql("SELECT name FROM person WHERE age > $1", 18).rows().map { it[0] } shouldBe
                            listOf(JsonPrimitive("Ann"))
                        db.mysql("SELECT name FROM person WHERE age < ?", 18).rows().map { it["name"] } shouldBe
                            listOf(JsonPrimitive("Bob"))
                    }
                }

                should("answer a duplicate key and a missing table with the SQLSTATE of each dialect") {
                    onSql { db ->
                        val duplicate = "INSERT INTO person (id, name, age) VALUES ('eve', 'Ann', 30)"
                        val missing = "SELECT * FROM nowhere"

                        suspend fun state(block: suspend () -> Unit) =
                            shouldThrow<SurrealSqlException> { block() }.error.run { sqlState to errno }

                        state { db.pgsql(duplicate).orThrow() } shouldBe ("23505" to null)
                        state { db.mysql(duplicate).orThrow() } shouldBe ("23000" to 1062)
                        state { db.pgsql(missing).orThrow() } shouldBe ("42P01" to null)
                        state { db.mysql(missing).orThrow() } shouldBe ("42S02" to 1146)
                    }
                }

                should("tag a write with how many rows it changed") {
                    onSql { db ->
                        val update =
                            db
                                .pgsql(
                                    "UPDATE person SET age = 50",
                                ).statements
                                .single() as SqlStatement.Completed

                        update.tag shouldBe "UPDATE 2"
                        update.rowsAffected shouldBe 2
                    }
                }
            }

            context("over a WebSocket") {
                should("hold a transaction from BEGIN to ROLLBACK, sent as calls of their own") {
                    onSql(webSocketEndpoint()) { db ->
                        db.pgsql("BEGIN").transaction shouldBe SqlTransactionStatus.Active
                        db.pgsql("INSERT INTO person (id, name, age) VALUES ('eve', 'Eve', 30)").orThrow()
                        db.pgsql("ROLLBACK").transaction shouldBe SqlTransactionStatus.Idle

                        db.names() shouldBe listOf("Ann", "Bob")
                    }
                }

                should("join a driver transaction, which rolls back when a statement is thrown") {
                    onSql(webSocketEndpoint()) { db ->
                        shouldThrow<SurrealSqlException> {
                            db.transaction {
                                pgsql("INSERT INTO person (id, name, age) VALUES ('eve', 'Eve', 30)").orThrow()
                                mysql("SELECT * FROM nowhere").orThrow()
                            }
                        }
                        db.names() shouldBe listOf("Ann", "Bob")

                        db.transaction { pgsql("DELETE FROM person WHERE name = $1", "Bob").orThrow() }
                        db.names() shouldBe listOf("Ann")
                    }
                }

                should("come back to the session's own database after a MySQL USE") {
                    onSql(webSocketEndpoint()) { db ->
                        db.query(surql("DEFINE DATABASE IF NOT EXISTS sql_elsewhere"))

                        db.mysql("USE sql_elsewhere").orThrow()

                        db.query(surql("RETURN { db: session::db() }")).single().content["db"] shouldBe
                            JsonPrimitive("sql_dialects")
                    }
                }
            }

            context("Session.queryTraced") {
                should("report the relations, references and links each statement walked") {
                    onSql { db ->
                        val (relations, references, links, nothing) =
                            db
                                .queryTraced(
                                    surql(
                                        "SELECT ->wrote->post AS posts FROM person:ann; " +
                                            "SELECT <~comment AS comments FROM post:one; " +
                                            "SELECT author.name FROM post:one; SELECT name FROM person",
                                    ),
                                ).map { it.trace }

                        relations.relations shouldBe
                            listOf(TraceRelation(id("person:ann"), id("wrote:w"), id("post:one")))
                        references.references shouldBe listOf(TraceReference(id("comment:c"), id("post:one")))
                        links.links shouldBe listOf(TraceLink(id("post:one"), "author", id("person:ann")))
                        listOf(nothing.relations, nothing.references, nothing.links).flatten().shouldBeEmpty()
                    }
                }
            }
        },
    )
