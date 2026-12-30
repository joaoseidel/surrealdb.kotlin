package com.surrealdb.kotlin.query.api

import com.surrealdb.kotlin.core.api.Feature
import com.surrealdb.kotlin.core.api.Surreal
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import kotlinx.coroutines.runBlocking

class VersionCheckIntegrationTest :
    ShouldSpec(
        {
            defaultTestConfig = integrationTestConfig

            context("against a live server") {
                should("support every feature the transport has, except the transaction options on 3.x") {
                    runBlocking {
                        Surreal(Surreal.Config(url = integrationEndpoint())).use { client ->
                            val missing =
                                if (client.session().serverMajor() <
                                    4
                                ) {
                                    setOf(Feature.TransactionOptions)
                                } else {
                                    emptySet()
                                }

                            Feature.entries.filter { client.supports(it) }.toSet() shouldBe client.features - missing
                        }
                    }
                }

                should("name a supported version without a sign-in") {
                    runBlocking {
                        Surreal(Surreal.Config(url = integrationEndpoint())).use { client ->
                            val db = client.session()

                            db.version() shouldStartWith "surrealdb-"
                            db.serverMajor() shouldBeIn listOf(3, 4)
                        }
                    }
                }

                should("be healthy, asked over HTTP whichever transport the client uses") {
                    runBlocking {
                        Surreal(Surreal.Config(url = integrationEndpoint())).use { it.health() shouldBe true }
                    }
                }
            }
        },
    )
