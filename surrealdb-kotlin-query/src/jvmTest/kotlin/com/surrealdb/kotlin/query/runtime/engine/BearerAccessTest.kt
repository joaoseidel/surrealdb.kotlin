package com.surrealdb.kotlin.query.runtime.engine

import com.surrealdb.kotlin.core.api.Credentials
import com.surrealdb.kotlin.core.api.Database
import com.surrealdb.kotlin.core.api.Namespace
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val KEY = "surreal-bearer-id-key"

private fun signinParams(vararg keys: Pair<String, String>): JsonArray =
    buildJsonArray { add(buildJsonObject { keys.forEach { (name, value) -> put(name, value) } }) }

private fun FakeSurrealServer.signins(): List<JsonElement?> =
    received.filter { it.method() == "signin" }.map { it["params"] }

class BearerAccessTest :
    ShouldSpec(
        {
            context("Session.signin with a bearer key") {
                should("send the keys of the level the method is defined on and nothing else") {
                    withServer { server, _, db ->
                        db.signin(Credentials.BearerAccess("service", KEY))
                        db.signin(Credentials.BearerAccess("service", KEY, Namespace("app")))
                        db.signin(Credentials.BearerAccess("service", KEY, Namespace("app"), Database("prod")))

                        server.signins() shouldBe
                            listOf(
                                signinParams("ac" to "service", "key" to KEY),
                                signinParams("ac" to "service", "key" to KEY, "ns" to "app"),
                                signinParams("ac" to "service", "key" to KEY, "ns" to "app", "db" to "prod"),
                            )
                    }
                }
            }

            context("a credentialProvider that returns a bearer key") {
                should("sign in with it when the server refuses a request, and repeat the request") {
                    val key = Credentials.BearerAccess("service", KEY, Namespace("app"))
                    withServer(credentialProvider = { key }) { server, _, db ->
                        server.invalidAuthOnceMethod = "ping"

                        db.ping()

                        server.received.map { it.method() } shouldBe
                            listOf("version", "attach", "ping", "signin", "ping")
                        server.signins() shouldBe
                            listOf(signinParams("ac" to "service", "key" to KEY, "ns" to "app"))
                    }
                }
            }
        },
    )
