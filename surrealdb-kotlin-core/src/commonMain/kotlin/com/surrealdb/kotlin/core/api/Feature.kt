package com.surrealdb.kotlin.core.api

public enum class Feature {
    LiveQueries,
    Transactions,
    Sessions,
    RefreshTokens,
    ExportImport,

    @Deprecated("SurrealDB 4.0 removed SurrealML, and no engine of this driver ever advertised it.")
    SurrealML,
}
