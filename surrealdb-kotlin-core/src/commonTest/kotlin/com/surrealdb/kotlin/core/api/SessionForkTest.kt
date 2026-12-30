package com.surrealdb.kotlin.core.api

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

private const val TOKEN = "h.eyJJRCI6ImEifQ.s"

private suspend fun Session.variables(): Map<String, JsonElement> = controller.snapshot(sessionId).variables

private suspend fun Surreal.signedInSession(): Session =
    session().also {
        it.authenticate(TOKEN)
        it.use(Namespace("n"), Database("d"))
        it.`let`("v", 1)
    }

class SessionForkTest :
    ShouldSpec(
        {
            context("Session.forkSession") {
                should("copy the token, the pair and the variables without asking the server") {
                    runTest {
                        val server = VersionedServer(named("4.1.5"))
                        val source = Surreal(server.config()).signedInSession()
                        val before = server.methods.size

                        val fork = source.forkSession()

                        fork.id shouldNotBe source.id
                        fork.accessToken() shouldBe TOKEN
                        fork.namespace() shouldBe "n"
                        fork.database() shouldBe "d"
                        fork.variables() shouldBe mapOf("v" to JsonPrimitive(1))
                        server.methods.size shouldBe before
                    }
                }

                should("leave the source as it was when the fork changes") {
                    runTest {
                        val source = Surreal(VersionedServer(named("4.1.5")).config()).signedInSession()
                        val fork = source.forkSession()

                        fork.`let`("v", 2)
                        fork.use(Database("other"))
                        fork.invalidate()

                        source.variables() shouldBe mapOf("v" to JsonPrimitive(1))
                        source.database() shouldBe "d"
                        source.accessToken() shouldBe TOKEN
                    }
                }

                should("leave the fork as it was when the source is reset and closed") {
                    runTest {
                        val client = Surreal(VersionedServer(named("4.1.5")).config())
                        val source = client.signedInSession()
                        val fork = source.forkSession()

                        source.reset()
                        client.closeSession(source)

                        source.runCatching { accessToken() }.getOrNull().shouldBeNull()
                        fork.variables() shouldBe mapOf("v" to JsonPrimitive(1))
                        fork.database() shouldBe "d"
                        fork.accessToken() shouldBe TOKEN
                    }
                }

                should("refuse a closed session, which has nothing left to copy") {
                    runTest {
                        val client = Surreal(VersionedServer(named("4.1.5")).config())
                        val closed = client.session()
                        client.closeSession(closed)

                        shouldThrow<IllegalStateException> { closed.forkSession() }
                    }
                }
            }
        },
    )
