package com.surrealdb.kotlin.query.api

import com.surrealdb.kotlin.core.api.ConnectionEvent
import com.surrealdb.kotlin.core.api.Credentials
import com.surrealdb.kotlin.core.api.Surreal
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.time.Duration.Companion.seconds

private val PAST_THE_KEEPALIVE = 20.seconds

class IdleWebSocketIntegrationTest :
    ShouldSpec(
        {
            defaultTestConfig = integrationTestConfig

            context("a WebSocket nothing is sent over") {
                should("stay open past the server's keepalive, without a reconnect hiding a close") {
                    runBlocking {
                        val endpoint = integrationEndpoint().replace("http://", "ws://").replace("https://", "wss://")
                        val client = Surreal(Surreal.Config(url = endpoint))
                        val events = mutableListOf<ConnectionEvent>()
                        val collector =
                            launch(start = CoroutineStart.UNDISPATCHED) {
                                client.connectionEvents.collect { events += it }
                            }
                        try {
                            val db = client.session()
                            db.signin(Credentials.RootUser("root", "root"))

                            delay(PAST_THE_KEEPALIVE)

                            db.ping() shouldBe true
                            events
                                .filter { it is ConnectionEvent.Disconnected || it is ConnectionEvent.Error }
                                .shouldBeEmpty()
                        } finally {
                            collector.cancelAndJoin()
                            client.close()
                        }
                    }
                }
            }
        },
    )
