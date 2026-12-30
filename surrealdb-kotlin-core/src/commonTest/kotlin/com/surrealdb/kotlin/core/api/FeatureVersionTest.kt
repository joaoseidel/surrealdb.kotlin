package com.surrealdb.kotlin.core.api

import com.surrealdb.kotlin.core.api.error.SurrealFeatureNotSupportedException
import com.surrealdb.kotlin.core.runtime.ConnectionController
import com.surrealdb.kotlin.core.runtime.engine.Engine
import com.surrealdb.kotlin.core.runtime.engine.HttpEngine
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest

private class Gate(
    val feature: Feature,
    val refusedOn: List<String>,
    val allowedOn: List<String>,
    val message: String,
)

private val GATES =
    listOf(
        Gate(
            Feature.Transactions,
            refusedOn = listOf("2.7.0"),
            allowedOn = listOf("3.0.0-beta.1", "3.2.4", "4.1.5"),
            message = "Transactions needs SurrealDB 3.0.0 or later; this server is 2.7.0",
        ),
        Gate(
            Feature.TransactionOptions,
            refusedOn = listOf("3.2.4", "3.4.0-nightly+20260817.d8f40e8"),
            allowedOn = listOf("4.0.0-beta.1", "4.0.0", "4.1.5"),
            message = "TransactionOptions needs SurrealDB 4.0.0 or later; this server is 3.2.4",
        ),
        Gate(
            Feature.Sessions,
            refusedOn = listOf("2.7.0"),
            allowedOn = listOf("3.0.0-beta.1", "3.2.4", "4.1.5"),
            message = "Sessions needs SurrealDB 3.0.0 or later; this server is 2.7.0",
        ),
        Gate(
            Feature.RefreshTokens,
            refusedOn = listOf("2.7.0"),
            allowedOn = listOf("3.0.0-beta.1", "3.2.4", "4.1.5"),
            message = "RefreshTokens needs SurrealDB 3.0.0 or later; this server is 2.7.0",
        ),
        Gate(
            Feature.QueryStreaming,
            refusedOn = listOf("3.2.4", "3.2.7"),
            allowedOn = listOf("3.3.0-beta.1", "3.3.0", "4.1.5"),
            message = "QueryStreaming needs SurrealDB 3.3.0 or later; this server is 3.2.4",
        ),
        Gate(
            Feature.SqlDialects,
            refusedOn = listOf("3.2.4", "3.4.0-nightly+20260817.d8f40e8"),
            allowedOn = listOf("4.0.0-beta.1", "4.0.0", "4.1.5"),
            message = "SqlDialects needs SurrealDB 4.0.0 or later; this server is 3.2.4",
        ),
        Gate(
            Feature.QueryTrace,
            refusedOn = listOf("3.2.4", "3.4.0-nightly+20260817.d8f40e8"),
            allowedOn = listOf("4.0.0-beta.1", "4.0.0", "4.1.5"),
            message = "QueryTrace needs SurrealDB 4.0.0 or later; this server is 3.2.4",
        ),
        Gate(
            Feature.SurrealML,
            refusedOn = listOf("4.0.0", "4.0.0-beta.1", "4.1.5"),
            allowedOn = listOf("3.2.4", "3.4.0-nightly+20260817.d8f40e8"),
            message = "SurrealML needs SurrealDB below 4.0.0; this server is 4.0.0",
        ),
    )

private fun VersionedServer.controllerWithEveryFeature() =
    ConnectionController(config(versionCheck = false)) { config, http, codec, scope, _ ->
        object : Engine by HttpEngine(config, http, codec, scope) {
            override val features = Feature.entries.toSet()
        }
    }

class FeatureVersionTest :
    ShouldSpec(
        {
            context("a feature that depends on the server's version") {
                should("have a case here for each of them, so a new one cannot go untested") {
                    GATES.map { it.feature }.toSet() shouldBe Feature.entries.filter { it.dependsOnVersion }.toSet()
                }

                GATES.forEach { gate ->
                    gate.refusedOn.forEach { version ->
                        should("refuse ${gate.feature} on $version before anything but the version is asked") {
                            runTest {
                                val server = VersionedServer(named(version))
                                val controller = server.controllerWithEveryFeature()

                                val refused =
                                    shouldThrow<SurrealFeatureNotSupportedException> {
                                        controller.requireFeature(gate.feature)
                                    }

                                if (version == gate.refusedOn.first()) refused.message shouldBe gate.message
                                controller.supports(gate.feature) shouldBe false
                                server.methods shouldBe listOf("version")
                            }
                        }
                    }

                    gate.allowedOn.forEach { version ->
                        should("allow ${gate.feature} on $version") {
                            runTest {
                                val controller = VersionedServer(named(version)).controllerWithEveryFeature()

                                controller.requireFeature(gate.feature)

                                controller.supports(gate.feature) shouldBe true
                            }
                        }
                    }
                }

                should("be left to a server that will not name its version") {
                    runTest {
                        val controller = VersionedServer(VERSION_DENIED).controllerWithEveryFeature()

                        controller.requireFeature(Feature.SqlDialects)

                        controller.supports(Feature.SqlDialects) shouldBe true
                    }
                }
            }

            context("Surreal.supports") {
                should("answer false for what the transport lacks without asking the server") {
                    runTest {
                        val server = VersionedServer(named("4.1.5"))
                        val client = Surreal(server.config())

                        client.supports(Feature.Transactions) shouldBe false
                        client.supports(Feature.SqlDialects) shouldBe false

                        server.methods.shouldBeEmpty()
                    }
                }

                should("ask the server for a feature the transport has and the version decides") {
                    runTest {
                        Surreal(VersionedServer(named("4.1.5")).config()).supports(Feature.RefreshTokens) shouldBe true
                        Surreal(VersionedServer(named("2.7.0")).config(versionCheck = false))
                            .supports(Feature.RefreshTokens) shouldBe false
                    }
                }
            }
        },
    )
