package com.surrealdb.kotlin.core.api

import com.surrealdb.kotlin.core.api.error.SurrealFeatureNotSupportedException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.test.runTest

class TransactionTest :
    ShouldSpec(
        {
            context("a transaction over HTTP") {
                mapOf<String, suspend (Session) -> Unit>(
                    "beginTransaction()" to { it.beginTransaction() },
                    "transaction { }" to { it.transaction {} },
                    "a read-only one" to { it.transaction(readOnly = true) {} },
                    "one with an isolation level" to { it.transaction(isolation = IsolationLevel.Snapshot) {} },
                ).forEach { (name, begin) ->
                    should("refuse $name and name the transport it needs, before anything is sent") {
                        runTest {
                            val server = VersionedServer(named("4.1.5"))
                            val session = Surreal(server.config()).session()

                            shouldThrow<SurrealFeatureNotSupportedException> { begin(session) }
                                .message!! shouldContain "Transactions needs a ws:// or wss:// connection"

                            server.methods.shouldBeEmpty()
                        }
                    }
                }
            }
        },
    )
