package com.surrealdb.kotlin.core.api.data

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * A SurrealDB geometry, in one of the seven kinds it stores.
 *
 * It travels as GeoJSON in both directions, so a field of any of these types
 * binds, decodes and goes through `content { }` as it is. Declare a field as
 * the kind it holds, `field<Geometry.Point>()`, or as [Geometry] when it can
 * hold several.
 *
 * SurrealDB stores a coordinate as it is given and does not check that it is a
 * place on Earth.
 */
@Serializable(with = GeometrySerializer::class)
public sealed interface Geometry {
    /** One position, longitude first, which is the order GeoJSON and SurrealDB both use. */
    @Serializable(with = PointSerializer::class)
    public data class Point(
        public val longitude: Double,
        public val latitude: Double,
    ) : Geometry

    /** A `LineString`: a path through [points]. */
    @Serializable(with = LineSerializer::class)
    public data class Line(
        public val points: List<Point>,
    ) : Geometry

    /**
     * An area. The first of [rings] is its outline and the rest are holes in it.
     * SurrealDB closes a ring that was left open, so one written without its
     * first point repeated at the end is read back with it.
     */
    @Serializable(with = PolygonSerializer::class)
    public data class Polygon(
        public val rings: List<Line>,
    ) : Geometry

    @Serializable(with = MultiPointSerializer::class)
    public data class MultiPoint(
        public val points: List<Point>,
    ) : Geometry

    @Serializable(with = MultiLineSerializer::class)
    public data class MultiLine(
        public val lines: List<Line>,
    ) : Geometry

    @Serializable(with = MultiPolygonSerializer::class)
    public data class MultiPolygon(
        public val polygons: List<Polygon>,
    ) : Geometry

    /** A `GeometryCollection`: geometries of any kind, another collection included. */
    @Serializable(with = CollectionSerializer::class)
    public data class Collection(
        public val geometries: List<Geometry>,
    ) : Geometry
}

internal abstract class GeoJsonSerializer<G : Geometry>(
    private val kind: String,
    private val narrow: (Geometry) -> G?,
) : KSerializer<G> {
    override val descriptor: SerialDescriptor =
        SerialDescriptor("com.surrealdb.kotlin.core.api.data.$kind", JsonObject.serializer().descriptor)

    override fun serialize(
        encoder: Encoder,
        value: G,
    ) {
        encoder.encodeSerializableValue(JsonObject.serializer(), value.toGeoJson())
    }

    override fun deserialize(decoder: Decoder): G {
        val geoJson = decoder.decodeSerializableValue(JsonObject.serializer())
        return narrow(geoJson.toGeometry()) ?: throw SerializationException("Expected a $kind, got $geoJson")
    }
}

internal object GeometrySerializer : GeoJsonSerializer<Geometry>("Geometry", { it })

internal object PointSerializer : GeoJsonSerializer<Geometry.Point>("Geometry.Point", { it as? Geometry.Point })

internal object LineSerializer : GeoJsonSerializer<Geometry.Line>("Geometry.Line", { it as? Geometry.Line })

internal object PolygonSerializer :
    GeoJsonSerializer<Geometry.Polygon>("Geometry.Polygon", { it as? Geometry.Polygon })

internal object MultiPointSerializer :
    GeoJsonSerializer<Geometry.MultiPoint>("Geometry.MultiPoint", { it as? Geometry.MultiPoint })

internal object MultiLineSerializer :
    GeoJsonSerializer<Geometry.MultiLine>("Geometry.MultiLine", { it as? Geometry.MultiLine })

internal object MultiPolygonSerializer :
    GeoJsonSerializer<Geometry.MultiPolygon>("Geometry.MultiPolygon", { it as? Geometry.MultiPolygon })

internal object CollectionSerializer :
    GeoJsonSerializer<Geometry.Collection>("Geometry.Collection", { it as? Geometry.Collection })

private fun Geometry.toGeoJson(): JsonObject =
    when (this) {
        is Geometry.Point -> geoJson("Point", coordinates())
        is Geometry.Line -> geoJson("LineString", coordinates())
        is Geometry.Polygon -> geoJson("Polygon", coordinates())
        is Geometry.MultiPoint -> geoJson("MultiPoint", points.toJson { it.coordinates() })
        is Geometry.MultiLine -> geoJson("MultiLineString", lines.toJson { it.coordinates() })
        is Geometry.MultiPolygon -> geoJson("MultiPolygon", polygons.toJson { it.coordinates() })
        is Geometry.Collection -> geoJson("GeometryCollection", geometries.toJson { it.toGeoJson() }, "geometries")
    }

private fun geoJson(
    type: String,
    parts: JsonArray,
    name: String = "coordinates",
): JsonObject = JsonObject(mapOf("type" to JsonPrimitive(type), name to parts))

private fun Geometry.Point.coordinates() = JsonArray(listOf(JsonPrimitive(longitude), JsonPrimitive(latitude)))

private fun Geometry.Line.coordinates() = points.toJson { it.coordinates() }

private fun Geometry.Polygon.coordinates() = rings.toJson { it.coordinates() }

private fun <T> List<T>.toJson(element: (T) -> JsonElement) = JsonArray(map(element))

private fun JsonObject.toGeometry(): Geometry =
    try {
        when (val type = part("type").jsonPrimitive.content) {
            "Point" -> part().toPoint()
            "LineString" -> part().toLine()
            "Polygon" -> part().toPolygon()
            "MultiPoint" -> Geometry.MultiPoint(part().jsonArray.map { it.toPoint() })
            "MultiLineString" -> Geometry.MultiLine(part().jsonArray.map { it.toLine() })
            "MultiPolygon" -> Geometry.MultiPolygon(part().jsonArray.map { it.toPolygon() })
            "GeometryCollection" -> Geometry.Collection(part("geometries").jsonArray.map { it.jsonObject.toGeometry() })
            else -> throw IllegalArgumentException("'$type' is not a kind of geometry")
        }
    } catch (e: IllegalArgumentException) {
        throw SerializationException("Expected a GeoJSON geometry, got $this", e)
    }

private fun JsonObject.part(name: String = "coordinates"): JsonElement = requireNotNull(get(name)) { "no $name" }

private fun JsonElement.toPoint(): Geometry.Point {
    require(jsonArray.size == 2) { "a position has a longitude and a latitude" }
    val (longitude, latitude) = jsonArray
    return Geometry.Point(longitude.jsonPrimitive.double, latitude.jsonPrimitive.double)
}

private fun JsonElement.toLine() = Geometry.Line(jsonArray.map { it.toPoint() })

private fun JsonElement.toPolygon() = Geometry.Polygon(jsonArray.map { it.toLine() })
