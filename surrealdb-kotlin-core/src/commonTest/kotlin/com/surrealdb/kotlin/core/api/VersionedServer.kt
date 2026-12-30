package com.surrealdb.kotlin.core.api

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal class VersionedServer(
    var versionAnswer: String,
) {
    private val recording = Mutex()
    val methods = mutableListOf<String>()
    val authorizations = mutableListOf<String?>()

    val http =
        HttpClient(
            MockEngine { request ->
                val method =
                    if (request.url.encodedPath.endsWith("/rpc")) {
                        val body = (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
                        Json
                            .parseToJsonElement(body)
                            .jsonObject
                            .getValue("method")
                            .jsonPrimitive.content
                    } else {
                        request.url.encodedPath
                    }
                recording.withLock {
                    methods += method
                    authorizations += request.headers[HttpHeaders.Authorization]
                }
                respond(
                    """{"id":"1",${if (method == "version") versionAnswer else "\"result\":null"}}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            },
        )

    fun config(versionCheck: Boolean = true) =
        Surreal.Config(
            url = "http://localhost:8000",
            autoConnect = false,
            versionCheck = versionCheck,
            httpClientFactory = { http },
        )
}

internal fun named(version: String) = "\"result\":\"surrealdb-$version\""

internal const val VERSION_DENIED =
    """"error":{"code":-32602,"message":"Method not allowed","kind":"NotAllowed",""" +
        """"details":{"kind":"Method","details":{"name":"version"}}}"""

internal const val OUT_OF_MEMORY = """"error":{"code":-32000,"message":"out of memory","kind":"Internal"}"""
