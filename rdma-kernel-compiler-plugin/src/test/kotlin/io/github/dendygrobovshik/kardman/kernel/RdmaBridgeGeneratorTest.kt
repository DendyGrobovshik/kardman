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
package io.github.dendygrobovshik.kardman.kernel

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RdmaBridgeGeneratorTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun `generates LoggerBridge from a Bridge interface`() {
        val source = """
            package sample
            import io.github.dendygrobovshik.kardman.Bridge

            @Bridge
            interface Logger {
                fun i(message: String)
                fun w(message: String)
                fun e(message: String, exceptionMessage: String?, stackTrace: String?)
            }
        """.trimIndent()
        val iface = RdmaBridgeGenerator.findInterfaces(source).single()
        assertEquals("sample", iface.packageName)
        assertEquals("Logger", iface.name)
        assertFalse(iface.hasCompanion)

        val generated = RdmaBridgeGenerator.generate(iface)
        assertTrue(generated.startsWith(RdmaBridgeGenerator.MARKER))
        assertContains(generated, "class LoggerBridge @HostOnly constructor(")
        assertContains(generated, "private val impl: Logger,")
        assertContains(generated, ") : Logger by impl {")
        assertContains(generated, "var current: LoggerBridge? = null")
        assertContains(generated, "fun takeOrNull(): LoggerBridge? = current")
        assertContains(generated, "fun isBridged(): Boolean = current != null")
        assertFalse(generated.contains("Logger.Companion.takeOrNull"))
        assertFalse(generated.contains("@HostOnly\n        fun takeOrNull"))
        assertFalse(generated.contains("@HostOnly\n        fun isBridged"))
    }

    @Test
    fun `does not generate Companion takeOrNull on the host interface`() {
        val source = """
            package sample

            @Bridge
            interface AnalyticsService {
                fun send(name: String, attributes: String)
                companion object
            }
        """.trimIndent()
        val generated = RdmaBridgeGenerator.generate(RdmaBridgeGenerator.findInterfaces(source).single())
        assertContains(generated, "fun takeOrNull(): AnalyticsServiceBridge? = current")
        assertContains(generated, "fun isBridged(): Boolean = current != null")
        assertFalse(generated.contains("AnalyticsService.Companion.takeOrNull"))
    }

    @Test
    fun `rejects Bridge on a class`() {
        val error = assertFailsWith<IllegalStateException> {
            RdmaBridgeGenerator.findInterfaces("@Bridge\nclass Logger")
        }
        assertContains(error.message ?: "", "interface")
    }

    @Test
    fun `writes and replaces generated bridge sources`() {
        val src = temporary.newFolder("src")
        File(src, "Logger.kt").writeText("""
            package sample
            @Bridge
            interface Logger {
                companion object
            }
        """.trimIndent())
        val out = temporary.newFolder("out")
        RdmaBridgeGenerator.writeAll(out, RdmaBridgeGenerator.findInterfaces(listOf(src)))
        val generated = File(out, "sample/LoggerBridge.kt")
        assertTrue(generated.isFile)
        assertContains(generated.readText(), "fun takeOrNull(): LoggerBridge? = current")
        assertContains(generated.readText(), "fun isBridged(): Boolean = current != null")
        assertFalse(generated.readText().contains("Logger.Companion.takeOrNull"))

        File(src, "Logger.kt").writeText("package sample\ninterface Logger")
        RdmaBridgeGenerator.writeAll(out, RdmaBridgeGenerator.findInterfaces(listOf(src)))
        assertFalse(generated.exists())
    }
}
