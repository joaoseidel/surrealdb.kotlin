package com.surrealdb.kotlin.core.api

import com.surrealdb.kotlin.core.api.error.SurrealRpcException
import com.surrealdb.kotlin.core.api.error.SurrealUnsupportedVersionException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest

class VersionCheckTest :
    ShouldSpec(
        {
            context("the first request over HTTP") {
                listOf("2.7.0", "5.0.0", "5.0.0-beta.1").forEach { version ->
                    val calls: Map<String, suspend Session.() -> Unit> =
                        mapOf(
                            "ping" to { ping() },
                            "exportSurql" to { exportSurql() },
                            "importSurql" to { importSurql("OPTION IMPORT;") },
                        )
                    calls.forEach { (name, call) ->
                        should("refuse $name on SurrealDB $version before it is sent") {
                            runTest {
                                val server = VersionedServer(named(version))
                                val db = Surreal(server.config()).session()

                                val refused = shouldThrow<SurrealUnsupportedVersionException> { db.call() }

                                refused.version shouldBe "surrealdb-$version"
                                refused.minimum shouldBe "3.0.0"
                                refused.maximum shouldBe "5.0.0"
                                server.methods shouldBe listOf("version")
                            }
                        }
                    }
                }

                listOf("3.0.0", "3.0.0-beta.1", "4.99.99", "4.2.0-nightly+20261229.9efac84").forEach { version ->
                    should("go to SurrealDB $version") {
                        runTest {
                            val server = VersionedServer(named(version))

                            Surreal(server.config()).session().ping()

                            server.methods shouldBe listOf("version", "ping")
                        }
                    }
                }

                should("ask for the version once, however many requests start together") {
                    runTest {
                        val server = VersionedServer(named("4.1.5"))
                        val db = Surreal(server.config()).session()

                        List(20) { async { db.ping() } }.awaitAll()
                        db.ping()

                        server.methods.count { it == "version" } shouldBe 1
                        server.methods.count { it == "ping" } shouldBe 21
                    }
                }

                should("ask again after a server that could not answer, so one bad moment is not remembered") {
                    runTest {
                        val server = VersionedServer(OUT_OF_MEMORY)
                        val db = Surreal(server.config()).session()
                        shouldThrow<SurrealRpcException> { db.ping() }.message shouldBe "out of memory"

                        server.versionAnswer = named("4.1.5")
                        db.ping()

                        server.methods shouldBe listOf("version", "version", "ping")
                    }
                }

                mapOf(
                    "denies the version method" to VERSION_DENIED,
                    "answers without a version" to "\"result\":null",
                    "answers text with no version in it" to "\"result\":\"surrealdb-dev\"",
                ).forEach { (what, answer) ->
                    should("go to a server that $what, and not ask it again") {
                        runTest {
                            val server = VersionedServer(answer)
                            val db = Surreal(server.config()).session()

                            db.ping()
                            db.ping()

                            server.methods shouldBe listOf("version", "ping", "ping")
                        }
                    }
                }
            }

            context("Surreal.Config.versionCheck = false") {
                should("send the first request to any version without asking for it") {
                    runTest {
                        val server = VersionedServer(named("2.7.0"))

                        Surreal(server.config(versionCheck = false)).session().ping()

                        server.methods shouldBe listOf("ping")
                    }
                }
            }

            context("Session.version") {
                should("answer for a server the driver does not support, so a caller can see which one it is") {
                    runTest {
                        val server = VersionedServer(named("2.7.0"))

                        Surreal(server.config()).session().version() shouldBe "surrealdb-2.7.0"

                        server.methods shouldBe listOf("version")
                    }
                }

                should("leave the session's token out, because SurrealDB answers a stale one with 401") {
                    runTest {
                        val server = VersionedServer(named("4.1.5"))
                        val db = Surreal(server.config()).session()
                        db.authenticate("stale")

                        db.version()
                        db.ping()

                        server.methods shouldBe listOf("version", "authenticate", "version", "ping")
                        server.authorizations shouldBe listOf(null, null, null, "Bearer stale")
                    }
                }
            }
        },
    )
