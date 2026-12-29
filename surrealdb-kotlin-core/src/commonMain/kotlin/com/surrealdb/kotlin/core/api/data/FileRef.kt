package com.surrealdb.kotlin.core.api.data

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * A pointer to a file in a SurrealDB bucket, which SurrealQL writes
 * `f"docs:/readme.md"`. It names the file and does not hold its content.
 *
 * SurrealDB keeps every key with a leading `/`, so [key] has one whether or not
 * it was given: `FileRef("docs", "readme.md")` and `FileRef("docs", "/readme.md")`
 * are the same file.
 *
 * JSON has no form for a file, so one is written with `set { }`, `where { }`
 * and `surqlTemplate`, and `content { }`, `merge { }` and `patch { }` refuse
 * it. SurrealDB 3.x stores files only when it was started with
 * `--allow-experimental=files`.
 */
@Serializable(with = FileRefSerializer::class)
public class FileRef(
    public val bucket: String,
    key: String,
) {
    public val key: String = if (key.startsWith("/")) key else "/$key"

    override fun equals(other: Any?): Boolean = other is FileRef && bucket == other.bucket && key == other.key

    override fun hashCode(): Int = 31 * bucket.hashCode() + key.hashCode()

    override fun toString(): String = "FileRef(bucket=$bucket, key=$key)"
}

internal object FileRefSerializer : KSerializer<FileRef> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("com.surrealdb.kotlin.core.api.data.FileRef", PrimitiveKind.STRING)

    override fun serialize(
        encoder: Encoder,
        value: FileRef,
    ): Unit = throw noJsonForm(value)

    override fun deserialize(decoder: Decoder): FileRef = SurqlReader(decoder.decodeString(), "file").readFile()
}

internal fun noJsonForm(value: Any) =
    SerializationException("$value has no JSON form, and SurrealDB would store it as text. Write it with set { }.")
