package com.surrealdb.kotlin.query.api

import com.surrealdb.kotlin.core.api.Credentials
import com.surrealdb.kotlin.core.api.Database
import com.surrealdb.kotlin.core.api.Namespace
import com.surrealdb.kotlin.core.api.Session
import com.surrealdb.kotlin.core.api.Surreal
import com.surrealdb.kotlin.core.api.error.SurrealLiveQueryException
import com.surrealdb.kotlin.core.api.live.LiveQueryEvent
import com.surrealdb.kotlin.query.api.query.surql
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.time.Duration.Companion.seconds

private val NS = Namespace("isolation")
private val DB = Database("isolation")
private val ROOT = Credentials.RootUser("root", "root")

private fun account(name: String) = Credentials.RecordUser(NS, DB, "account", buildJsonObject { put("name", name) })

private suspend fun Session.asked(expression: String): String? =
    query(surql("RETURN { answer: $expression }"))
        .single()
        .content["answer"]
        ?.jsonPrimitive
        ?.contentOrNull

private fun onOneSocket(block: suspend CoroutineScope.(client: Surreal, root: Session) -> Unit) {
    runBlocking {
        val endpoint = integrationEndpoint().replace("http://", "ws://").replace("https://", "wss://")
        val client = Surreal(Surreal.Config(url = endpoint))
        try {
            val root = client.session()
            root.signin(ROOT)
            root.use(NS, DB)
            root.query(
                surql(
                    """
                    DEFINE ACCESS OVERWRITE account ON DATABASE TYPE RECORD
                        SIGNUP (CREATE user SET name = ${'$'}name)
                        DURATION FOR SESSION 1h;
                    REMOVE TABLE IF EXISTS note;
                    DEFINE TABLE note PERMISSIONS FULL;
                    DEFINE TABLE OVERWRITE user PERMISSIONS FULL;
                    """.trimIndent(),
                ),
            )
            block(client, root)
        } finally {
            client.close()
        }
    }
}

class SessionIsolationIntegrationTest :
    ShouldSpec(
        {
            defaultTestConfig = integrationTestConfig

            context("two record users sharing a socket") {
                should("never have a query answered as the other, however the queries interleave") {
                    onOneSocket { client, _ ->
                        val users =
                            listOf("ada", "bob").map { name ->
                                client.session().also { it.signup(account(name)) } to
                                    name
                            }

                        val answeredAsTheOther =
                            withTimeout(20.seconds) {
                                List(200) { users[it % 2] }
                                    .map { (session, name) ->
                                        async(Dispatchers.IO) { name to session.asked("\$auth.name") }
                                    }.awaitAll()
                                    .filter { (name, answer) -> name != answer }
                            }

                        answeredAsTheOther.shouldBeEmpty()
                    }
                }
            }

            context("sessions with different pairs, variables and users on one socket") {
                should("each keep their own") {
                    onOneSocket { client, root ->
                        val elsewhere = client.session()
                        elsewhere.signin(ROOT)
                        elsewhere.use(NS, Database("elsewhere"))
                        root.`let`("who", "root")
                        elsewhere.`let`("who", "elsewhere")

                        val answers =
                            List(40) { if (it % 2 == 0) root else elsewhere }
                                .map { async(Dispatchers.IO) { it.asked("session::db() + '/' + \$who") } }
                                .awaitAll()

                        answers.toSet() shouldBe setOf("isolation/root", "elsewhere/elsewhere")
                        answers.count { it == "isolation/root" } shouldBe 20
                    }
                }

                should("leave a session usable after another resets, and after its own reset") {
                    onOneSocket { client, root ->
                        val other = client.session()
                        other.signin(ROOT)
                        other.use(NS, DB)

                        other.reset()

                        root.asked("session::db()") shouldBe "isolation"
                        other.signin(ROOT)
                        other.use(NS, DB)
                        other.asked("session::db()") shouldBe "isolation"
                    }
                }
            }

            context("Surreal.sessions") {
                should("answer with the sessions the server holds for this client, and no other client's") {
                    onOneSocket { client, root ->
                        onOneSocket { _, _ -> }
                        val ada = client.session().also { it.signup(account("ada")) }
                        val fork = ada.forkSession().also { it.ping() }
                        client.session()

                        client.sessions() shouldBe setOf(root.id, ada.id, fork.id)
                        client.closeSession(ada)
                        client.sessions() shouldBe setOf(root.id, fork.id)
                    }
                }
            }

            context("a live query on a socket other users share") {
                should("keep delivering while they sign in, sign out and close their sessions") {
                    onOneSocket { client, root ->
                        val ada = client.session()
                        ada.signup(account("ada"))
                        val seen = mutableListOf<LiveQueryEvent<JsonElement>>()
                        val collector = launch { ada.liveEvents<JsonElement>("note").collect { seen += it } }
                        withTimeout(10.seconds) { while (client.activeLiveQueries.value.isEmpty()) delay(5) }

                        val bob = client.session()
                        bob.signup(account("bob"))
                        bob.asked("\$auth.name") shouldBe "bob"
                        bob.invalidate()
                        client.closeSession(bob)
                        root.query(surql("CREATE note:first"))

                        withTimeout(10.seconds) { while (seen.isEmpty()) delay(5) }
                        seen.map { it.record?.toString() }.shouldContainExactly("note:first")
                        collector.cancel()
                    }
                }

                should("keep delivering after its own user signs in again, and fail once that user signs out") {
                    onOneSocket { client, root ->
                        val seen = mutableListOf<LiveQueryEvent<JsonElement>>()
                        val watcher = client.session()
                        watcher.signin(ROOT)
                        watcher.use(NS, DB)
                        val outcome =
                            async { runCatching { watcher.liveEvents<JsonElement>("note").collect { seen += it } } }
                        withTimeout(10.seconds) { while (client.activeLiveQueries.value.isEmpty()) delay(5) }

                        watcher.signin(ROOT)
                        watcher.ping()
                        root.query(surql("CREATE note:again"))
                        withTimeout(10.seconds) { while (seen.isEmpty()) delay(5) }
                        watcher.invalidate()

                        withTimeout(
                            10.seconds,
                        ) { outcome.await() }.exceptionOrNull().shouldBeInstanceOf<SurrealLiveQueryException>()
                        seen.map { it.record?.toString() }.shouldContainExactly("note:again")
                    }
                }
            }
        },
    )
