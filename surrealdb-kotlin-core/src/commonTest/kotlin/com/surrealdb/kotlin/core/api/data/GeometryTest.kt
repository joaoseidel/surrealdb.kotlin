package com.surrealdb.kotlin.core.api.data

import com.surrealdb.kotlin.core.api.data.Geometry.Line
import com.surrealdb.kotlin.core.api.data.Geometry.MultiLine
import com.surrealdb.kotlin.core.api.data.Geometry.MultiPoint
import com.surrealdb.kotlin.core.api.data.Geometry.MultiPolygon
import com.surrealdb.kotlin.core.api.data.Geometry.Point
import com.surrealdb.kotlin.core.api.data.Geometry.Polygon
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

private const val LONDON = """{"type":"Point","coordinates":[-0.118092,51.509865]}"""
private const val TRIANGLE = "[[0.0,0.0],[4.0,0.0],[4.0,4.0],[0.0,0.0]]"
private val london = Point(-0.118092, 51.509865)
private val triangle = Line(listOf(Point(0.0, 0.0), Point(4.0, 0.0), Point(4.0, 4.0), Point(0.0, 0.0)))

private val everyKind =
    mapOf(
        london to LONDON,
        triangle to """{"type":"LineString","coordinates":$TRIANGLE}""",
        Polygon(listOf(triangle, triangle)) to """{"type":"Polygon","coordinates":[$TRIANGLE,$TRIANGLE]}""",
        MultiPoint(listOf(london, Point(1.0, 2.0))) to
            """{"type":"MultiPoint","coordinates":[[-0.118092,51.509865],[1.0,2.0]]}""",
        MultiLine(listOf(triangle)) to """{"type":"MultiLineString","coordinates":[$TRIANGLE]}""",
        MultiPolygon(listOf(Polygon(listOf(triangle)))) to
            """{"type":"MultiPolygon","coordinates":[[$TRIANGLE]]}""",
        Geometry.Collection(listOf(london, Geometry.Collection(emptyList()))) to
            """{"type":"GeometryCollection","geometries":[$LONDON,{"type":"GeometryCollection","geometries":[]}]}""",
    )

class GeometryTest :
    ShouldSpec(
        {
            context("every kind of geometry") {
                should("be written as the GeoJSON SurrealDB reads") {
                    everyKind.forEach { (geometry, geoJson) ->
                        Json.encodeToString(Geometry.serializer(), geometry) shouldBe geoJson
                    }
                }

                should("be read back from the GeoJSON SurrealDB answers with") {
                    everyKind.forEach { (geometry, geoJson) ->
                        Json.decodeFromString(Geometry.serializer(), geoJson) shouldBe geometry
                    }
                }
            }

            context("a coordinate") {
                should("keep its decimal point when it is whole, because SurrealDB 3.x refuses an integer") {
                    Json.encodeToString(Point.serializer(), Point(1.0, -2.0)) shouldBe
                        """{"type":"Point","coordinates":[1.0,-2.0]}"""
                }

                should("be read from an integer too") {
                    Json.decodeFromString(Point.serializer(), """{"coordinates":[1,2],"type":"Point"}""") shouldBe
                        Point(1.0, 2.0)
                }
            }

            context("a field declared as one kind") {
                should("refuse another kind and say which one it got") {
                    val failure =
                        shouldThrow<SerializationException> { Json.decodeFromString(Polygon.serializer(), LONDON) }

                    failure.message shouldContain "Expected a Geometry.Polygon"
                    failure.message shouldContain LONDON
                }
            }

            context("an object that is not a geometry") {
                should("be refused with the object in the message") {
                    listOf(
                        """{"type":"point","coordinates":[1.0,2.0]}""",
                        """{"type":"Point","coordinates":[1.0]}""",
                        """{"type":"Point","coordinates":["a","b"]}""",
                        """{"type":"Point"}""",
                        """{"coordinates":[1.0,2.0]}""",
                    ).forEach { notGeometry ->
                        shouldThrow<SerializationException> {
                            Json.decodeFromString(Geometry.serializer(), notGeometry)
                        }.message shouldBe "Expected a GeoJSON geometry, got $notGeometry"
                    }
                }
            }
        },
    )
