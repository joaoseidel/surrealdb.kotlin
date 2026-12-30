package com.surrealdb.kotlin.core.runtime

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement

@Serializable
internal data class RpcRequest(
    val id: String,
    val method: String,
    val params: List<JsonElement> = emptyList(),
    val txn: String? = null,
    val session: String? = null,
)

@Serializable
internal data class RpcResponse(
    val id: String? = null,
    val result: JsonElement? = null,
    val error: RpcError? = null,
    val method: String? = null,
    val params: JsonArray? = null,
)

@Serializable
internal data class RpcError(
    val code: Int? = null,
    val message: String,
    // Structured error taxonomy (see `surrealdb_types::Error` / `ErrorDetails`
    // server-side): `kind` names the error family (e.g. "NotAllowed",
    // "NotFound") and `details` carries family-specific nested data using the
    // same recursive `{ kind, details? }` shape. Both are optional so older
    // servers/wire formats that only send `code`/`message` still decode.
    // Parsed into a typed `ErrorKind` by `mapRpcError`.
    val kind: String? = null,
    val details: JsonElement? = null,
    val data: JsonElement? = null,
)
