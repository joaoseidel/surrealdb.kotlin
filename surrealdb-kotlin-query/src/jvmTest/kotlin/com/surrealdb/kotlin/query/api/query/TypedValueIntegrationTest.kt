package com.surrealdb.kotlin.query.api.query

import com.surrealdb.kotlin.core.api.Credentials
import com.surrealdb.kotlin.core.api.Database
import com.surrealdb.kotlin.core.api.Namespace
import com.surrealdb.kotlin.core.api.Session
import com.surrealdb.kotlin.core.api.Surreal
import com.surrealdb.kotlin.core.api.data.FileRef
import com.surrealdb.kotlin.core.api.data.Geometry
import com.surrealdb.kotlin.core.api.data.Range
import com.surrealdb.kotlin.core.api.data.RecordId
import com.surrealdb.kotlin.core.api.data.Row
import com.surrealdb.kotlin.core.api.error.SurrealRpcException
import com.surrealdb.kotlin.query.api.data.Field
import com.surrealdb.kotlin.query.api.data.Table
import com.surrealdb.kotlin.query.api.data.get
import com.surrealdb.kotlin.query.api.integrationEndpoint
import com.surrealdb.kotlin.query.api.integrationTestConfig
import com.surrealdb.kotlin.query.api.serverMajor
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlin.time.Instant
import kotlin.uuid.Uuid

private object Sites : Table("tv_site") {
    val id = recordId()
    val opened by field<Instant>()
    val visits by field<List<Instant>>()
    val code by field<Uuid>()
    val codes by field<List<Uuid>>()
    val spot by field<Geometry.Point>()
    val shape by field<Geometry>()
    val doc by field<FileRef>()
    val docs by field<List<FileRef>>()
    val span by field<Range<Int>>()
    val spans by field<List<Range<Int>>>()
    val weights = field<Range<Double>>("span")
    val words = field<Range<String>>("span")
    val season = field<Range<Instant>>("span")
    val keys = field<Range<Uuid>>("span")
    val pairs = field<Range<List<Int>>>("span")
    val grid = field<List<List<Range<Int>>>>("spans")
    val owners = field<Range<RecordId>>("span")
}

@Serializable
private data class Site(
    val opened: Instant? = null,
    val code: Uuid? = null,
    val spot: Geometry.Point? = null,
    val doc: FileRef? = null,
    val span: Range<Int>? = null,
)

private suspend fun Query.theRecord(): Row = awaitSingleOrNull() ?: error("the statement answered with no record")

private fun onServer(block: suspend (Session) -> Unit) {
    runBlocking {
        val client = Surreal(Surreal.Config(url = integrationEndpoint()))
        val db = client.session()
        try {
            db.signin(Credentials.RootUser("root", "root"))
            db.use(Namespace("main"), Database("main"))
            db.query(surql("DEFINE TABLE OVERWRITE ${Sites.tableName} SCHEMALESS"))
            db.query(surql("DELETE ${Sites.tableName}"))

            block(db)
        } finally {
            client.close()
        }
    }
}

/** Write [value] with `set`, find it with `where` and with a template, and read it back as it was. */
private suspend inline fun <reified V> Session.roundTrip(
    field: Field<V>,
    value: V,
    kind: String,
) {
    query(surql("DELETE ${Sites.tableName}"))
    create(Sites["set"]).set { it[field] = value }.await()

    select(Sites).where { field eq value }.await().map { it[field] } shouldBe listOf(value)
    select(Sites)
        .where { raw { "$field = ${bind(value)} AND type::of($field) = ${bind(kind)}" } }
        .await()
        .map { it[field] } shouldBe listOf(value)
}

/** Write [value] with each verb that carries a JSON payload, and expect the kind [kind] in all three. */
private suspend inline fun <reified V> Session.travelInPayloads(
    field: Field<V>,
    value: V,
    kind: String,
) {
    query(surql("DELETE ${Sites.tableName}"))
    create(Sites["content"]).content { it[field] = value }.await()
    create(Sites["merge"]).await()
    merge(Sites["merge"]) { it[field] = value }.await()
    create(Sites["patch"]).await()
    patch(Sites["patch"]) { it.add(field, value) }.await()

    select(Sites)
        .where { raw { "type::of($field) = ${bind(kind)}" } }
        .await()
        .map { it[field] } shouldBe listOf(value, value, value)
}

/**
 * Each typed value against a live SurrealDB. The table is SCHEMALESS on
 * purpose: nothing there coerces text into the kind a field declares, so a
 * value stored as the wrong kind stays wrong and `type::of` says so.
 */
class TypedValueIntegrationTest :
    ShouldSpec(
        {
            defaultTestConfig = integrationTestConfig

            context("a datetime") {
                val moment = Instant.parse("2024-01-02T03:04:05.123456789Z")

                should("round-trip to the nanosecond through set, where, a template and a class") {
                    onServer { db ->
                        db.roundTrip(Sites.opened, moment, "datetime")

                        db.select(Sites["set"]).decodeAs<Site>().awaitSingleOrNull() shouldBe
                            Site(opened = moment)
                    }
                }

                should("keep a year outside four digits") {
                    onServer { db ->
                        db.roundTrip(Sites.opened, Instant.parse("+10000-01-01T00:00:00Z"), "datetime")
                    }
                }

                should("be stored as a datetime by content, merge and patch") {
                    onServer { db -> db.travelInPayloads(Sites.opened, moment, "datetime") }
                }

                should("be found in and appended to an array") {
                    onServer { db ->
                        db.create(Sites["set"]).set { it[visits] = listOf(moment) }.await()
                        db.update(Sites["set"]).set { it[visits] += Instant.DISTANT_PAST }.await()

                        db.select(Sites).where { visits contains moment }.theRecord()[Sites.visits] shouldBe
                            listOf(moment, Instant.DISTANT_PAST)
                    }
                }
            }

            context("a uuid") {
                val uuid = Uuid.parse("0196a3c2-1234-7abc-8def-0123456789ab")

                should("round-trip through set, where, a template and a class") {
                    onServer { db ->
                        db.roundTrip(Sites.code, uuid, "uuid")

                        db.select(Sites["set"]).decodeAs<Site>().awaitSingleOrNull() shouldBe
                            Site(code = uuid)
                    }
                }

                should("be stored as a uuid by content, merge and patch") {
                    onServer { db -> db.travelInPayloads(Sites.code, uuid, "uuid") }
                }

                should("be found in and appended to an array") {
                    onServer { db ->
                        db.create(Sites["set"]).set { it[codes] = listOf(uuid) }.await()
                        db.update(Sites["set"]).set { it[codes] += Uuid.NIL }.await()

                        db.select(Sites).where { codes contains Uuid.NIL }.theRecord()[Sites.codes] shouldBe
                            listOf(uuid, Uuid.NIL)
                    }
                }

                should("read the index on the field it is compared with") {
                    onServer { db ->
                        db.query(surql("DEFINE INDEX OVERWRITE tv_code ON ${Sites.tableName} FIELDS code"))
                        val lookup = db.select(Sites).where { code eq uuid }.compile()

                        db.query(lookup.appendLiteral(" EXPLAIN")).toString() shouldContain "IndexScan"
                    }
                }
            }

            context("a geometry") {
                val london = Geometry.Point(-0.118092, 51.509865)
                val square =
                    Geometry.Line(
                        listOf(-10.0 to 40.0, 10.0 to 40.0, 10.0 to 60.0, -10.0 to 60.0, -10.0 to 40.0)
                            .map { (longitude, latitude) -> Geometry.Point(longitude, latitude) },
                    )
                val everyKind =
                    mapOf(
                        "point" to london,
                        "line" to square,
                        "polygon" to Geometry.Polygon(listOf(square)),
                        "multipoint" to Geometry.MultiPoint(listOf(london, london)),
                        "multiline" to Geometry.MultiLine(listOf(square)),
                        "multipolygon" to Geometry.MultiPolygon(listOf(Geometry.Polygon(listOf(square)))),
                        "collection" to Geometry.Collection(listOf(london, Geometry.Collection(listOf(square)))),
                    )

                should("round-trip every kind through set, where and a template") {
                    onServer { db ->
                        everyKind.forEach { (kind, geometry) ->
                            db.roundTrip(Sites.shape, geometry, "geometry<$kind>")
                        }
                    }
                }

                should("be stored as a geometry by content, merge and patch") {
                    onServer { db ->
                        everyKind.forEach { (kind, geometry) ->
                            db.travelInPayloads(Sites.shape, geometry, "geometry<$kind>")
                        }
                    }
                }

                should("decode into a class as the kind it declares") {
                    onServer { db ->
                        db.create(Sites["set"]).set { it[spot] = london }.await()

                        db.select(Sites["set"]).decodeAs<Site>().awaitSingleOrNull() shouldBe Site(spot = london)
                    }
                }

                should("take part in the server's own geometry operators through raw") {
                    onServer { db ->
                        db.create(Sites["set"]).set { it[spot] = london }.await()
                        val area = Geometry.Polygon(listOf(square))

                        db
                            .select(Sites)
                            .where { raw { "${Sites.spot} INSIDE ${bind(area)}" } }
                            .theRecord()[Sites.spot] shouldBe london
                    }
                }

                should("come back closed when a ring was written open") {
                    onServer { db ->
                        val open = Geometry.Polygon(listOf(Geometry.Line(square.points.dropLast(1))))
                        db.create(Sites["set"]).set { it[shape] = open }.await()

                        db.select(Sites["set"]).theRecord()[Sites.shape] shouldBe Geometry.Polygon(listOf(square))
                    }
                }
            }

            context("a file") {
                val names =
                    listOf(
                        FileRef("docs", "readme.md"),
                        FileRef("docs", ""),
                        FileRef("docs", "/a/b c.md"),
                        FileRef("docs", "/both'\".md"),
                        FileRef("docs", "/back\\slash"),
                        FileRef("docs", "/tab\tnew\nline"),
                        FileRef("docs", "/émile \uD83D\uDE80"),
                        FileRef("docs", "/user:1"),
                        FileRef("a:b", "/x"),
                        FileRef("my bucket", "/x"),
                    )

                should("come back as it was sent, whatever its name holds") {
                    onServer { db ->
                        names.forEach { file ->
                            val answer = db.query(surqlTemplate { "RETURN { doc: ${bind(file)} }" }).single()

                            answer[Sites.doc] shouldBe file
                            answer.decode(Site.serializer()) shouldBe Site(doc = file)
                        }
                    }
                }

                should("round-trip through set, where and a template, once the server stores files") {
                    onServer { db ->
                        if (db.serverMajor() < 4) {
                            shouldThrow<SurrealRpcException> { db.roundTrip(Sites.doc, names.first(), "file") }
                                .message shouldContain "Experimental feature files is not enabled"
                        } else {
                            db.roundTrip(Sites.doc, names.first(), "file")
                            db.update(Sites["set"]).set { it[docs] = names }.await()
                            db.update(Sites["set"]).set { it[docs] += FileRef("docs", "last") }.await()

                            db.select(Sites["set"]).theRecord()[Sites.docs] shouldBe names + FileRef("docs", "last")
                        }
                    }
                }
            }

            context("a range") {
                should("round-trip with every combination of bounds") {
                    val ranges =
                        listOf(
                            Range(1, 5),
                            Range(-5, -1, includeEnd = true),
                            Range(1, 5, includeStart = false),
                            Range(1, 5, includeStart = false, includeEnd = true),
                            Range(1, null),
                            Range(1, null, includeStart = false),
                            Range(null, 5),
                            Range(null, 5, includeEnd = true),
                            Range(null, null),
                        )

                    onServer { db -> ranges.forEach { db.roundTrip(Sites.span, it, "range") } }
                }

                should("round-trip with bounds of each kind") {
                    val uuid = Uuid.parse("0196a3c2-1234-7abc-8def-0123456789ab")
                    val moment = Instant.parse("2024-01-02T03:04:05.123456789Z")

                    onServer { db ->
                        db.roundTrip(Sites.weights, Range(1.0, 2.5), "range")
                        db.roundTrip(Sites.words, Range("a..b", "it's \"z\"\\"), "range")
                        db.roundTrip(Sites.season, Range(moment, Instant.DISTANT_FUTURE), "range")
                        db.roundTrip(Sites.keys, Range(uuid, null), "range")
                        db.roundTrip(Sites.pairs, Range(listOf(1, 2), listOf(1, 9)), "range")
                    }
                }

                should("round-trip with records as bounds through set and where") {
                    onServer { db ->
                        val range = Range(RecordId("user", 1), RecordId("user", "a b)"), includeEnd = true)
                        db.create(Sites["set"]).set { it[owners] = range }.await()

                        db.select(Sites).where { owners eq range }.theRecord()[Sites.owners] shouldBe range
                    }
                }

                should("be held in an array and decode into a class") {
                    onServer { db ->
                        db
                            .create(Sites["set"])
                            .set {
                                it[span] = Range(1, 5)
                                it[spans] = listOf(Range(1, 2))
                            }.await()
                        db.update(Sites["set"]).set { it[spans] += Range(3, null) }.await()

                        val row = db.select(Sites["set"]).theRecord()
                        row[Sites.spans] shouldBe listOf(Range(1, 2), Range(3, null))
                        row.decode(Site.serializer()) shouldBe Site(span = Range(1, 5))

                        db.roundTrip(Sites.grid, listOf(listOf(Range(1, 2)), listOf(Range(3, null))), "array")
                    }
                }
            }
        },
    )
