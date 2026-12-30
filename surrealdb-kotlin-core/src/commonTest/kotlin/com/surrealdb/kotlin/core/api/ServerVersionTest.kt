package com.surrealdb.kotlin.core.api

import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

class ServerVersionTest :
    ShouldSpec(
        {
            context("ServerVersion.parse") {
                mapOf(
                    "surrealdb-2.7.0" to ServerVersion(2, 7, 0),
                    "surrealdb-3.2.4+20260803.93ab219" to ServerVersion(3, 2, 4),
                    "surrealdb-3.3.0-beta.1+20260814.dd888af" to ServerVersion(3, 3, 0),
                    "surrealdb-3.4.0-nightly+20260817.d8f40e8" to ServerVersion(3, 4, 0),
                    "surrealdb-4.0.0-beta.1" to ServerVersion(4, 0, 0),
                    "surrealdb-4.1.5" to ServerVersion(4, 1, 5),
                    "surrealdb-10.0.12" to ServerVersion(10, 0, 12),
                    "4.1" to ServerVersion(4, 1, 0),
                ).forEach { (text, version) ->
                    should("read $text as $version, the release it is or leads to") {
                        ServerVersion.parse(text) shouldBe version
                    }
                }

                listOf("", "surrealdb-dev", "SurrealDB", "99999999999.0.0").forEach { text ->
                    should("find no version in '$text'") {
                        ServerVersion.parse(text).shouldBeNull()
                    }
                }
            }

            context("comparing versions") {
                should("compare numbers, not text, so 3.10.0 is after 3.9.0") {
                    (ServerVersion(3, 10, 0) > ServerVersion(3, 9, 0)) shouldBe true
                    (ServerVersion(4, 0, 0) > ServerVersion(3, 99, 99)) shouldBe true
                    (ServerVersion(3, 2, 10) > ServerVersion(3, 2, 9)) shouldBe true
                }
            }
        },
    )
