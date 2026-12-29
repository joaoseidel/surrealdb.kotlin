package com.surrealdb.kotlin.query.api.query

import com.surrealdb.kotlin.query.api.data.Nested
import com.surrealdb.kotlin.query.api.data.Table
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json

private object Places : Table("place") {
    object Address : Nested("address") {
        object Geo : Nested("address.geo") {
            val lat by field<Double>()
        }

        val geo = nested(Geo)
    }

    val address = nested(Address)
}

private fun serverDefining(field: String): RecordingContext =
    RecordingContext(
        result =
            Json.parseToJsonElement(
                """
                [
                  { "tables": { "place": "DEFINE TABLE place TYPE NORMAL SCHEMAFULL PERMISSIONS NONE" } },
                  { "fields": { "$field": "DEFINE FIELD $field ON place TYPE option<float>" } }
                ]
                """.trimIndent(),
            ),
    )

class SchemaCheckTest :
    ShouldSpec(
        {
            context("checkSchema over a table with groups") {
                should("report nothing for a leaf the server defines alone, because a group declares leaves") {
                    serverDefining("address.geo.lat").checkSchema(Places).shouldBeEmpty()
                }

                should("name the leaf when the server defines only the object above it") {
                    serverDefining("address.geo").checkSchema(Places) shouldBe
                        listOf("place.address.geo.lat is not defined on the server. Known fields: address.geo.")
                }
            }
        },
    )
