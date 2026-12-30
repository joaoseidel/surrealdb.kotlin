package com.surrealdb.kotlin.query.api

import com.surrealdb.kotlin.core.api.Credentials
import com.surrealdb.kotlin.core.api.Database
import com.surrealdb.kotlin.core.api.Namespace
import com.surrealdb.kotlin.core.api.Session
import com.surrealdb.kotlin.core.api.Surreal
import com.surrealdb.kotlin.core.api.error.SurrealAuthenticationException
import com.surrealdb.kotlin.core.api.error.SurrealException
import com.surrealdb.kotlin.query.api.query.surql
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private const val ACCESS = "ba_service"
private const val USER = "ba_user"

private val NS = Namespace("bearer")
private val DB = Database("bearer")

private suspend fun Session.grant(
    level: String,
    subject: String = "USER $USER",
    tokenDuration: String = "1h",
): String {
    val kind = subject.substringBefore(' ')
    query(
        surql(
            """
            DEFINE USER OVERWRITE $USER ON $level PASSWORD 'unused' ROLES EDITOR;
            DEFINE ACCESS OVERWRITE $ACCESS ON $level TYPE BEARER FOR $kind
                DURATION FOR GRANT 1h, FOR TOKEN $tokenDuration, FOR SESSION $tokenDuration;
            """.trimIndent(),
        ),
    )
    return query(surql("ACCESS $ACCESS ON $level GRANT FOR $subject"))
        .single()
        .content
        .getValue("grant")
        .jsonObject
        .getValue("key")
        .jsonPrimitive
        .content
}

private suspend fun Session.selected(): Map<String, String?> =
    query(surql("RETURN { ac: session::ac(), ns: session::ns(), db: session::db(), rd: <string> session::rd() }"))
        .single()
        .content
        .mapValues { it.value.jsonPrimitive.contentOrNull }

private fun onServer(block: suspend (root: Session, client: Surreal) -> Unit) {
    runBlocking {
        val client = Surreal(Surreal.Config(url = integrationEndpoint()))
        val root = client.session()
        try {
            root.signin(Credentials.RootUser("root", "root"))
            root.use(NS, DB)
            root.query(surql("DEFINE TABLE OVERWRITE ba_person PERMISSIONS FULL; UPSERT ba_person:ada;"))

            block(root, client)
        } finally {
            runCatching {
                root.query(
                    surql(
                        """
                        REMOVE ACCESS IF EXISTS $ACCESS ON ROOT;
                        REMOVE USER IF EXISTS $USER ON ROOT;
                        REMOVE NAMESPACE IF EXISTS ${NS.value};
                        """.trimIndent(),
                    ),
                )
            }
            client.close()
        }
    }
}

class BearerAccessIntegrationTest :
    ShouldSpec(
        {
            defaultTestConfig = integrationTestConfig

            context("Session.signin with a bearer key") {
                should("act as the granted user on root, with no namespace selected") {
                    onServer { root, client ->
                        val key = root.grant("ROOT")
                        val db = client.session()

                        db.signin(Credentials.BearerAccess(ACCESS, key))

                        val selected = db.selected()
                        selected["ac"] shouldBe ACCESS
                        selected["ns"].shouldBeNull()
                    }
                }

                should("act as the granted user on a namespace, with that namespace selected") {
                    onServer { root, client ->
                        val key = root.grant("NAMESPACE")
                        val db = client.session()

                        db.signin(Credentials.BearerAccess(ACCESS, key, NS))

                        val selected = db.selected()
                        selected["ac"] shouldBe ACCESS
                        selected["ns"] shouldBe NS.value
                        selected["db"].shouldBeNull()
                    }
                }

                should("answer with no refresh token, which is why the driver cannot renew the session") {
                    onServer { root, client ->
                        val key = root.grant("NAMESPACE")

                        val tokens = client.session().signin(Credentials.BearerAccess(ACCESS, key, NS))

                        tokens.shouldNotBeNull().refreshToken.shouldBeNull()
                    }
                }

                should("answer a database beside a namespace's key with the message a wrong key gets") {
                    onServer { root, client ->
                        root.grant("DATABASE")
                        val key = root.grant("NAMESPACE")
                        val db = client.session()

                        val oneKeyTooMany =
                            shouldThrow<SurrealAuthenticationException> {
                                db.signin(Credentials.BearerAccess(ACCESS, key, NS, DB))
                            }
                        val wrongKey =
                            shouldThrow<SurrealAuthenticationException> {
                                db.signin(Credentials.BearerAccess(ACCESS, key.dropLast(4) + "0000", NS))
                            }

                        oneKeyTooMany.isInvalidAuth shouldBe true
                        oneKeyTooMany.message shouldBe wrongKey.message
                    }
                }
            }

            context("the token of a grant that was revoked") {
                should("be refused by 4.x, and still be accepted by 3.x") {
                    onServer { root, client ->
                        val key = root.grant("NAMESPACE")
                        val token =
                            client
                                .session()
                                .signin(Credentials.BearerAccess(ACCESS, key, NS))
                                .shouldNotBeNull()
                                .accessToken
                        client.session().authenticate(token)

                        root.queryValues(surql("ACCESS $ACCESS ON NAMESPACE REVOKE ALL"))

                        val db = client.session()
                        if (root.serverMajor() < 4) {
                            db.authenticate(token)
                            db.selected()["ac"] shouldBe ACCESS
                        } else {
                            shouldThrow<SurrealAuthenticationException> { db.authenticate(token) }
                                .isInvalidAuth shouldBe true
                        }
                    }
                }
            }

            context("a bearer key granted on a database") {
                should("act as the granted user on 4.x, and be refused by 3.x at the first request after the sign-in") {
                    onServer { root, client ->
                        val key = root.grant("DATABASE")
                        val db = client.session()

                        db.signin(Credentials.BearerAccess(ACCESS, key, NS, DB)).shouldNotBeNull()

                        if (root.serverMajor() < 4) {
                            shouldThrow<SurrealException> { db.selected() }.message shouldContain "Parse error"
                        } else {
                            db.selected()["db"] shouldBe DB.value
                        }
                    }
                }

                should(
                    "act as the granted record on 4.x, and be refused by 3.x at the first request after the sign-in",
                ) {
                    onServer { root, client ->
                        val key = root.grant("DATABASE", subject = "RECORD ba_person:ada")
                        val db = client.session()

                        db.signin(Credentials.BearerAccess(ACCESS, key, NS, DB)).shouldNotBeNull()

                        if (root.serverMajor() < 4) {
                            shouldThrow<SurrealException> { db.selected() }.message shouldContain
                                "The access method cannot be used"
                        } else {
                            db.selected()["rd"] shouldBe "ba_person:ada"
                        }
                    }
                }
            }

            context("a credentialProvider that returns a bearer key") {
                should("sign in with the same key again once the session has expired") {
                    onServer { root, _ ->
                        val credential =
                            Credentials.BearerAccess(ACCESS, root.grant("NAMESPACE", tokenDuration = "1s"), NS)
                        val config = Surreal.Config(url = integrationEndpoint())
                        val automatic =
                            Surreal(config.copy(autoAuthenticate = true, credentialProvider = { credential }))
                        val manual = Surreal(config)
                        try {
                            val byItself = automatic.session().also { it.signin(credential) }
                            val control = manual.session().also { it.signin(credential) }
                            delay(2_000)

                            shouldThrow<SurrealAuthenticationException> { control.selected() }
                            byItself.selected()["ac"] shouldBe ACCESS
                        } finally {
                            automatic.close()
                            manual.close()
                        }
                    }
                }
            }
        },
    )
