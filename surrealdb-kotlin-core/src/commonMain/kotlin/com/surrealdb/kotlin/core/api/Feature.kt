package com.surrealdb.kotlin.core.api

public enum class Feature {
    LiveQueries,
    Transactions,
    Sessions,
    RefreshTokens,
    ExportImport,

    @Deprecated("SurrealDB 4.0 removed SurrealML, and this driver never implemented it.")
    SurrealML,
}
