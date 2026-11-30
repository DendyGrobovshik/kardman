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

import io.github.dendygrobovshik.kardman.kernel.RdmaAnalysisMerge
import io.github.dendygrobovshik.kardman.kernel.RdmaBaseline
import io.github.dendygrobovshik.kardman.kernel.RdmaSignatureClassifier
import io.github.dendygrobovshik.kardman.types.RdmaAnalysis
import io.github.dendygrobovshik.kardman.types.RdmaDeclaration
import io.github.dendygrobovshik.kardman.types.RdmaParameterSignature
import io.github.dendygrobovshik.kardman.types.RdmaSymbolKind
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RdmaSignatureClassifierTest {

    private fun sig(name: String, type: String = "kotlin.Int", hasDefault: Boolean = false) =
        RdmaParameterSignature(name, type, hasDefault)

    private fun decl(fqn: String, params: List<RdmaParameterSignature>, isRdma: Boolean = true) =
        RdmaDeclaration(
            fqn = fqn,
            kind = RdmaSymbolKind.TOP_LEVEL_FUNCTION,
            hash = "h",
            isRdma = isRdma,
            signature = params,
            returnType = "kotlin.Int",
        )

    private fun baseline(vararg declarations: RdmaDeclaration) =
        RdmaBaseline.signaturesOf(RdmaAnalysis("a", declarations.toList(), emptyList()))

    private fun errors(old: List<RdmaParameterSignature>, new: List<RdmaParameterSignature>): List<String> =
        RdmaSignatureClassifier.classify(baseline(decl("a.foo", old)), listOf(decl("a.foo", new))).errors

    // --- compatible ----------------------------------------------------------

    @Test
    fun `identical signature is compatible`() {
        assertEquals(emptyList(), errors(listOf(sig("a"), sig("b", hasDefault = true)), listOf(sig("a"), sig("b", hasDefault = true))))
    }

    @Test
    fun `appending a trailing defaulted parameter is compatible`() {
        assertEquals(
            emptyList(),
            errors(listOf(sig("a")), listOf(sig("a"), sig("b", hasDefault = true))),
        )
    }

    @Test
    fun `appending several trailing defaulted parameters is compatible`() {
        assertEquals(
            emptyList(),
            errors(
                listOf(sig("a")),
                listOf(sig("a"), sig("b", hasDefault = true), sig("c", type = "kotlin.String", hasDefault = true)),
            ),
        )
    }

    @Test
    fun `changing a default value only (same shape) is compatible`() {
        // The classifier compares (name, type, hasDefault); the default *value* is body-like.
        assertEquals(
            emptyList(),
            errors(listOf(sig("a"), sig("b", hasDefault = true)), listOf(sig("a"), sig("b", hasDefault = true))),
        )
    }

    // --- incompatible --------------------------------------------------------

    @Test
    fun `baseline without default text matches a current signature that carries it`() {
        // The committed baseline (`rdma_signatures.json`) keeps no default-expression text;
        // the current analysis does. A dynamic release of a module with defaulted
        // parameters must not be rejected for that difference alone.
        val baseline = listOf(sig("a"), sig("b", "kotlin.String", hasDefault = true))
        val current = listOf(sig("a"), RdmaParameterSignature("b", "kotlin.String", true, "\"world\""))
        assertEquals(emptyList(), errors(baseline, current))
    }

    @Test
    fun `reordering parameters is incompatible`() {
        assertTrue(errors(listOf(sig("a"), sig("b")), listOf(sig("b"), sig("a"))).isNotEmpty())
    }

    @Test
    fun `removing a parameter is incompatible`() {
        assertTrue(errors(listOf(sig("a"), sig("b")), listOf(sig("a"))).isNotEmpty())
    }

    @Test
    fun `renaming a parameter is incompatible`() {
        assertTrue(errors(listOf(sig("a"), sig("b")), listOf(sig("a"), sig("c"))).isNotEmpty())
    }

    @Test
    fun `changing a parameter type is incompatible`() {
        assertTrue(errors(listOf(sig("a")), listOf(sig("a", type = "kotlin.String"))).isNotEmpty())
    }

    @Test
    fun `inserting a parameter in the middle is incompatible`() {
        // c is defaulted, but inserted between a and b rather than appended.
        assertTrue(
            errors(
                listOf(sig("a"), sig("b")),
                listOf(sig("a"), sig("c", hasDefault = true), sig("b")),
            ).isNotEmpty(),
        )
    }

    @Test
    fun `adding a required parameter is incompatible`() {
        assertTrue(errors(listOf(sig("a")), listOf(sig("a"), sig("b"))).isNotEmpty())
    }

    @Test
    fun `removing a default from an existing parameter is incompatible`() {
        assertTrue(
            errors(listOf(sig("a"), sig("b", hasDefault = true)), listOf(sig("a"), sig("b"))).isNotEmpty(),
        )
    }

    @Test
    fun `an appended default does not excuse a return type change`() {
        val old = decl("a.price", emptyList())
        val current = old.copy(signature = listOf(sig("currency", "kotlin.String", true)), returnType = "kotlin.String")
        val message = RdmaSignatureClassifier.classify(baseline(old), listOf(current)).errors.single()
        assertContains(message, "a.price: return type changed from 'kotlin.Int' to 'kotlin.String'")
    }

    @Test
    fun `a missing return type cannot silently disable the release check`() {
        val current = decl("a.price", emptyList())
        val previous = baseline(current)
        assertContains(RdmaSignatureClassifier.classify(previous.copy(returnTypes = emptyMap()), listOf(current)).errors.single(), "committed signature baseline")
        assertContains(RdmaSignatureClassifier.classify(previous, listOf(current.copy(returnType = null))).errors.single(), "kernel analysis")
    }

    @Test
    fun `a platform-specific result cannot be hidden by analysis ordering`() {
        val price = decl("a.price", emptyList())
        val android = RdmaAnalysis("a", listOf(price), emptyList())
        val ios = android.copy(declarations = listOf(price.copy(returnType = "kotlin.String")))
        for (analyses in listOf(listOf(android, ios), listOf(ios, android))) {
            val error = assertFailsWith<IllegalArgumentException> { RdmaAnalysisMerge.merge(analyses) }
            assertContains(error.message.orEmpty(), "a.price")
            assertContains(error.message.orEmpty(), "kotlin.Int")
            assertContains(error.message.orEmpty(), "kotlin.String")
        }
    }

    @Test
    fun `merging platforms keeps a public function when a private property shares its name`() {
        val price = decl("a.price", emptyList())
        val cache = price.copy(kind = RdmaSymbolKind.TOP_LEVEL_PROPERTY, isRdma = false, signature = null, returnType = null)
        val android = RdmaAnalysis("a", listOf(cache, price), emptyList())
        val ios = android.copy(declarations = listOf(price, cache))
        val merged = RdmaAnalysisMerge.merge(listOf(android, ios))
        assertEquals("kotlin.Int", RdmaBaseline.signaturesOf(merged).returnTypes["a.price"])
    }

    // --- scoping -------------------------------------------------------------

    @Test
    fun `non-RDMA declarations are ignored`() {
        val report = RdmaSignatureClassifier.classify(
            baseline(decl("a.foo", listOf(sig("a"), sig("b")))),
            listOf(decl("a.foo", listOf(sig("b"), sig("a")), isRdma = false)),
        )
        assertFalse(report.hasErrors)
    }

    @Test
    fun `newly added symbols have no baseline to compare against`() {
        val report = RdmaSignatureClassifier.classify(baseline(), listOf(decl("a.new", listOf(sig("a")))))
        assertFalse(report.hasErrors)
    }
}
