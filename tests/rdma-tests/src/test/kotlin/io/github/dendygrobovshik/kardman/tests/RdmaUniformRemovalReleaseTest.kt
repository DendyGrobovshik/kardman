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

import io.github.dendygrobovshik.kardman.kernel.RdmaPolyfillIndex
import io.github.dendygrobovshik.kardman.kernel.RdmaReleaseCli
import io.github.dendygrobovshik.kardman.types.PolyfillIndex
import io.github.dendygrobovshik.kardman.types.PolyfillRef
import io.github.dendygrobovshik.kardman.types.RdmaAnalysis
import io.github.dendygrobovshik.kardman.types.RdmaBridgeNames
import io.github.dendygrobovshik.kardman.types.ReleasePlan
import io.github.dendygrobovshik.kardman.types.RdmaSymbolSources
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.js.K2JSCompiler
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

class RdmaUniformRemovalReleaseTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun `every module restores deprecated and undeprecated API including its private closure`() {
        for (module in listOf("internal", "user_alice")) for (deprecated in listOf(false, true)) {
            val fixture = Fixture(temp.newFolder("$module-$deprecated"), module)
            fixture.compile(fixture.original(deprecated))
            fixture.publishBaseline()
            val before = fixture.changelog.readText()
            fixture.compile("@RDMA fun current(): Int = 7\n" + fixture.native)
            val planDir = File(fixture.dir, "removal")
            fixture.cli(0, "static-release", fixture.manifest.path, fixture.versions.path, planDir.path, "internal")
            val plan = Json.decodeFromString<ReleasePlan>(File(planDir, "plan.json").readText())
            assertEquals(listOf("shop.LegacyCounter", "shop.legacy"), plan.rSymbols)
            assertEquals(listOf("shop.current"), plan.rDependencies)
            assertEquals(before, fixture.changelog.readText())
            val sources = File(plan.rDir!!).listFiles()!!.filter { it.extension == "kt" }
            assertContains(sources.joinToString("\n") { it.readText() }, "fun hidden")
            val js = compileJs(File(fixture.dir, "js"), sources)
            val driver = File(fixture.dir, "verify.js").apply { writeText("""
                const vm = require('node:vm'), fs = require('node:fs'), assert = require('node:assert/strict');
                const ctx = {RDMA:{installSlot(){}}, RDMA_shop:{current:()=>7}};
                vm.runInNewContext(fs.readFileSync(process.argv[2], 'utf8'), ctx);
                assert.equal(ctx.RDMA_shop.legacy(), 42);
                assert.equal(ctx.RDMA_shop.legacy(5), 45);
                ctx.RDMA_shop.current = () => 8;
                assert.equal(ctx.RDMA_shop.legacy(), 43);
                assert.equal(ctx.RDMA_shop.hidden, undefined);
                const counter = ctx.RDMA_shop.${RdmaBridgeNames.factory("LegacyCounter")}(4);
                assert.equal(counter.next(), 5);
                assert.equal(counter.next(), 6);
            """.trimIndent()) }
            val process = ProcessBuilder("node", driver.path, js.path).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            assertEquals(0, process.waitFor(), output)

            // A native-only private dependency makes its caller non-restorable too.
            fixture.compile("@RDMA fun current(): Int = 7")
            for (command in listOf("static-release", "dynamic-release", "hotfix-release")) {
                val rejected = File(fixture.dir, "rejected-$command")
                val message = fixture.cli(1, command, fixture.manifest.path, fixture.versions.path, rejected.path)
                assertContains(message, "shop.nativeOld cannot be restored by R")
                assertContains(message, "shop.hiddenNative cannot execute in Hermes")
                assertFalse(rejected.exists())
                assertEquals(before, fixture.changelog.readText())
            }
        }
    }

    @Test
    fun `deprecation permits native-only removal and missing proof never silently drops R`() {
        for (module in listOf("internal", "user_alice")) {
            val fixture = Fixture(temp.newFolder(module), module)
            fixture.compile(fixture.native.replace("@RDMA fun nativeOld", "@Deprecated(\"migrate\") @RDMA fun nativeOld") + "\n@RDMA fun current(): Int = 7")
            fixture.publishBaseline()
            fixture.compile("@RDMA fun current(): Int = 7")
            val planDir = File(fixture.dir, "native-removed")
            fixture.cli(0, "static-release", fixture.manifest.path, fixture.versions.path, planDir.path)
            val plan = Json.decodeFromString<ReleasePlan>(File(planDir, "plan.json").readText())
            assertEquals(emptyList(), plan.rSymbols)

            RdmaPolyfillIndex.write(fixture.versions, PolyfillIndex(r = mapOf("another_module" to mapOf("" to listOf(
                PolyfillRef("retained", 1, listOf("older.api"), dependencies = listOf("shop.nativeOld")),
            )))))
            val dependencyRejected = File(fixture.dir, "retained-dependency")
            assertContains(fixture.cli(1, "static-release", fixture.manifest.path, fixture.versions.path, dependencyRejected.path), "required by retained R retained")
            assertFalse(dependencyRejected.exists())
            RdmaPolyfillIndex.write(fixture.versions, PolyfillIndex())

            val snapshotFile = File(fixture.versions, "$module/rdma_sources.json")
            val snapshot = Json.decodeFromString<RdmaSymbolSources>(snapshotFile.readText())
            snapshotFile.writeText(Json.encodeToString(RdmaSymbolSources.serializer(), snapshot.copy(analysis = null)))
            val rejected = File(fixture.dir, "missing-proof")
            assertContains(fixture.cli(1, "static-release", fixture.manifest.path, fixture.versions.path, rejected.path), "saved release analysis")
            assertFalse(rejected.exists())
        }
    }

    @Test
    fun `saved and newly supplied manual implementations retain their own private closure`() {
        val manual = """
            private fun answer(): Int = 42
            @Polyfill(`for` = "shop.nativeOld")
            private fun nativeOld_polyfill(): Int = answer()
        """.trimIndent()
        for (saved in listOf(false, true)) {
            val fixture = Fixture(temp.newFolder("manual-$saved"), "internal")
            val native = "@RDMA fun nativeOld(): Int = java.lang.System.currentTimeMillis().toInt()"
            val current = "@RDMA fun current(): Int = 7\n"
            fixture.compile(current + native + if (saved) "\n$manual\n@RDMA fun legacy(): Int = nativeOld_polyfill()" else "")
            fixture.publishBaseline()
            fixture.compile(current + if (saved) "" else manual)
            val planDir = File(fixture.dir, "removed")
            fixture.cli(0, "static-release", fixture.manifest.path, fixture.versions.path, planDir.path)
            val plan = Json.decodeFromString<ReleasePlan>(File(planDir, "plan.json").readText())
            assertEquals(if (saved) listOf("shop.legacy", "shop.nativeOld") else listOf("shop.nativeOld"), plan.rSymbols)
            val js = compileJs(File(fixture.dir, "manual-js"), File(plan.rDir!!).listFiles()!!.filter { it.extension == "kt" })
            val driver = File(fixture.dir, "verify.js").apply { writeText("""
                const vm=require('node:vm'),fs=require('node:fs'),assert=require('node:assert/strict');
                const ctx={RDMA:{}};
                vm.runInNewContext(fs.readFileSync(process.argv[2],'utf8'),ctx);
                assert.equal(ctx.RDMA_shop.nativeOld(),42);
                ${if (saved) "assert.equal(ctx.RDMA_shop.legacy(),42);" else ""}
            """.trimIndent()) }
            val process = ProcessBuilder("node", driver.path, js.path).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            assertEquals(0, process.waitFor(), output)

            fixture.compile(current + manual.replace("= answer()", "= java.lang.System.currentTimeMillis().toInt()"))
            val rejected = File(fixture.dir, "bad-manual")
            assertContains(fixture.cli(1, "static-release", fixture.manifest.path, fixture.versions.path, rejected.path), "cannot execute in Hermes")
            assertFalse(rejected.exists())
        }
    }

    private inner class Fixture(val dir: File, val module: String) {
        val versions = File(dir, "versions")
        val changelog = File(versions, "changelog.json")
        val manifest = File(dir, "manifest/kernel_manifest_android.json")
        val native = """
            private fun hiddenNative(): Long = java.lang.System.currentTimeMillis()
            @RDMA fun nativeOld(): Long = hiddenNative()
        """.trimIndent()
        fun original(deprecated: Boolean) = """
            private fun hidden(): Int = current() + 33
            ${if (deprecated) "@Deprecated(\"use current\")" else ""}
            @RDMA fun legacy(value: Int = 2): Int = hidden() + value
            ${if (deprecated) "@Deprecated(\"use current\")" else ""}
            @RDMA class LegacyCounter(seed: Int) {
                private var value: Int = seed
                fun next(): Int = ++value
            }
            @RDMA fun current(): Int = 7
            $native
        """.trimIndent()
        fun compile(body: String) {
            val annotation = File(dir, "RDMA.kt").apply {
                writeText("package io.github.dendygrobovshik.kardman\ninternal annotation class RDMA\ninternal annotation class Polyfill(val `for`: String)")
            }
            val source = File(dir, "Api.kt").apply {
                writeText("package shop\nimport io.github.dendygrobovshik.kardman.RDMA\nimport io.github.dendygrobovshik.kardman.Polyfill\n$body")
            }
            val diagnostics = ByteArrayOutputStream()
            val exit = PrintStream(diagnostics).use {
                K2JVMCompiler().exec(it, "-no-stdlib", "-no-reflect", "-classpath", location(Unit::class.java),
                    "-Xplugin=${location(RdmaReleaseCli::class.java)}",
                    "-P", "plugin:rdma-kernel-compiler-plugin:moduleId=$module",
                    "-P", "plugin:rdma-kernel-compiler-plugin:jsonOutputDir=${manifest.parent}",
                    "-d", File(dir, "classes").path, annotation.path, source.path)
            }
            assertEquals(ExitCode.OK, exit, diagnostics.toString())
        }
        fun publishBaseline() {
            val plan = File(dir, "first")
            cli(0, "static-release", manifest.path, versions.path, plan.path, "internal")
            cli(0, "commit-release", plan.path, versions.path)
        }
        fun cli(expected: Int, vararg args: String): String {
            val libraries = listOf(RdmaReleaseCli::class.java, RdmaAnalysis::class.java, Json::class.java, KSerializer::class.java, Unit::class.java)
            val process = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path,
                "-cp", libraries.map(::location).distinct().joinToString(File.pathSeparator),
                RdmaReleaseCli::class.java.name, *args).directory(dir).redirectErrorStream(true).start()
            val message = process.inputStream.bufferedReader().use { it.readText() }
            assertEquals(expected, process.waitFor(), message)
            return message
        }
    }

    private fun compileJs(dir: File, sources: List<File>): File {
        dir.mkdirs()
        val stdlib = requireNotNull(System.getProperty("rdma.test.jsStdlib"))
        fun stage(vararg args: String) {
            val diagnostics = ByteArrayOutputStream()
            val result = PrintStream(diagnostics).use {
                K2JSCompiler().exec(it, "-libraries", stdlib, "-ir-output-name", "bundle", *args)
            }
            assertEquals(ExitCode.OK, result, diagnostics.toString())
        }
        val klib = File(dir.canonicalFile, "klib")
        val js = File(dir.canonicalFile, "js")
        stage("-Xir-produce-klib-file", "-ir-output-dir", klib.path, *sources.map { it.path }.toTypedArray())
        stage("-Xir-produce-js", "-ir-output-dir", js.path, "-Xinclude=${File(klib, "bundle.klib")}", "-main", "call", "-Xir-dce")
        return File(js, "bundle.js")
    }

    private fun location(type: Class<*>): String = File(type.protectionDomain.codeSource.location.toURI()).absolutePath
}
