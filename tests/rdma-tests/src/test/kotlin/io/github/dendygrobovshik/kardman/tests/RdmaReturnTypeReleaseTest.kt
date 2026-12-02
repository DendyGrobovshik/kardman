/*
 * Copyright 2026 DendyGrobovshik
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.dendygrobovshik.kardman.tests

import io.github.dendygrobovshik.kardman.kernel.RdmaReleaseCli
import io.github.dendygrobovshik.kardman.types.RdmaAnalysis
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class RdmaReturnTypeReleaseTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun `a changed return type stops static dynamic and hotfix releases before publication`() {
        val versions = tmp.newFolder("versions")
        val firstPlan = File(tmp.root, "first")
        val nextPlan = File(tmp.root, "next")
        val rejectedPlan = File(tmp.root, "rejected")
        val annotation = tmp.newFile("RDMA.kt").apply {
            writeText("package io.github.dendygrobovshik.kardman\ninternal annotation class RDMA")
        }
        val source = tmp.newFile("Catalog.kt")

        fun compileApi(
            price: String,
            item: String,
            label: String,
            parameters: String = "",
            members: String = """fun label(): $label = "OK"; var stock: Int = 1; companion object { val count = 2 }""",
        ): File {
            source.writeText("""
                package shop
                import io.github.dendygrobovshik.kardman.RDMA
                @RDMA fun price($parameters) = $price
                @RDMA fun items(): List<$item> = emptyList()
                @RDMA class Catalog { $members }
            """.trimIndent())
            val output = File(tmp.root, "manifest")
            val diagnostics = ByteArrayOutputStream()
            val exit = PrintStream(diagnostics).use { stream ->
                K2JVMCompiler().exec(stream, "-no-stdlib", "-no-reflect", "-classpath", location(Unit::class.java),
                    "-Xplugin=${location(RdmaReleaseCli::class.java)}",
                    "-P", "plugin:rdma-kernel-compiler-plugin:moduleId=shop",
                    "-P", "plugin:rdma-kernel-compiler-plugin:jsonOutputDir=${output.path}",
                    "-d", File(tmp.root, "classes").path, annotation.path, source.path)
            }
            assertEquals(ExitCode.OK, exit, diagnostics.toString())
            return File(output, "kernel_manifest_android.json")
        }

        val manifest = compileApi("42", "Int?", "String?")
        cli(0, "static-release", manifest.path, versions.path, firstPlan.path)
        cli(0, "commit-release", firstPlan.path, versions.path)
        val changelog = File(versions, "changelog.json")
        val baseline = File(versions, "shop/rdma_signatures.json")
        val previousChangelog = changelog.readText()
        val previousSignatures = baseline.readText()

        compileApi("43", "Int?", "String?", parameters = "currency: String = \"RUB\"")
        for (command in listOf("static-release", "dynamic-release", "hotfix-release")) {
            val message = cli(0, command, manifest.path, versions.path, nextPlan.path, "--dry-run")
            assertContains(message, "Dry run: no problems")
        }
        cli(0, "hotfix-release", manifest.path, versions.path, nextPlan.path)

        compileApi("\"text\"", "Int", "String")
        for (command in listOf("static-release", "dynamic-release", "hotfix-release")) {
            val message = cli(1, command, manifest.path, versions.path, rejectedPlan.path)
            assertContains(message, "shop.price: return type changed from 'kotlin.Int' to 'kotlin.String'")
            assertContains(message, "shop.items: return type changed from 'kotlin.collections.List<kotlin.Int?>' to 'kotlin.collections.List<kotlin.Int>'")
            assertContains(message, "shop.Catalog.label: return type changed from 'kotlin.String?' to 'kotlin.String'")
            assertFalse(rejectedPlan.exists())
            assertEquals(previousChangelog, changelog.readText())
            assertEquals(previousSignatures, baseline.readText())
        }

        val commit = cli(1, "commit-release", nextPlan.path, versions.path)
        assertContains(commit, "Kernel analysis changed after release preparation")
        assertEquals(previousChangelog, changelog.readText())
        assertEquals(previousSignatures, baseline.readText())

        for (stock in listOf("String = \"changed\"", "Int? = null")) {
            compileApi("42", "Int?", "String?", members = """fun label(): String? = "OK"; var stock: $stock; companion object { val count = 2 }""")
            for (command in listOf("static-release", "dynamic-release", "hotfix-release")) {
                val message = cli(1, command, manifest.path, versions.path, rejectedPlan.path)
                assertContains(message, "shop.Catalog.stock: return type changed")
                assertFalse(rejectedPlan.exists())
                assertEquals(previousChangelog, changelog.readText())
                assertEquals(previousSignatures, baseline.readText())
            }
        }

        compileApi("42", "Int?", "String?", members = "val stock: Int = 1")
        val removal = cli(1, "static-release", manifest.path, versions.path, rejectedPlan.path)
        assertContains(removal, "shop.Catalog: removed method label")
        assertContains(removal, "shop.Catalog: removed setter for stock")
        assertContains(removal, "shop.Catalog: removed companion getter for count")
        assertFalse(rejectedPlan.exists())
    }

    // The release CLI terminates the process on rejection.
    private fun cli(expected: Int, vararg args: String): String {
        val libraries = listOf(RdmaReleaseCli::class.java, RdmaAnalysis::class.java, Json::class.java, KSerializer::class.java, Unit::class.java)
        val process = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path,
            "-cp", libraries.map(::location).distinct().joinToString(File.pathSeparator),
            RdmaReleaseCli::class.java.name, *args).directory(tmp.root).redirectErrorStream(true).start()
        val message = process.inputStream.bufferedReader().use { it.readText() }
        assertEquals(expected, process.waitFor(), message)
        return message
    }

    private fun location(type: Class<*>): String = File(type.protectionDomain.codeSource.location.toURI()).absolutePath
}
