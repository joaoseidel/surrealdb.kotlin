package com.surrealdb.kotlin.query.api

import com.surrealdb.kotlin.core.api.ConnectionEvent
import com.surrealdb.kotlin.core.api.Credentials
import com.surrealdb.kotlin.core.api.Database
import com.surrealdb.kotlin.core.api.Namespace
import com.surrealdb.kotlin.core.api.Session
import com.surrealdb.kotlin.core.api.Surreal
import com.surrealdb.kotlin.core.api.error.SurrealAuthenticationException
import com.surrealdb.kotlin.query.api.query.surql
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

private val NS = Namespace("renewal")
private val DB = Database("renewal")
private val ADA = Credentials.RecordUser(NS, DB, "account", buildJsonObject { put("name", "ada") })

private suspend fun defineAccess(
    duration: String,
    refresh: Boolean = true,
) {
    val client = Surreal(Surreal.Config(url = integrationEndpoint()))
    try {
        val root = client.session()
        root.signin(Credentials.RootUser("root", "root"))
        root.use(NS, DB)
        root.query(
            surql(
                """
                DEFINE ACCESS OVERWRITE account ON DATABASE TYPE RECORD
                    SIGNUP (CREATE user SET name = ${'$'}name)
                    SIGNIN (SELECT * FROM user WHERE name = ${'$'}name)
                    ${if (refresh) "WITH REFRESH" else ""} DURATION FOR TOKEN $duration, FOR SESSION 1h
                """.trimIndent(),
            ),
        )
    } finally {
        client.close()
    }
}

private suspend fun Session.access(): String? =
    query(surql("RETURN { access: \$access }"))
        .single()
        .content["access"]
        ?.jsonPrimitive
        ?.content

class TokenRenewalIntegrationTest :
    ShouldSpec(
        {
            defaultTestConfig = integrationTestConfig

            context("a record user whose access method issues refresh tokens") {
                should("renew twice, because each renewal spends the refresh token it was given") {
                    runBlocking {
                        defineAccess(duration = "10s")
                        val client =
                            Surreal(Surreal.Config(url = integrationEndpoint(), tokenRenewalLeadMillis = 9_000))
                        try {
                            val db = client.session()
                            db
                                .signup(ADA)
                                .shouldNotBeNull()
                                .refreshToken
                                .shouldNotBeNull()
                            val held = mutableSetOf(db.accessToken())

                            withTimeout(9_000) {
                                while (held.size < 3) {
                                    delay(50)
                                    held += db.accessToken()
                                }
                            }

                            val row = db.query(surql("RETURN { access: \$access, ns: session::ns() }")).single()
                            row.content["access"]?.jsonPrimitive?.content shouldBe "account"
                            row.content["ns"]?.jsonPrimitive?.content shouldBe "renewal"
                        } finally {
                            client.close()
                        }
                    }
                }
            }

            context("a session and its fork, holding one refresh token") {
                should("both stay signed in through two renewals, with no renewal refused") {
                    runBlocking {
                        defineAccess(duration = "10s")
                        val client =
                            Surreal(Surreal.Config(url = integrationEndpoint(), tokenRenewalLeadMillis = 9_000))
                        val failures = mutableListOf<ConnectionEvent>()
                        val watcher =
                            launch {
                                client.connectionEvents.collect { if (it is ConnectionEvent.Error) failures += it }
                            }
                        try {
                            val source = client.session().also { it.signup(ADA) }
                            val fork = source.forkSession()
                            val held = mutableSetOf(fork.accessToken())

                            withTimeout(9_000) {
                                while (held.size < 3) {
                                    delay(50)
                                    held += fork.accessToken()
                                }
                            }

                            source.accessToken() shouldBe fork.accessToken()
                            source.access() shouldBe "account"
                            fork.access() shouldBe "account"
                            failures.shouldBeEmpty()
                        } finally {
                            watcher.cancel()
                            client.close()
                        }
                    }
                }
            }

            context("a session whose token has expired") {
                should("sign in again, by itself with autoAuthenticate and by hand without it") {
                    runBlocking {
                        defineAccess(duration = "1s", refresh = false)
                        val config = Surreal.Config(url = integrationEndpoint())
                        val automatic = Surreal(config.copy(autoAuthenticate = true, credentialProvider = { ADA }))
                        val manual = Surreal(config)
                        try {
                            val byItself = automatic.session().also { it.signup(ADA) }
                            val byHand = manual.session().also { it.signup(ADA) }
                            delay(2_000)

                            shouldThrow<SurrealAuthenticationException> { byHand.access() }
                            byHand.signin(ADA)

                            byHand.access() shouldBe "account"
                            byItself.access() shouldBe "account"
                        } finally {
                            automatic.close()
                            manual.close()
                        }
                    }
                }
            }
        },
    )
