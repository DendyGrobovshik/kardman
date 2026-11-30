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
import io.github.dendygrobovshik.kardman.kernel.PolyfillSourceFile
import io.github.dendygrobovshik.kardman.kernel.RdmaPolyfillMaterializer
import io.github.dendygrobovshik.kardman.kernel.RdmaSourceSnapshot
import io.github.dendygrobovshik.kardman.types.ConstructorInfo
import io.github.dendygrobovshik.kardman.types.MethodInfo
import io.github.dendygrobovshik.kardman.types.ParameterInfo
import io.github.dendygrobovshik.kardman.types.PropertyInfo
import io.github.dendygrobovshik.kardman.types.RdmaAnalysis
import io.github.dendygrobovshik.kardman.types.RdmaBridgeNames
import io.github.dendygrobovshik.kardman.types.RdmaClassInfo
import io.github.dendygrobovshik.kardman.types.RdmaClassPolyfill
import io.github.dendygrobovshik.kardman.types.RdmaDeclaration
import io.github.dendygrobovshik.kardman.types.RdmaPolyfillCallable
import io.github.dendygrobovshik.kardman.types.RdmaSourceRange
import io.github.dendygrobovshik.kardman.types.RdmaSymbolKind
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.js.K2JSCompiler
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import kotlin.test.assertEquals

class RdmaPolyfillRuntimeTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun `installed F and restored R share the native ABI and see arriving functions`() {
        val dir = temp.root.canonicalFile
        val decls = listOf("a", "b").mapIndexed { i, pkg ->
            val price = ParameterInfo("price", "kotlin.Int", hasDefault = true, defaultValue = "3")
            val n = ParameterInfo("n", "kotlin.Int", hasDefault = true, defaultValue = "2")
            val api = RdmaClassInfo(
                pkg, "Person", "$pkg.Person", listOf(ConstructorInfo(listOf(price))),
                methods = listOf(MethodInfo("getPrice", "kotlin.Int", listOf(n))),
                properties = listOf(PropertyInfo("price", "kotlin.Int", true)),
            )
            val body = "class Person(var price: Int = 3) { fun getPrice(n: Int = 2) = price + n + ${100 * i} }"
            source(dir, "$pkg.People.kt", "package $pkg", body, api.qualifiedName, RdmaClassPolyfill(api))
        } + listOf(
            source(dir, "shop.kt", "package shop\nimport a.price as first", "fun total() = first() + b.price()", "shop.total"),
            source(dir, "price.kt", "package a", "fun price() = 10", "a.price"),
        )
        val external = listOf("a.price", "b.price", "shop.total").map { RdmaPolyfillCallable(it, resultType = "kotlin.Int") }
        val analysis = RdmaAnalysis("kernel", decls, bridgeFunctions = external)
        val entries = decls.map { it.fqn }.toSet()
        RdmaSourceSnapshot.write(analysis, dir)
        val snapshot = RdmaSourceSnapshot.read(analysis.moduleId, dir)
        val f = RdmaPolyfillMaterializer.materialize(analysis, PolyfillResult(entries, entries))
        val r = RdmaPolyfillMaterializer.materializeRemoved(
            RdmaAnalysis("kernel"), listOf("shop.total", "a.price"), snapshot, listOf("a.Person", "b.Person"),
        )
        val driver = File(dir, "verify.js").apply { writeText("""
            const assert = require('node:assert/strict');
            const fs = require('node:fs');
            const vm = require('node:vm');
            const a = {price: () => -100, createPerson: () => 'ordinary A'};
            const b = {price: () => 20, createPerson: () => 'ordinary B'};
            const ctx = {RDMA: {installSlot() {}}, ${RdmaBridgeNames.packageObject("a")}: a, ${RdmaBridgeNames.packageObject("b")}: b};
            vm.runInNewContext(fs.readFileSync(process.argv[2], 'utf8'), ctx);
            const total = ctx.${RdmaBridgeNames.packageObject("shop")}.total;
            assert.equal(total(), 30);
            a.price = () => 11;
            assert.equal(total(), 31);
            assert.equal(ctx.${RdmaBridgeNames.packageObject("a")}, a);
            assert.equal(ctx.${RdmaBridgeNames.packageObject("b")}, b);
            assert.equal(a.createPerson(), 'ordinary A');
            assert.equal(b.createPerson(), 'ordinary B');
            const first = a.${RdmaBridgeNames.factory("Person")}();
            const second = b.${RdmaBridgeNames.factory("Person")}(8);
            assert.equal(first.${RdmaBridgeNames.getter("price")}(), 3);
            first.${RdmaBridgeNames.setter("price")}(7);
            assert.equal(first.getPrice(), 9);
            assert.equal(second.getPrice(2), 110);
        """.trimIndent()) }
        for ((direction, sources) in mapOf("F" to f, "R" to r)) {
            val bundle = compile(File(dir, direction).apply { mkdir() }, sources)
            val process = ProcessBuilder("node", driver.path, bundle.path).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            assertEquals(0, process.waitFor(), "$direction: $output")
        }
    }

    @Test
    fun `a partial and a full revert restore the native members and clear the callable slots`() {
        val dir = temp.root.canonicalFile
        val price = source(dir, "price.kt", "package a", "fun price() = 30", "a.price")
        fun forward(folder: String, value: Int, includePrice: Boolean): File {
            val extra = source(dir, "extra.kt", "package b", "fun extra() = $value", "b.extra")
            val declarations = if (includePrice) listOf(price, extra) else listOf(extra)
            val names = declarations.map { it.fqn }.toSet()
            val analysis = RdmaAnalysis("shop", declarations, bridgeFunctions = names.map { RdmaPolyfillCallable(it, resultType = "kotlin.Int") })
            return compile(File(dir, folder).apply { mkdir() },
                RdmaPolyfillMaterializer.materialize(analysis, PolyfillResult(names, names)))
        }
        val first = forward("first", 20, true)
        val partial = forward("partial", 21, false)
        val reset = compile(File(dir, "native").apply { mkdir() }, RdmaPolyfillMaterializer.resetForward("shop"))
        val driver = File(dir, "revert.js").apply { writeText("""
            const assert = require('node:assert/strict');
            const vm = require('node:vm'), fs = require('node:fs');
            const native = () => 10, slots = new Map(), a = {price:native}, b = {};
            const ctx = vm.createContext({RDMA_a:a, RDMA_b:b, RDMA:{installSlot(k, fn) {
                if (fn === null) slots.delete(k); else slots.set(k, fn);
            }}});
            function load(arg) { vm.runInContext(fs.readFileSync(process.argv[arg], 'utf8'), ctx); }
            load(2);
            const f = a.price;
            assert.equal(f(), 30);
            assert.equal(slots.get('a.price'), f);
            load(2);
            assert.equal(a.price, f);
            load(3);
            assert.equal(a.price, native);
            assert.equal(slots.has('a.price'), false);
            assert.equal(b.extra(), 21);
            load(4);
            assert.equal(a.price, native);
            assert.equal(Object.hasOwn(b, 'extra'), false);
            assert.equal(slots.size, 0);
            load(2);
            const removed = () => 40;
            a.price = removed;
            load(4);
            assert.equal(a.price, removed);
            assert.equal(slots.size, 0);
        """.trimIndent()) }
        val process = ProcessBuilder("node", driver.path, first.path, partial.path, reset.path).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        assertEquals(0, process.waitFor(), output)
    }

    private fun source(dir: File, file: String, header: String, body: String, fqn: String, shape: RdmaClassPolyfill? = null): RdmaDeclaration {
        val text = "$header\n\n$body"
        val path = File(dir, file).apply { writeText(text) }
        val kind = if (shape == null) RdmaSymbolKind.TOP_LEVEL_FUNCTION else RdmaSymbolKind.CLASS
        return RdmaDeclaration(fqn, kind, "h", true, RdmaSourceRange(path.path, text.indexOf(body), text.length), classPolyfill = shape)
    }

    private fun compile(dir: File, sources: List<PolyfillSourceFile>): File {
        val paths = sources.map { File(dir, it.name).apply { writeText(it.content) }.path }
        val stdlib = requireNotNull(System.getProperty("rdma.test.jsStdlib"))
        fun compileStage(vararg args: String) {
            val diagnostics = ByteArrayOutputStream()
            val exit = PrintStream(diagnostics).use { K2JSCompiler().exec(it, "-libraries", stdlib, "-ir-output-name", "bundle", *args) }
            assertEquals(ExitCode.OK, exit, diagnostics.toString())
        }
        val klibs = File(dir, "klibs")
        val js = File(dir, "js")
        compileStage("-Xir-produce-klib-file", "-ir-output-dir", klibs.path, *paths.toTypedArray())
        compileStage("-Xir-produce-js", "-ir-output-dir", js.path, "-Xinclude=${File(klibs, "bundle.klib")}", "-main", "call", "-Xir-dce")
        return File(js, "bundle.js")
    }
}
