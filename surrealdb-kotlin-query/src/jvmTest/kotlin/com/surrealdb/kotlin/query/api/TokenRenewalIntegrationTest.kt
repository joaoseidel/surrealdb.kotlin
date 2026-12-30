package com.surrealdb.kotlin.query.api

import com.surrealdb.kotlin.core.api.Credentials
import com.surrealdb.kotlin.core.api.Database
import com.surrealdb.kotlin.core.api.Namespace
import com.surrealdb.kotlin.core.api.Surreal
import com.surrealdb.kotlin.query.api.query.surql
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

private val NS = Namespace("renewal")
private val DB = Database("renewal")
private val ADA = Credentials.RecordUser(NS, DB, "account", buildJsonObject { put("name", "ada") })

private suspend fun defineAccess(duration: String) {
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
                    WITH REFRESH DURATION FOR TOKEN $duration, FOR SESSION 1h
                """.trimIndent(),
            ),
        )
    } finally {
        client.close()
    }
}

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
        },
    )
