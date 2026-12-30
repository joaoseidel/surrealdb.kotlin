package com.surrealdb.kotlin.query.api

import com.surrealdb.kotlin.core.api.Credentials
import com.surrealdb.kotlin.core.api.Database
import com.surrealdb.kotlin.core.api.Feature
import com.surrealdb.kotlin.core.api.IsolationLevel
import com.surrealdb.kotlin.core.api.Namespace
import com.surrealdb.kotlin.core.api.Session
import com.surrealdb.kotlin.core.api.Surreal
import com.surrealdb.kotlin.core.api.Transaction
import com.surrealdb.kotlin.core.api.beginTransaction
import com.surrealdb.kotlin.core.api.error.SurrealException
import com.surrealdb.kotlin.core.api.error.SurrealFeatureNotSupportedException
import com.surrealdb.kotlin.core.api.error.SurrealQueryException
import com.surrealdb.kotlin.core.api.query.QueryContext
import com.surrealdb.kotlin.core.api.transaction
import com.surrealdb.kotlin.query.api.query.surql
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

private fun webSocketEndpoint() = integrationEndpoint().replaceFirst("http", "ws")

private fun onDuty(block: suspend (Session) -> Unit) =
    runBlocking {
        val client = Surreal(Surreal.Config(url = webSocketEndpoint()))
        try {
            val db = client.session()
            db.signin(Credentials.RootUser("root", "root"))
            db.use(Namespace("tx_options"), Database("tx_options"))
            db.query(
                surql(
                    """
                    REMOVE TABLE IF EXISTS doctor;
                    DEFINE TABLE doctor SCHEMALESS;
                    CREATE doctor:ada SET on_duty = true;
                    CREATE doctor:grace SET on_duty = true;
                    """.trimIndent(),
                ),
            )
            if (client.supports(Feature.TransactionOptions)) {
                block(db)
            } else {
                shouldThrow<SurrealFeatureNotSupportedException> { block(db) }
            }
        } finally {
            client.close()
        }
    }

private suspend fun QueryContext.onDuty(): List<JsonElement?> =
    query(surql("SELECT on_duty, id FROM doctor ORDER BY id")).map { it.content["on_duty"] }

private suspend fun Transaction.leave(doctor: String) {
    onDuty()
    query(surql("UPDATE doctor:$doctor SET on_duty = false"))
}

private val YES = JsonPrimitive(true)
private val NO = JsonPrimitive(false)

class TransactionOptionsIntegrationTest :
    ShouldSpec(
        {
            defaultTestConfig = integrationTestConfig

            context("a read-only transaction") {
                should("read, refuse a write with the server's message, and leave nothing behind") {
                    onDuty { db ->
                        db.transaction(readOnly = true) { onDuty() shouldBe listOf(YES, YES) }

                        shouldThrow<SurrealException> {
                            db.transaction(readOnly = true) { query(surql("CREATE doctor:mary SET on_duty = true")) }
                        }.message!! shouldContain "Cannot run CREATE on a read only transaction"

                        db.query(surql("SELECT * FROM doctor:mary")).shouldBeEmpty()
                    }
                }

                should("keep reading the state it began with while another transaction commits") {
                    onDuty { db ->
                        val reading = db.beginTransaction(readOnly = true, isolation = IsolationLevel.Snapshot)

                        db.query(surql("UPDATE doctor:ada SET on_duty = false"))

                        reading.onDuty() shouldBe listOf(YES, YES)
                        reading.commit()
                        db.onDuty() shouldBe listOf(NO, YES)
                    }
                }
            }

            context("two transactions that each read both records and change a different one") {
                should("both commit at Snapshot") {
                    onDuty { db ->
                        val first = db.beginTransaction(isolation = IsolationLevel.Snapshot)
                        val second = db.beginTransaction(isolation = IsolationLevel.Snapshot)
                        first.leave("ada")
                        second.leave("grace")

                        first.commit()
                        second.commit()

                        db.onDuty() shouldBe listOf(NO, NO)
                    }
                }

                should("not both commit at Serializable, on a store that offers it") {
                    onDuty { db ->
                        val first =
                            try {
                                db.beginTransaction(isolation = IsolationLevel.Serializable)
                            } catch (refused: SurrealQueryException) {
                                refused.message shouldBe
                                    "The isolation level SERIALIZABLE is not available on this datastore; it offers SNAPSHOT"
                                return@onDuty
                            }
                        val second = db.beginTransaction(isolation = IsolationLevel.Serializable)
                        first.leave("ada")
                        second.leave("grace")

                        first.commit()

                        shouldThrow<SurrealQueryException> { second.commit() }.isTransactionConflict shouldBe true
                        db.onDuty() shouldBe listOf(NO, YES)
                    }
                }
            }
        },
    )
