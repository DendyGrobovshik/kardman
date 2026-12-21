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

class RdmaHostOnlyTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun `host-only callables stay host side while the instance remains accessible`() {
        val annotation = temporary.newFile("RDMA.kt").apply {
            writeText("""
                package io.github.dendygrobovshik.kardman
                internal annotation class RDMA
                @Target(AnnotationTarget.CONSTRUCTOR, AnnotationTarget.FUNCTION)
                internal annotation class HostOnly
            """.trimIndent())
        }
        val source = temporary.newFile("Api.kt").apply {
            writeText("""
                package sample
                import io.github.dendygrobovshik.kardman.HostOnly
                import io.github.dendygrobovshik.kardman.RDMA

                interface Logger {
                    fun log(message: String)
                }

                private object DefaultLogger : Logger {
                    override fun log(message: String) {}
                }

                @RDMA
                class LoggerBridge @HostOnly constructor(private val impl: Logger = DefaultLogger) : Logger by impl {
                    @HostOnly
                    fun configureOnHost(logger: Logger = DefaultLogger) {
                        logger.log("configured")
                    }

                    companion object {
                        val current = LoggerBridge()
                    }
                }

                @RDMA
                class PublicProbe(val value: Int) {
                    @HostOnly
                    fun readOnHost(): Int = value
                }

                @HostOnly
                fun createHostLogger(): LoggerBridge = LoggerBridge()

                @HostOnly
                @RDMA
                fun loggerImplementation(): Logger = DefaultLogger
            """.trimIndent())
        }
        val manifest = temporary.newFolder("manifest")
        val diagnostics = ByteArrayOutputStream()
        val exit = PrintStream(diagnostics).use { stream ->
            K2JVMCompiler().exec(stream, "-no-stdlib", "-no-reflect", "-classpath", location(Unit::class.java),
                "-Xplugin=${location(RdmaReleaseCli::class.java)}",
                "-P", "plugin:rdma-kernel-compiler-plugin:jsonOutputDir=${manifest.path}",
                "-d", File(temporary.root, "classes").path, annotation.path, source.path)
        }
        assertEquals(ExitCode.OK, exit, diagnostics.toString())

        val analysis = Json.decodeFromString<RdmaAnalysis>(File(manifest, "kernel_manifest_android.json").readText())
        val api = requireNotNull(analysis.bridgeApi)
        val classes = api.classes
        val logger = classes.single { it.className == "LoggerBridge" }
        assertTrue(logger.constructors.isEmpty())
        assertTrue(logger.methods.any { it.name == "log" })
        assertFalse(logger.methods.any { it.name == "configureOnHost" })
        assertTrue(api.functions.isEmpty())
        assertTrue(analysis.bridgeFunctions.isEmpty())
        for (fqn in listOf("sample.LoggerBridge.configureOnHost", "sample.createHostLogger", "sample.loggerImplementation")) {
            assertFalse(analysis.declarations.single { it.fqn == fqn }.isRdma)
        }
        assertTrue(requireNotNull(analysis.declarations.single { it.fqn == logger.qualifiedName }.signature).isEmpty())
        val publicProbe = classes.single { it.className == "PublicProbe" }
        assertEquals(listOf("value"), publicProbe.constructors.single().parameters.map { it.name })
        assertFalse(publicProbe.nativeReplacement)

        val loggerFactory = RdmaBridgeNames.factory("LoggerBridge")
        val publicFactory = RdmaBridgeNames.factory("PublicProbe")
        val loggerGetter = RdmaBridgeNames.staticMember("LoggerBridge", "current")
        val stubs = RdmaKernelStubGenerator(listOf(api), "test", "sample.plugin", "").generate()
            .values.joinToString("\n")
        assertFalse(stubs.contains(loggerFactory))
        assertContains(stubs, publicFactory)
        assertContains(stubs, loggerGetter)
        assertFalse(stubs.contains("configureOnHost"))
        assertFalse(stubs.contains("loggerImplementation"))

        fun checkBridge(files: Map<String, ByteArrayOutputStream>) {
            val bridge = files.getValue("RdmaBridge.cpp").toString("UTF-8")
            assertFalse(bridge.contains(loggerFactory))
            assertFalse(bridge.contains("""if (className == "sample.LoggerBridge")"""))
            assertContains(bridge, publicFactory)
            assertContains(bridge, loggerGetter)
            assertFalse(files.values.any { it.toString("UTF-8").contains("configureOnHost") })
        }

        val jni = mutableMapOf<String, ByteArrayOutputStream>()
        CppGenerator { name, _ -> ByteArrayOutputStream().also { jni[name] = it } }.generate(classes)
        checkBridge(jni)
        val capi = mutableMapOf<String, ByteArrayOutputStream>()
        CAbiCppGenerator("") { name, _ -> ByteArrayOutputStream().also { capi[name] = it } }
            .generate(classes, emptyList())
        checkBridge(capi)
    }

    private fun location(type: Class<*>): String = File(type.protectionDomain.codeSource.location.toURI()).absolutePath
}
