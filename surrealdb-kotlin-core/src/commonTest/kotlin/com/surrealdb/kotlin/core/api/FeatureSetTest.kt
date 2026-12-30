package com.surrealdb.kotlin.core.api

import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode

private fun clientOn(url: String): Surreal =
    Surreal(
        Surreal.Config(
            url = url,
            autoConnect = false,
            httpClientFactory = { _ -> HttpClient(MockEngine { respond("{}", HttpStatusCode.OK) }) },
        ),
    )

class FeatureSetTest :
    ShouldSpec(
        {
            context("Surreal.features") {
                should(
                    "advertise export, import and token renewal on HTTP, because that is all the HTTP engine implements",
                ) {
                    clientOn("http://localhost:8000").features shouldBe
                        setOf(Feature.ExportImport, Feature.RefreshTokens)
                }

                should("leave export and import off WebSocket, because the server has no such RPC") {
                    clientOn("ws://localhost:8000").features shouldBe
                        setOf(
                            Feature.LiveQueries,
                            Feature.Sessions,
                            Feature.Transactions,
                            Feature.TransactionOptions,
                            Feature.RefreshTokens,
                        )
                }

                listOf(
                    Feature.SurrealML,
                    Feature.QueryStreaming,
                    Feature.SqlDialects,
                    Feature.QueryTrace,
                ).forEach { feature ->
                    should("advertise $feature on neither engine until something implements it") {
                        (feature in clientOn("http://localhost:8000").features) shouldBe false
                        (feature in clientOn("wss://localhost:8000").features) shouldBe false
                    }
                }
            }
        },
    )
