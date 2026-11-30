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

import io.github.dendygrobovshik.kardman.kernel.PolyfillResult
import io.github.dendygrobovshik.kardman.kernel.RdmaPolyfillMaterializer
import io.github.dendygrobovshik.kardman.types.ConstructorInfo
import io.github.dendygrobovshik.kardman.types.MethodInfo
import io.github.dendygrobovshik.kardman.types.ParameterInfo
import io.github.dendygrobovshik.kardman.types.PropertyInfo
import io.github.dendygrobovshik.kardman.types.RdmaAnalysis
import io.github.dendygrobovshik.kardman.types.RdmaBridgeNames
import io.github.dendygrobovshik.kardman.types.RdmaClassInfo
import io.github.dendygrobovshik.kardman.types.RdmaClassPolyfill
import io.github.dendygrobovshik.kardman.types.RdmaDeclaration
import io.github.dendygrobovshik.kardman.types.RdmaParameterSignature
import io.github.dendygrobovshik.kardman.types.RdmaPolyfillCallable
import io.github.dendygrobovshik.kardman.types.RdmaSourceRange
import io.github.dendygrobovshik.kardman.types.RdmaSymbolKind
import io.github.dendygrobovshik.kardman.types.RdmaSymbolSources
import io.github.dendygrobovshik.kardman.types.RdmaUse
import org.junit.Test
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RdmaPolyfillMaterializerTest {

    private val source = """
        |package com.example.kernel
        |
        |import io.github.dendygrobovshik.kardman.RDMA
        |
        |@RDMA
        |fun foo(x: Int): Int = boo(x) + goo(x)
        |
        |@RDMA
        |fun goo(x: Int): Int = x
        |
        |private fun boo(x: Int): Int = x + 1
    """.trimMargin()

    private fun rangeOf(file: File, snippet: String): RdmaSourceRange {
        val text = file.readText()
        val start = text.indexOf(snippet)
        require(start >= 0) { "snippet not found: $snippet" }
        return RdmaSourceRange(file.path, start, start + snippet.length)
    }

    private fun materialize(entries: Set<String>, nodes: Set<String>): String {
        val dir = File.createTempFile("rdma-polyfill", "").also { it.delete() }.apply { mkdirs() }
        val file = File(dir, "Kernel.kt")
        try {
            file.writeText(source)
            val decls = listOf(
                RdmaDeclaration("com.example.kernel.foo", RdmaSymbolKind.TOP_LEVEL_FUNCTION, "h", true, rangeOf(file, "@RDMA\nfun foo(x: Int): Int = boo(x) + goo(x)")),
                RdmaDeclaration("com.example.kernel.goo", RdmaSymbolKind.TOP_LEVEL_FUNCTION, "h", true, rangeOf(file, "@RDMA\nfun goo(x: Int): Int = x")),
                RdmaDeclaration("com.example.kernel.boo", RdmaSymbolKind.TOP_LEVEL_FUNCTION, "h", false, rangeOf(file, "private fun boo(x: Int): Int = x + 1")),
            )
            val analysis = RdmaAnalysis("m", decls,
                uses = listOf(RdmaUse("com.example.kernel.foo", "com.example.kernel.boo"), RdmaUse("com.example.kernel.foo", "com.example.kernel.goo")),
                bridgeFunctions = listOf(RdmaPolyfillCallable("com.example.kernel.goo", listOf(RdmaParameterSignature("x", "kotlin.Int")), "kotlin.Int")),
            )
            val files = RdmaPolyfillMaterializer.materialize(analysis, PolyfillResult(entries, nodes))
            return files.joinToString("\n// ---- file ----\n") { it.content }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `materializes entry and closure but not external boundary`() {
        val output = materialize(setOf("com.example.kernel.foo"), setOf("com.example.kernel.foo", "com.example.kernel.boo"))
        assertContains(output, "package com.example.kernel")
        assertFalse(output.contains("import io.github.dendygrobovshik.kardman.RDMA"), "annotation import must be dropped")
        assertContains(output, "fun foo(x: Int): Int")
        assertContains(output, "private fun boo(x: Int): Int = x + 1")
        assertFalse(output.contains("goo(x: Int): Int = x"), "external boundary must not be materialized with a body")
    }

    @Test
    fun `keeps Kotlin calls and looks up the current function on the package when called`() {
        val output = materialize(setOf("com.example.kernel.foo"), setOf("com.example.kernel.foo", "com.example.kernel.boo"))
        assertContains(output, "boo(x) + goo(x)")
        assertContains(output, "inline fun `goo`(`x`: dynamic): kotlin.Int")
        assertContains(output, "js(\"RDMA_com_example_kernel\")[\"goo\"](`x`)")
    }

    @Test
    fun `patches a member on the existing package and installs the FQN native slot`() {
        val output = materialize(setOf("com.example.kernel.foo"), setOf("com.example.kernel.foo", "com.example.kernel.boo"))
        assertContains(output, "if (global.RDMA_com_example_kernel == null)")
        assertContains(output, "global.RDMA_com_example_kernel[\"foo\"] = ::`foo`")
        assertContains(output, "installSlot(\"com.example.kernel.foo\", global.RDMA_com_example_kernel[\"foo\"])")
    }

    @Test
    fun `F and R keep the owner of aliases and fully qualified calls when short names collide`() {
        val dir = kotlin.io.path.createTempDirectory("rdma-two-packages").toFile()
        try {
            val source = File(dir, "Glue.kt")
            val body = "fun total() = first() + b.price()"
            source.writeText("package consumer\nimport a.price as first\n\n$body")
            val glue = RdmaDeclaration("consumer.total", RdmaSymbolKind.TOP_LEVEL_FUNCTION, "h", true, rangeOf(source, body))
            val functions = listOf("a.price", "b.price", "A.price").map { RdmaPolyfillCallable(it, resultType = "kotlin.Int") }
            val analysis = RdmaAnalysis("m", listOf(glue), bridgeFunctions = functions)
            val forward = RdmaPolyfillMaterializer.materialize(analysis, PolyfillResult(setOf(glue.fqn), setOf(glue.fqn)))
            val snapshot = RdmaSymbolSources("m", mapOf(glue.fqn to source.readText()), functions)
            val reverse = RdmaPolyfillMaterializer.materializeRemoved(RdmaAnalysis("m"), listOf(glue.fqn), snapshot)
            for (files in listOf(forward, reverse)) {
                val output = files.joinToString("\n") { it.content }
                assertContains(output, "import a.price as first")
                assertContains(output, body)
                assertContains(output, "js(\"RDMA_a\")[\"price\"]()")
                assertContains(output, "js(\"RDMA_b\")[\"price\"]()")
                assertContains(output, "js(\"RDMA_A\")[\"price\"]()")
                assertEquals(files.size, files.distinctBy { it.name.lowercase() }.size)
                assertContains(output, "global.RDMA_consumer[\"total\"] = ::`total`")
                assertEquals(1, files.count { "fun main()" in it.content })
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `returns empty for empty polyfill`() {
        val dir = File.createTempFile("rdma-polyfill", "").also { it.delete() }.apply { mkdirs() }
        try {
            val files = RdmaPolyfillMaterializer.materialize(RdmaAnalysis("m"), PolyfillResult(emptySet(), emptySet()))
            assertTrue(files.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `materializes a removed class with a create factory`() {
        val classSrc = """
            |@RDMA
            |class Person(val name: String, val age: Int) {
            |    fun greet(): String = "hi " + name
            |}
        """.trimMargin()
        val shape = RdmaClassPolyfill(api = RdmaClassInfo(
            "com.example.kernel", "Person", "com.example.kernel.Person",
            listOf(ConstructorInfo(listOf(ParameterInfo("name", "kotlin.String"), ParameterInfo("age", "kotlin.Int")))),
            methods = listOf(MethodInfo("greet", "kotlin.String", emptyList())),
            properties = listOf(PropertyInfo("age", "kotlin.Int", false)),
        ))
        val snapshot = RdmaSymbolSources("m", mapOf("com.example.kernel.Person" to classSrc),
            classPolyfills = mapOf("com.example.kernel.Person" to shape))
        val analysis = RdmaAnalysis(
            "m",
            listOf(RdmaDeclaration("com.example.kernel.Person", RdmaSymbolKind.CLASS, "h", true, null)),
        )
        val files = RdmaPolyfillMaterializer.materializeRemoved(analysis, emptyList(), snapshot, listOf("com.example.kernel.Person"))
        assertContains(files[0].content, "class Person")
        assertContains(files[0].content, "global.RDMA_com_example_kernel[\"${RdmaBridgeNames.factory("Person")}\"] = ::`Person`")
        assertContains(files[0].content, "proto[\"${RdmaBridgeNames.getter("age")}\"]")
        assertContains(files[0].content, "proto[\"greet\"]")
        assertFalse(files[0].content.contains("@RDMA"), "annotation must be stripped")
    }
}
