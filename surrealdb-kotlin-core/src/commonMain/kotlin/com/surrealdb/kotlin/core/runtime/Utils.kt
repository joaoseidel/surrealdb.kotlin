package com.surrealdb.kotlin.core.runtime

import com.surrealdb.kotlin.core.api.Surreal
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

@OptIn(ExperimentalUuidApi::class)
internal fun randomId(): String = Uuid.random().toString()

internal val Surreal.Config.requestLimitMillis: Long? get() = requestTimeoutMillis.takeIf { it > 0 }

internal val Surreal.Config.connectLimitMillis: Long get() = requestLimitMillis ?: 30_000

internal fun isWsUrl(url: String): Boolean = url.startsWith("ws://") || url.startsWith("wss://")

internal fun normalizeRpcEndpoint(url: String): String {
    val base = if (isWsUrl(url)) wsToHttpUrl(url) else url
    val trimmed = base.trimEnd('/')
    return if (trimmed.endsWith("/rpc")) trimmed else "$trimmed/rpc"
}

internal fun httpBaseUrl(url: String): String = wsToHttpUrl(url).trimEnd('/').removeSuffix("/rpc")

internal fun deriveWsEndpoint(url: String): String {
    val rpc =
        if (isWsUrl(url)) {
            val base = url.trimEnd('/')
            if (base.endsWith("/rpc")) base else "$base/rpc"
        } else {
            val trimmed = url.trimEnd('/')
            val withRpc = if (trimmed.endsWith("/rpc")) trimmed else "$trimmed/rpc"
            httpToWsUrl(withRpc)
        }
    return rpc
}

internal fun httpToWsUrl(url: String): String =
    when {
        url.startsWith("https://") -> "wss://${url.removePrefix("https://")}"
        url.startsWith("http://") -> "ws://${url.removePrefix("http://")}"
        else -> url
    }

internal fun wsToHttpUrl(url: String): String =
    when {
        url.startsWith("wss://") -> "https://${url.removePrefix("wss://")}"
        url.startsWith("ws://") -> "http://${url.removePrefix("ws://")}"
        else -> url
    }
