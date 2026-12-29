package com.surrealdb.kotlin.core.api.data

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.serializer
import kotlin.time.Instant
import kotlin.uuid.Uuid

private inline fun <reified T : Any> decoded(text: String): Range<T> =
    Json.decodeFromJsonElement(serializer<Range<T>>(), JsonPrimitive(text))

class RangeTest :
    ShouldSpec(
        {
            context("the bounds") {
                should("be read with what each side includes") {
                    decoded<Int>("1..5") shouldBe Range(1, 5)
                    decoded<Int>("1..=5") shouldBe Range(1, 5, includeEnd = true)
                    decoded<Int>("1>..5") shouldBe Range(1, 5, includeStart = false)
                    decoded<Int>("1>..=5") shouldBe Range(1, 5, includeStart = false, includeEnd = true)
                    decoded<Int>("-5..-1") shouldBe Range(-5, -1)
                }

                should("be null on a side left open") {
                    decoded<Int>("1..") shouldBe Range(1, null)
                    decoded<Int>("1>..") shouldBe Range(1, null, includeStart = false)
                    decoded<Int>("..5") shouldBe Range(null, 5)
                    decoded<Int>("..=5") shouldBe Range(null, 5, includeEnd = true)
                    decoded<Int>("..") shouldBe Range(null, null)
                }
            }

            context("a bound of each kind") {
                should("be read from SurrealQL's spelling of it") {
                    decoded<Double>("1.5f..2.5f") shouldBe Range(1.5, 2.5)
                    decoded<Double>("0.000000001f..1f") shouldBe Range(0.000000001, 1.0)
                    decoded<Boolean>("false..true") shouldBe Range(false, true)
                    decoded<Instant>("d'2024-01-01T00:00:00Z'..d'2025-01-01T00:00:00Z'") shouldBe
                        Range(Instant.parse("2024-01-01T00:00:00Z"), Instant.parse("2025-01-01T00:00:00Z"))
                    decoded<Uuid>("u'0196a3c2-1234-7abc-8def-0123456789ab'..") shouldBe
                        Range(Uuid.parse("0196a3c2-1234-7abc-8def-0123456789ab"), null)
                }

                should("keep text whole when it holds a range operator or a quote") {
                    decoded<String>("'a..b'..'c'") shouldBe Range("a..b", "c")
                    decoded<String>("'a>..b'>..'c'") shouldBe Range("a>..b", "c", includeStart = false)
                    decoded<String>("\"it's\"..'z'") shouldBe Range("it's", "z")
                    decoded<String>("""'c\\'..'z'""") shouldBe Range("c\\", "z")
                }

                should("be read when it is an array or an object") {
                    decoded<JsonArray>("[1, 'a']..[2, 'b..c']") shouldBe
                        Range(
                            JsonArray(listOf(JsonPrimitive(1), JsonPrimitive("a"))),
                            JsonArray(listOf(JsonPrimitive(2), JsonPrimitive("b..c"))),
                        )
                    decoded<JsonObject>("{ a: 1 }..{ a: 2 }") shouldBe
                        Range(JsonObject(mapOf("a" to JsonPrimitive(1))), JsonObject(mapOf("a" to JsonPrimitive(2))))
                }

                should("be read when it is a record, bare from 3.x and in parentheses from 4.x") {
                    val users = Range(RecordId("user", 1), RecordId("user", "a b"), includeEnd = true)

                    decoded<RecordId>("user:1..=user:`a b`") shouldBe users
                    decoded<RecordId>("(user:1)..=(user:`a b`)") shouldBe users
                    decoded<RecordId>("(user:[1, ')'])..") shouldBe Range(RecordId.parse("user:[1, ')']"), null)
                }
            }

            context("text that is not a range") {
                should("be refused with the text in the message") {
                    listOf("", "5", "1.5", "1.", "1..2..3..4", "'a..'b'", ">..5").forEach { text ->
                        shouldThrow<SerializationException> { decoded<Int>(text) }.message shouldContain "'$text'"
                    }
                }

                should("be refused when a bound is not of the declared type") {
                    shouldThrow<SerializationException> { decoded<Int>("'a'..'z'") }
                    shouldThrow<SerializationException> { decoded<Int>("NONE..5") }
                }
            }

            context("a range in a JSON payload") {
                should("be refused, because SurrealDB would store its text") {
                    shouldThrow<SerializationException> {
                        Json.encodeToString(serializer<Range<Int>>(), Range(1, 5))
                    }.message shouldContain "set { }"
                }
            }
        },
    )
