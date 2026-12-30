package com.surrealdb.kotlin.core.api

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal class ScriptedServer(
    private val result: String,
    private val version: String = "4.1.5",
) {
    private val requests = mutableListOf<JsonObject>()

    val methods: List<String> get() = requests.map { it.getValue("method").jsonPrimitive.content }

    val lastParams: JsonElement? get() = requests.last()["params"]

    suspend fun session(): Session =
        Surreal(
            Surreal.Config(
                url = "http://localhost:8000",
                autoConnect = false,
                httpClientFactory = { HttpClient(engine) },
            ),
        ).session()

    private val engine =
        MockEngine { request ->
            val body = (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
            val call = Json.parseToJsonElement(body).jsonObject.also { requests += it }
            val answer = if (call["method"]?.jsonPrimitive?.content == "version") "\"surrealdb-$version\"" else result
            respond(
                """{"id":"1","result":$answer}""",
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }
}

internal fun json(text: String): JsonElement = Json.parseToJsonElement(text)
