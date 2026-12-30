package com.surrealdb.kotlin.core.runtime

import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import java.io.File

class RandomIdTest :
    ShouldSpec(
        {
            context("the driver's own sources") {
                should(
                    "stay off kotlin.random, whose first use can deadlock with the one in Ktor's WebSocket handshake",
                ) {
                    val sources =
                        File(
                            "src",
                        ).walkTopDown().filter { it.extension == "kt" && "Main" in it.path }.toList()

                    sources.isNotEmpty() shouldBe true
                    sources.filter { "kotlin.random" in it.readText() }.map { it.name }.shouldBeEmpty()
                }
            }
        },
    )
