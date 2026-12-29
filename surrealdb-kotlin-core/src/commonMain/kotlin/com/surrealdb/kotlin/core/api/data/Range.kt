package com.surrealdb.kotlin.core.api.data

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecoder

/**
 * A SurrealDB range value, `1..5`, over any type a field can hold.
 *
 * It holds its start and not its end unless told otherwise, as SurrealQL's `..`
 * does: `Range(1, 5)` is `1..5`, `Range(1, 5, includeEnd = true)` is `1..=5`
 * and `Range(1, 5, includeStart = false)` is `1>..5`. A `null` bound leaves that
 * side open.
 *
 * This is a value a record stores. To select the records between two ids, use
 * [RecordIdRange].
 *
 * JSON has no form for a range, so one is written with `set { }`, `where { }`
 * and `surqlTemplate`, and `content { }`, `merge { }` and `patch { }` refuse
 * it. A range whose bounds are ranges cannot be read back, because SurrealDB
 * 3.x answers with text that does not say where each one ends.
 */
@Serializable(with = RangeSerializer::class)
public data class Range<out T : Any>(
    public val start: T?,
    public val end: T?,
    public val includeStart: Boolean = true,
    public val includeEnd: Boolean = false,
)

internal class RangeSerializer<T : Any>(
    private val bound: KSerializer<T>,
) : KSerializer<Range<T>> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("com.surrealdb.kotlin.core.api.data.Range", PrimitiveKind.STRING)

    override fun serialize(
        encoder: Encoder,
        value: Range<T>,
    ): Unit = throw noJsonForm(value)

    override fun deserialize(decoder: Decoder): Range<T> {
        val json = (decoder as? JsonDecoder)?.json ?: Json
        val range = SurqlReader(decoder.decodeString(), "range").readRange()
        return Range(
            range.start?.let { json.decodeFromJsonElement(bound, it) },
            range.end?.let { json.decodeFromJsonElement(bound, it) },
            range.includeStart,
            range.includeEnd,
        )
    }
}
