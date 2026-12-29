package com.surrealdb.kotlin.core.api.data

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive

private fun decoded(text: String): FileRef = Json.decodeFromJsonElement(FileRef.serializer(), JsonPrimitive(text))

class FileRefTest :
    ShouldSpec(
        {
            context("a key") {
                should("have a leading slash whether or not it was given one, as SurrealDB keeps it") {
                    FileRef("docs", "readme.md") shouldBe FileRef("docs", "/readme.md")
                    FileRef("docs", "readme.md").hashCode() shouldBe FileRef("docs", "/readme.md").hashCode()
                    FileRef("docs", "").key shouldBe "/"
                    FileRef("docs", "//double").key shouldBe "//double"
                }

                should("tell two files apart, and so should the bucket") {
                    FileRef("docs", "a") shouldNotBe FileRef("docs", "b")
                    FileRef("docs", "a") shouldNotBe FileRef("other", "a")
                }
            }

            context("the spelling SurrealDB 3.x answers with") {
                should("be read with every escaped character restored") {
                    mapOf(
                        """f"docs:/readme.md"""" to FileRef("docs", "/readme.md"),
                        """f"docs:/a/b\ c.md"""" to FileRef("docs", "/a/b c.md"),
                        """f"docs:/quote\".md"""" to FileRef("docs", "/quote\".md"),
                        """f"docs:/quote\'.md"""" to FileRef("docs", "/quote'.md"),
                        """f"docs:/a\:b.md"""" to FileRef("docs", "/a:b.md"),
                        """f"docs:/back\\slash"""" to FileRef("docs", "/back\\slash"),
                        """f"docs:/\émile.md"""" to FileRef("docs", "/émile.md"),
                        "f\"docs:/tab\\\there\"" to FileRef("docs", "/tab\there"),
                        """f"docs://double"""" to FileRef("docs", "//double"),
                        """f"docs:/"""" to FileRef("docs", "/"),
                        """f"my\ bucket:/x"""" to FileRef("my bucket", "/x"),
                        """f"a\:b:/x"""" to FileRef("a:b", "/x"),
                    ).forEach { (text, file) -> decoded(text) shouldBe file }
                }
            }

            context("the spelling SurrealDB 4.x answers with when a name needs quoting") {
                should("be read from the function call") {
                    mapOf(
                        """type::file('docs', '/a b.md')""" to FileRef("docs", "/a b.md"),
                        """type::file('docs', "/quote'.md")""" to FileRef("docs", "/quote'.md"),
                        """type::file('docs', "/both'\".md")""" to FileRef("docs", "/both'\".md"),
                        """type::file('docs', '/tab\there')""" to FileRef("docs", "/tab\there"),
                        """type::file('docs', '/new\nline')""" to FileRef("docs", "/new\nline"),
                        """type::file('a:b', '/x')""" to FileRef("a:b", "/x"),
                    ).forEach { (text, file) -> decoded(text) shouldBe file }
                }
            }

            context("text that is not a file") {
                should("be refused with the text in the message") {
                    listOf(
                        "",
                        "docs:/readme.md",
                        """f"docs:readme.md"""",
                        """f"docs"""",
                        """f"docs:/readme.md""",
                        """f"docs:/a" trailing""",
                        "type::file('docs')",
                        "type::file('docs', ",
                        "type::file(docs, '/a')",
                        "type::file('docs', '/a'",
                    ).forEach { text ->
                        shouldThrow<SerializationException> { decoded(text) }.message shouldContain "'$text'"
                    }
                }
            }

            context("a file in a JSON payload") {
                should("be refused, because SurrealDB would store its text") {
                    shouldThrow<SerializationException> {
                        Json.encodeToString(FileRef.serializer(), FileRef("docs", "a"))
                    }.message shouldContain "set { }"
                }
            }
        },
    )
