package com.surrealdb.kotlin.query.api

import com.surrealdb.kotlin.core.api.Credentials
import com.surrealdb.kotlin.core.api.Database
import com.surrealdb.kotlin.core.api.Namespace
import com.surrealdb.kotlin.core.api.Session
import com.surrealdb.kotlin.core.api.Surreal
import com.surrealdb.kotlin.core.api.error.SurrealAuthenticationException
import com.surrealdb.kotlin.query.api.query.surql
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

private val NS = Namespace("fork")
private val DB = Database("fork")
private val ADA = Credentials.RecordUser(NS, DB, "account", buildJsonObject { put("name", "ada") })

private suspend fun Session.context(): JsonObject =
    query(
        surql("RETURN { ac: \$access, name: \$auth.name, ns: session::ns(), db: session::db(), v: \$v }"),
    ).single().content

class SessionForkIntegrationTest :
    ShouldSpec(
        {
            defaultTestConfig = integrationTestConfig

            context("the fork of a record user's session") {
                should("be the same user with the same pair and variables, and stay so once the source signs out") {
                    runBlocking {
                        val client = Surreal(Surreal.Config(url = integrationEndpoint()))
                        try {
                            val root = client.session()
                            root.signin(Credentials.RootUser("root", "root"))
                            root.use(NS, DB)
                            root.query(
                                surql(
                                    """
                                    DEFINE TABLE OVERWRITE user PERMISSIONS FULL;
                                    DEFINE ACCESS OVERWRITE account ON DATABASE TYPE RECORD
                                        SIGNUP (CREATE user SET name = ${'$'}name)
                                    """.trimIndent(),
                                ),
                            )
                            val source = client.session()
                            source.signup(ADA)
                            source.use(NS, DB)
                            source.`let`("v", 7)
                            val expected = source.context()
                            expected["name"]?.jsonPrimitive?.content shouldBe "ada"

                            val fork = source.forkSession()

                            fork.context() shouldBe expected
                            source.invalidate()
                            fork.context() shouldBe expected
                            shouldThrow<SurrealAuthenticationException> { source.context() }
                        } finally {
                            client.close()
                        }
                    }
                }
            }
        },
    )
