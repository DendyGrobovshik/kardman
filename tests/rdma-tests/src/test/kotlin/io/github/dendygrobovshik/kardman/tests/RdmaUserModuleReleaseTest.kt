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

import io.github.dendygrobovshik.kardman.kernel.RdmaFloor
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

class RdmaUserModuleReleaseTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun `user module can statically release native functionality with a host floor`() {
        val versions = temporary.newFolder("versions")
        val annotation = temporary.newFile("RDMA.kt").apply {
            writeText("package io.github.dendygrobovshik.kardman\ninternal annotation class RDMA")
        }
        val source = temporary.newFile("Clock.kt")
        val output = temporary.newFolder("manifest")
        val manifest = File(output, "kernel_manifest_android.json")
        fun compile(clock: String) {
            source.writeText("""
                package sample.kernel.user.alice
                import io.github.dendygrobovshik.kardman.RDMA
                @RDMA fun original(): Int = 1
                $clock
            """.trimIndent())
            val diagnostics = ByteArrayOutputStream()
            val exit = PrintStream(diagnostics).use { stream ->
                K2JVMCompiler().exec(stream, "-no-stdlib", "-no-reflect", "-classpath", location(Unit::class.java),
                    "-Xplugin=${location(RdmaReleaseCli::class.java)}",
                    "-P", "plugin:rdma-kernel-compiler-plugin:moduleId=user_alice",
                    "-P", "plugin:rdma-kernel-compiler-plugin:jsonOutputDir=${output.path}",
                    "-d", File(temporary.root, "classes").path, annotation.path, source.path)
            }
            assertEquals(ExitCode.OK, exit, diagnostics.toString())
        }

        compile("")
        val first = File(temporary.root, "first")
        cli(0, "static-release", manifest.path, versions.path, first.path, "internal")
        cli(0, "commit-release", first.path, versions.path)

        compile("@RDMA fun nativeClock(): Long = java.lang.System.currentTimeMillis()")
        val analysis = Json.decodeFromString(RdmaAnalysis.serializer(), manifest.readText())
        assertFalse(analysis.declarations.single { it.fqn == "sample.kernel.user.alice.nativeClock" }.emulatable)
        for (command in listOf("dynamic-release", "hotfix-release")) {
            val rejected = File(temporary.root, command)
            val message = cli(1, command, manifest.path, versions.path, rejected.path, "internal")
            assertContains(message, "sample.kernel.user.alice.nativeClock")
            assertFalse(rejected.exists())
        }
        val nativeRelease = File(temporary.root, "native")
        cli(0, "static-release", manifest.path, versions.path, nativeRelease.path, "internal")
        cli(0, "commit-release", nativeRelease.path, versions.path)
        val floor = RdmaFloor.read("user_alice", versions)
        assertEquals(2, floor["sample.kernel.user.alice.nativeClock"])
        assertEquals(0, RdmaFloor.minHost(floor, setOf("sample.kernel.user.alice.original")))
    }

    private fun cli(expected: Int, vararg arguments: String): String {
        val libraries = listOf(RdmaReleaseCli::class.java, RdmaAnalysis::class.java, Json::class.java, KSerializer::class.java, Unit::class.java)
        val process = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path,
            "-cp", libraries.map(::location).distinct().joinToString(File.pathSeparator),
            RdmaReleaseCli::class.java.name, *arguments)
            .directory(temporary.root).redirectErrorStream(true).start()
        val message = process.inputStream.bufferedReader().use { it.readText() }
        assertEquals(expected, process.waitFor(), message)
        return message
    }

    private fun location(type: Class<*>): String = File(type.protectionDomain.codeSource.location.toURI()).absolutePath
}
