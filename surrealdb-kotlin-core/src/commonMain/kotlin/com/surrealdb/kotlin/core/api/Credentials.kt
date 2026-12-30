package com.surrealdb.kotlin.core.api

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * What a session authenticates as.
 *
 * The `signin` RPC takes one flat object and reads the *set* of keys in it as
 * the level to authenticate at: `{user, pass}` is root, adding `ns` makes it a
 * namespace-level user, adding `db` as well makes it a database-level one, and
 * `ac` names an access method at that level. One key too many, one too few or
 * one misspelled authenticates at a different level rather than naming the key,
 * and answers `There was a problem with authentication`, which is also what a
 * wrong password answers.
 *
 * @see Session.signin
 * @see Session.signup
 */
public sealed interface Credentials {
    public sealed interface ForSignIn : Credentials

    public sealed interface ForSignUp : ForSignIn

    /** A root user, defined by `DEFINE USER … ON ROOT`. */
    public data class RootUser(
        public val user: String,
        public val pass: String,
    ) : ForSignIn

    /** A user defined by `DEFINE USER … ON NAMESPACE` in [namespace]. */
    public data class NamespaceUser(
        public val namespace: Namespace,
        public val user: String,
        public val pass: String,
    ) : ForSignIn

    /** A user defined by `DEFINE USER … ON DATABASE` in [namespace] and [database]. */
    public data class DatabaseUser(
        public val namespace: Namespace,
        public val database: Database,
        public val user: String,
        public val pass: String,
    ) : ForSignIn

    /**
     * A record signed in or up through the access method named by [access],
     * defined by `DEFINE ACCESS … TYPE RECORD`.
     *
     * [vars] are the variables the access method's own `SIGNIN` and `SIGNUP`
     * queries read as `$email`, `$pass` and whatever else they name.
     */
    public data class RecordUser(
        public val namespace: Namespace,
        public val database: Database,
        public val access: String,
        public val vars: JsonObject,
    ) : ForSignUp {
        init {
            val reserved = vars.keys.filter { it in RESERVED_VARIABLES }
            require(reserved.isEmpty()) {
                "A record access variable cannot be named ${reserved.sorted().joinToString()}: " +
                    "the server binds $RESERVED_VARIABLES itself, so flattening one beside them " +
                    "would sign in somewhere else and the access query would still not see it."
            }
        }
    }

    /**
     * The holder of a bearer key, granted by `ACCESS … GRANT` on the access
     * method named by [access] and defined by `DEFINE ACCESS … TYPE BEARER`.
     *
     * Leave out [namespace] and [database] for a method defined on root, and
     * [database] for one defined on a namespace. They are part of the method's
     * address, so naming one it does not have fails as a wrong key does.
     *
     * SurrealDB issues no refresh token for a bearer key, so the driver cannot
     * renew the session. The key signs in again until its grant expires or is
     * revoked: return it from [Surreal.Config.credentialProvider] with
     * [Surreal.Config.autoAuthenticate] on.
     *
     * A method defined on a database needs SurrealDB 4.x. On 3.x the sign-in
     * succeeds and the next request fails, because the server refuses the token
     * it has just issued. 3.x also goes on accepting the token of a revoked
     * grant, on root and on a namespace, until the token expires.
     */
    public data class BearerAccess(
        public val access: String,
        public val key: String,
        public val namespace: Namespace? = null,
        public val database: Database? = null,
    ) : ForSignIn {
        init {
            require(database == null || namespace != null) {
                "A bearer access method on a database needs the namespace the database is in."
            }
        }
    }

    /**
     * The parameters of a `signin` or `signup` call, sent exactly as given.
     *
     * This is the escape for an access method this version does not model. It
     * is checked by nothing, including the reserved names [RecordUser] refuses.
     */
    public data class Raw(
        public val params: JsonObject,
    ) : ForSignUp

    /** A JWT, presented to the `authenticate` RPC rather than to `signin`. */
    public data class Token(
        public val token: String,
    ) : Credentials
}

private val RESERVED_VARIABLES = setOf("ns", "db", "ac")

internal fun Credentials.ForSignIn.toParams(): JsonObject =
    when (this) {
        is Credentials.RootUser -> {
            buildJsonObject {
                put("user", user)
                put("pass", pass)
            }
        }

        is Credentials.NamespaceUser -> {
            buildJsonObject {
                put("user", user)
                put("pass", pass)
                put("ns", namespace.value)
            }
        }

        is Credentials.DatabaseUser -> {
            buildJsonObject {
                put("user", user)
                put("pass", pass)
                put("ns", namespace.value)
                put("db", database.value)
            }
        }

        is Credentials.RecordUser -> {
            buildJsonObject {
                put("ns", namespace.value)
                put("db", database.value)
                put("ac", access)
                vars.forEach { (name, value) -> put(name, value) }
            }
        }

        is Credentials.BearerAccess -> {
            buildJsonObject {
                put("ac", access)
                put("key", key)
                namespace?.let { put("ns", it.value) }
                database?.let { put("db", it.value) }
            }
        }

        is Credentials.Raw -> {
            params
        }
    }
