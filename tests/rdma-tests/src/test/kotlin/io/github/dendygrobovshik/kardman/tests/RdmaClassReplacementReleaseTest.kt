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
import io.github.dendygrobovshik.kardman.types.Changelog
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
import kotlin.test.assertTrue

class RdmaClassReplacementReleaseTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun `whole class replacement permits private layout and additive API but retains callable ABI`() {
        val versions = tmp.newFolder("versions")
        val annotation = tmp.newFile("RDMA.kt").apply {
            writeText("package io.github.dendygrobovshik.kardman\ninternal annotation class RDMA")
        }
        val source = tmp.newFile("Counter.kt")
        val output = File(tmp.root, "manifest")
        val manifest = File(output, "kernel_manifest_android.json")
        fun compileApi(
            members: String,
            internals: String = "internal var adjustment: Int = 3; internal fun advance(delta: Int): Int = initial + adjustment + delta",
        ) {
            source.writeText("""
                package shop
                import io.github.dendygrobovshik.kardman.RDMA
                @RDMA class Counter(val initial: Int) {
                    $internals
                    $members
                }
            """.trimIndent())
            val diagnostics = ByteArrayOutputStream()
            val exit = PrintStream(diagnostics).use {
                K2JVMCompiler().exec(it, "-no-stdlib", "-no-reflect", "-classpath", location(Unit::class.java),
                    "-Xplugin=${location(RdmaReleaseCli::class.java)}",
                    "-P", "plugin:rdma-kernel-compiler-plugin:moduleId=shop",
                    "-P", "plugin:rdma-kernel-compiler-plugin:jsonOutputDir=${output.path}",
                    "-d", File(tmp.root, "classes").path, annotation.path, source.path)
            }
            assertEquals(ExitCode.OK, exit, diagnostics.toString())
        }
        val before = "fun next(): Int = advance(1)"
        compileApi(before)
        val analysis = Json { ignoreUnknownKeys = true }.decodeFromString<RdmaAnalysis>(manifest.readText())
        val api = analysis.declarations.single { it.fqn == "shop.Counter" }.classPolyfill!!.api!!
        assertTrue(api.nativeReplacement)
        assertEquals(listOf("advance"), api.internalMethods.map { it.name })
        assertEquals(listOf("adjustment"), api.internalProperties.map { it.name })
        val first = File(tmp.root, "first")
        cli(0, "static-release", manifest.path, versions.path, first.path)
        cli(0, "commit-release", first.path, versions.path)
        val oldChangelog = File(versions, "changelog.json").readText()
        val oldSignatures = File(versions, "shop/rdma_signatures.json").readText()

        compileApi("""
            private var extra: Int = 9
            private fun result(): Int = advance(extra)
            val state: Int get() = extra
            fun next(): Int = result()
        """.trimIndent())
        val next = File(tmp.root, "next")
        cli(0, "dynamic-release", manifest.path, versions.path, next.path)
        val sources = next.walkTopDown().filter { it.extension == "kt" }.toList()
        val replacement = sources.joinToString("\n") { it.readText() }
        assertContains(replacement, "private var extra")
        assertContains(replacement, "private fun result")
        assertContains(replacement, "shop.Counter#new")
        assertContains(replacement, "__rdmaClassType")
        assertContains(replacement, "advance")
        assertEquals(oldChangelog, File(versions, "changelog.json").readText())
        assertEquals(oldSignatures, File(versions, "shop/rdma_signatures.json").readText())

        // Current source may be bridgeable even though an older native build was not.
        val history = Json.decodeFromString<Changelog>(oldChangelog)
        val withoutBridge = history.copy(entries = history.entries.map { entry ->
            entry.copy(changes = entry.changes.map { it.copy(nativeClassReplacement = false) })
        })
        val changelog = File(versions, "changelog.json")
        changelog.writeText(Json.encodeToString(Changelog.serializer(), withoutBridge))
        val rejectedOldHost = File(tmp.root, "rejected-old-host")
        assertContains(cli(1, "dynamic-release", manifest.path, versions.path, rejectedOldHost.path), "native class replacement bridge is absent on hosts 1")
        assertFalse(rejectedOldHost.exists())
        changelog.writeText(oldChangelog)

        compileApi("fun next(): Int = initial", internals = "internal var adjustment: Int = 3")
        val removedMethod = File(tmp.root, "removed-method")
        assertContains(cli(1, "dynamic-release", manifest.path, versions.path, removedMethod.path), "removed method advance")
        assertFalse(removedMethod.exists())

        compileApi(before, internals = "internal val adjustment: Int = 3; internal fun advance(delta: Int): Int = initial + adjustment + delta")
        val removedSetter = File(tmp.root, "removed-setter")
        assertContains(cli(1, "dynamic-release", manifest.path, versions.path, removedSetter.path), "removed setter for adjustment")
        assertFalse(removedSetter.exists())

        // Old native callers would still execute an inlined body or singleton code.
        for (unsupported in listOf("inline fun extra(): Int = 2", "companion object { val extra = 2 }", "@kotlin.jvm.JvmField val extra: Int = 2", "class Nested")) {
            compileApi(before + "; " + unsupported)
            val rejected = File(tmp.root, "rejected")
            assertContains(cli(1, "dynamic-release", manifest.path, versions.path, rejected.path), "no native replacement bridge")
            assertFalse(rejected.exists())
        }
    }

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
