package com.surrealdb.kotlin.query.api.query

import com.surrealdb.kotlin.core.api.data.FileRef
import com.surrealdb.kotlin.core.api.data.Geometry
import com.surrealdb.kotlin.core.api.data.Row
import com.surrealdb.kotlin.query.api.data.Field
import com.surrealdb.kotlin.query.api.data.Table
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.time.Instant
import kotlin.uuid.Uuid

private object Landmarks : Table("landmark") {
    val opened by field<Instant>()
    val visits by field<List<Instant>>()
    val code by field<Uuid>()
    val codes by field<List<Uuid>>()
    val spot by field<Geometry.Point>()
    val shape by field<Geometry>()
    val doc by field<FileRef>()
    val docs by field<List<FileRef>>()
}

private val context = RecordingContext()
private val PLACEHOLDER = Regex("[$]_[0-9]+")

/**
 * How [value] is written by `set { }`, `where { }`, a function argument and
 * `surqlTemplate`, in that order, with `?` for each bound parameter.
 */
private inline fun <reified V> spellings(
    field: Field<V>,
    value: V,
): List<String> =
    listOf(
        context
            .update(Landmarks)
            .set { it[field] = value }
            .compile()
            .surql
            .substringAfter(" SET $field = "),
        with(Landmarks) { field eq value }.toSurQL().surql.removeSurrounding("($field = ", ")"),
        context
            .run("fn::seen")
            .args(value)
            .compile()
            .surql
            .removeSurrounding("fn::seen(", ")"),
        surqlTemplate { bind(value) }.surql,
    ).map { PLACEHOLDER.replace(it, "?") }

private infix fun List<String>.shouldAllBe(surql: String) = this shouldBe List(4) { surql }

class TypedValueTest :
    ShouldSpec(
        {
            context("a datetime") {
                val moment = Instant.parse("2024-01-02T03:04:05.123456789Z")

                should("be named with type::datetime wherever a value goes") {
                    spellings(Landmarks.opened, moment) shouldAllBe "type::datetime(?)"
                    surqlTemplate { bind(moment) }.bindings.values.single() shouldBe
                        JsonPrimitive("2024-01-02T03:04:05.123456789Z")
                }

                should("be named one by one inside a collection") {
                    with(Landmarks) { opened inside listOf(moment, moment) }.toSurQL().surql shouldBe
                        "(opened IN [type::datetime(\$_0), type::datetime(\$_1)])"
                    surqlTemplate { "RETURN ${bind(listOf(moment))}" }.surql shouldBe "RETURN [type::datetime(\$_0)]"
                }

                should("be read back from the server's text, alone and in an array") {
                    val row =
                        Row.fromJson(
                            Json,
                            buildJsonObject {
                                put("opened", "2024-01-02T03:04:05.123456789Z")
                                putJsonArray("visits") { add("2024-01-02T03:04:05.123456789Z") }
                            },
                        )

                    row[Landmarks.opened] shouldBe moment
                    row[Landmarks.visits] shouldBe listOf(moment)
                }
            }

            context("a uuid") {
                val text = "0196a3c2-1234-7abc-8def-0123456789ab"
                val uuid = Uuid.parse(text)

                should("be named with type::uuid wherever a value goes") {
                    spellings(Landmarks.code, uuid) shouldAllBe "type::uuid(?)"
                    surqlTemplate { bind(uuid) }.bindings.values.single() shouldBe JsonPrimitive(text)
                }

                should("be named one by one inside a collection") {
                    with(Landmarks) { code inside listOf(uuid) }.toSurQL().surql shouldBe "(code IN [type::uuid(\$_0)])"
                    with(Landmarks) { codes contains uuid }.toSurQL().surql shouldBe "(codes CONTAINS type::uuid(\$_0))"
                }

                should("travel in a content payload as its text, which the server reads as a uuid") {
                    context
                        .create(Landmarks)
                        .content { it[code] = uuid }
                        .compile()
                        .bindings.values
                        .last() shouldBe
                        buildJsonObject { put("code", text) }
                }

                should("be read back from the server's text") {
                    Row.fromJson(Json, buildJsonObject { put("code", text) })[Landmarks.code] shouldBe uuid
                }
            }

            context("a geometry") {
                val spot = Geometry.Point(-0.118092, 51.509865)
                val geoJson = Json.parseToJsonElement("""{"type":"Point","coordinates":[-0.118092,51.509865]}""")

                should("be named with type::geometry wherever a value goes") {
                    spellings(Landmarks.spot, spot) shouldAllBe "type::geometry(?)"
                    spellings(Landmarks.shape, spot) shouldAllBe "type::geometry(?)"
                    surqlTemplate { bind(spot) }.bindings.values.single() shouldBe geoJson
                }

                should("be read back as the kind the field declares, and as any kind") {
                    val row = Row.fromJson(Json, JsonObject(mapOf("spot" to geoJson, "shape" to geoJson)))

                    row[Landmarks.spot] shouldBe spot
                    row[Landmarks.shape] shouldBe spot
                }
            }

            context("a file") {
                val file = FileRef("a:b", "readme.md")

                should("be named with type::file wherever a value goes, its bucket kept a string") {
                    spellings(Landmarks.doc, file) shouldAllBe "type::file(type::string(?), ?)"
                    surqlTemplate { bind(file) }.bindings.values.toList() shouldBe
                        listOf(JsonPrimitive("a:b"), JsonPrimitive("/readme.md"))
                }

                should("be named one by one inside a collection") {
                    spellings(Landmarks.docs, listOf(file, file)) shouldAllBe
                        "[type::file(type::string(?), ?), type::file(type::string(?), ?)]"
                }

                should("be refused by content, which sends JSON") {
                    shouldThrow<SerializationException> { context.create(Landmarks).content { it[doc] = file } }
                }
            }
        },
    )
