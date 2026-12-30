package com.surrealdb.kotlin.query.runtime.engine

import com.surrealdb.kotlin.core.api.Session
import com.surrealdb.kotlin.core.api.error.SurrealLiveQueryException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement

private const val ADA = "h.eyJJRCI6ImEifQ.s"
private const val ADA_LATER = "h.eyJJRCI6ImEiLCJleHAiOjQxMDI0NDQ4MDB9.s"
private const val BOB = "h.eyJJRCI6ImIifQ.s"

private class Change(
    val name: String,
    val apply: suspend Session.() -> Unit,
)

class LiveQueryIdentityTest :
    ShouldSpec(
        {
            context("a live query whose session stops being the user who started it") {
                listOf(
                    Change("sign out") { invalidate() },
                    Change("reset") { reset() },
                    Change("authenticate as another user") { authenticate(BOB) },
                ).forEach { change ->
                    should("fail its collector on ${change.name}, since the server ends it and says nothing") {
                        withServer { _, client, db ->
                            db.authenticate(ADA)
                            val subscription = db.live("book")

                            change.apply(db)

                            shouldThrow<SurrealLiveQueryException> {
                                withTimeout(PATIENCE_MILLIS) { subscription.events.collect { } }
                            }
                            client.activeLiveQueries.value shouldBe emptySet()
                        }
                    }
                }

                should("fail its collector when a guest signs in") {
                    withServer { _, _, db ->
                        val subscription = db.live("book")

                        db.authenticate(ADA)

                        shouldThrow<SurrealLiveQueryException> {
                            withTimeout(PATIENCE_MILLIS) { subscription.events.collect { } }
                        }
                    }
                }

                should("fail the flow form too") {
                    withServer { _, client, db ->
                        db.authenticate(ADA)

                        shouldThrow<SurrealLiveQueryException> {
                            withTimeout(PATIENCE_MILLIS) {
                                launch {
                                    awaiting { client.activeLiveQueries.value.isNotEmpty() }
                                    db.invalidate()
                                }
                                db.liveEvents<JsonElement>("book").collect { }
                            }
                        }
                    }
                }
            }

            context("a live query whose session is still the same user") {
                should("stay open when that user's token is replaced by a newer one") {
                    withServer { _, client, db ->
                        db.authenticate(ADA)
                        val subscription = db.live("book")

                        db.authenticate(ADA_LATER)

                        client.activeLiveQueries.value shouldBe setOf(subscription.id)
                    }
                }

                should("stay open when another session signs out") {
                    withServer { _, client, db ->
                        val other = client.session()
                        other.authenticate(ADA)
                        db.authenticate(ADA)
                        val subscription = db.live("book")

                        other.invalidate()

                        client.activeLiveQueries.value shouldBe setOf(subscription.id)
                    }
                }
            }
        },
    )
