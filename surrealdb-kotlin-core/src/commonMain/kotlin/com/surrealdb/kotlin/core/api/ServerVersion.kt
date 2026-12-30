package com.surrealdb.kotlin.core.api

internal data class ServerVersion(
    val major: Int,
    val minor: Int,
    val patch: Int,
) : Comparable<ServerVersion> {
    override fun compareTo(other: ServerVersion): Int =
        compareValuesBy(this, other, ServerVersion::major, ServerVersion::minor, ServerVersion::patch)

    override fun toString(): String = "$major.$minor.$patch"

    companion object {
        val MINIMUM = ServerVersion(3, 0, 0)
        val MAXIMUM = ServerVersion(5, 0, 0)

        private val RELEASE = Regex("""^(?:surrealdb-)?v?(\d{1,9})\.(\d{1,9})(?:\.(\d{1,9}))?""")

        fun parse(text: String): ServerVersion? {
            val (major, minor, patch) = RELEASE.find(text.trim())?.destructured ?: return null
            return ServerVersion(major.toInt(), minor.toInt(), patch.toIntOrNull() ?: 0)
        }
    }
}
