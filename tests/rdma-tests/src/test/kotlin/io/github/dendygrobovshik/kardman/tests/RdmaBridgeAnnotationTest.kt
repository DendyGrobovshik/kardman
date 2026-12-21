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

import io.github.dendygrobovshik.kardman.kernel.CAbiCppGenerator
import io.github.dendygrobovshik.kardman.kernel.CppGenerator
import io.github.dendygrobovshik.kardman.kernel.RdmaBridgeGenerator
import io.github.dendygrobovshik.kardman.kernel.RdmaReleaseCli
import io.github.dendygrobovshik.kardman.types.RdmaAnalysis
import io.github.dendygrobovshik.kardman.types.RdmaBridgeNames
import io.github.dendygrobovshik.kardman.types.codegen.RdmaKernelStubGenerator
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

class RdmaBridgeAnnotationTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun `generated Bridge class is the live API and takeOrNull is callable from plugins`() {
        val annotations = temporary.newFile("Annotations.kt").apply {
            writeText("""
                package io.github.dendygrobovshik.kardman
                internal annotation class RDMA
                internal annotation class Bridge
                @Target(AnnotationTarget.CONSTRUCTOR, AnnotationTarget.FUNCTION)
                internal annotation class HostOnly
            """.trimIndent())
        }
        val logger = temporary.newFile("Logger.kt").apply {
            writeText("""
                package sample
                import io.github.dendygrobovshik.kardman.Bridge

                @Bridge
                interface Logger {
                    fun i(message: String)
                    fun w(message: String)
                    fun e(message: String, exceptionMessage: String?, stackTrace: String?)
                }
            """.trimIndent())
        }
        val generated = temporary.newFile("LoggerBridge.kt").apply {
            writeText(RdmaBridgeGenerator.generate(RdmaBridgeGenerator.findInterfaces(logger).single()))
        }
        val manifest = temporary.newFolder("manifest")
        val diagnostics = ByteArrayOutputStream()
        val exit = PrintStream(diagnostics).use { stream ->
            K2JVMCompiler().exec(
                stream, "-no-stdlib", "-no-reflect", "-classpath", location(Unit::class.java),
                "-Xplugin=${location(RdmaReleaseCli::class.java)}",
                "-P", "plugin:rdma-kernel-compiler-plugin:jsonOutputDir=${manifest.path}",
                "-d", File(temporary.root, "classes").path,
                annotations.path, logger.path, generated.path,
            )
        }
        assertEquals(ExitCode.OK, exit, diagnostics.toString())

        val analysis = Json.decodeFromString<RdmaAnalysis>(File(manifest, "kernel_manifest_android.json").readText())
        val api = requireNotNull(analysis.bridgeApi)
        val loggerBridge = api.classes.single { it.className == "LoggerBridge" }
        assertTrue(loggerBridge.constructors.isEmpty())
        assertTrue(loggerBridge.methods.map { it.name }.containsAll(listOf("i", "w", "e")))
        assertEquals(listOf("current"), loggerBridge.statics.map { it.name })
        assertEquals(listOf("takeOrNull", "isBridged"), loggerBridge.staticMethods.map { it.name })
        val takeOrNull = loggerBridge.staticMethods.single { it.name == "takeOrNull" }
        assertTrue(takeOrNull.nullableReturn)
        assertEquals("sample.LoggerBridge", takeOrNull.returnType)
        val isBridged = loggerBridge.staticMethods.single { it.name == "isBridged" }
        assertFalse(isBridged.nullableReturn)
        assertEquals("kotlin.Boolean", isBridged.returnType)
        assertFalse(loggerBridge.methods.any { it.name == "takeOrNull" || it.name == "isBridged" })
        assertTrue(api.functions.none { it.name == "takeOrNull" || it.name == "isBridged" })

        val stubs = RdmaKernelStubGenerator(listOf(api), "test", "sample.plugin", "").generate()
            .values.joinToString("\n")
        assertContains(stubs, RdmaBridgeNames.staticMember("LoggerBridge", "current"))
        assertContains(stubs, "inline fun takeOrNull(): sample.LoggerBridge?")
        assertContains(stubs, RdmaBridgeNames.staticMember("LoggerBridge", "takeOrNull"))
        assertContains(stubs, "inline fun isBridged(): kotlin.Boolean")
        assertContains(stubs, RdmaBridgeNames.staticMember("LoggerBridge", "isBridged"))
        assertFalse(stubs.contains(RdmaBridgeNames.factory("LoggerBridge")))

        fun checkBridge(files: Map<String, ByteArrayOutputStream>) {
            val bridge = files.getValue("RdmaBridge.cpp").toString("UTF-8")
            assertContains(bridge, RdmaBridgeNames.staticMember("LoggerBridge", "current"))
            assertContains(bridge, RdmaBridgeNames.staticMember("LoggerBridge", "takeOrNull"))
            assertContains(bridge, RdmaBridgeNames.staticMember("LoggerBridge", "isBridged"))
            assertFalse(bridge.contains(RdmaBridgeNames.factory("LoggerBridge")))
        }
        val jni = mutableMapOf<String, ByteArrayOutputStream>()
        CppGenerator { name, _ -> ByteArrayOutputStream().also { jni[name] = it } }.generate(api.classes)
        checkBridge(jni)
        val capi = mutableMapOf<String, ByteArrayOutputStream>()
        CAbiCppGenerator("") { name, _ -> ByteArrayOutputStream().also { capi[name] = it } }
            .generate(api.classes, emptyList())
        checkBridge(capi)
    }

    private fun location(type: Class<*>): String = File(type.protectionDomain.codeSource.location.toURI()).absolutePath
}
