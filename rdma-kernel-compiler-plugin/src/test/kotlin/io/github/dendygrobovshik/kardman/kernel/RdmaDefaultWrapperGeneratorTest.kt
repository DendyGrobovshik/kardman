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

import io.github.dendygrobovshik.kardman.types.ConstructorInfo
import io.github.dendygrobovshik.kardman.types.MethodInfo
import io.github.dendygrobovshik.kardman.types.ParameterInfo
import io.github.dendygrobovshik.kardman.types.RdmaClassInfo
import io.github.dendygrobovshik.kardman.types.RdmaFunctionInfo
import io.github.dendygrobovshik.kardman.types.RdmaParameterInfo
import io.github.dendygrobovshik.kardman.types.RdmaType
import io.github.dendygrobovshik.kardman.types.RdmaTypeRef
import org.junit.Test
import java.io.ByteArrayOutputStream
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class RdmaDefaultWrapperGeneratorTest {

    private fun generate(classInfos: List<RdmaClassInfo> = emptyList(), functions: List<RdmaFunctionInfo> = emptyList()): String {
        val out = ByteArrayOutputStream()
        RdmaDefaultWrapperGenerator("com.example.kernel") { _, _ -> out }.generate(classInfos, functions)
        return out.toString("UTF-8")
    }

    @Test
    fun `omitted reference can reach the JVM wrapper before its default is evaluated`() {
        val item = RdmaTypeRef(RdmaType.Ref("sample.Item"))
        val fn = RdmaFunctionInfo("read", "sample.read", "sample.ApiKt", false,
            listOf(RdmaParameterInfo("item", item, hasDefault = true, defaultValue = "sample.Item()")), item)
        val src = generate(functions = listOf(fn))
        assertContains(src, "fun f0(_p0: sample.Item?, mask: Int)")
        assertContains(src, "val item = if (mask and 1 != 0) (sample.Item()) else _p0!!")
    }

    @Test
    fun `same function name uses its own package defaults and distinct JNI wrapper`() {
        val src = mutableMapOf<String, ByteArrayOutputStream>()
        val packages = listOf("pkg.a", "pkg.A")
        val int = RdmaTypeRef(RdmaType.Primitive("kotlin.Int"))
        val fns = packages.map { pkg ->
            RdmaFunctionInfo(
                "limit", "$pkg.limit", "$pkg.ApiKt", false,
                listOf(RdmaParameterInfo("n", int, hasDefault = true, defaultValue = "DEFAULT_LIMIT")), int,
            )
        }
        RdmaDefaultWrapperGenerator("sample", "main") { file, _ ->
            ByteArrayOutputStream().also { src[file] = it }
        }.generate(emptyList(), fns)
        val cpp = mutableMapOf<String, ByteArrayOutputStream>()
        CppGenerator("main", "sample") { file, _ -> ByteArrayOutputStream().also { cpp[file] = it } }
            .generate(emptyList(), fns.reversed())
        val cache = cpp.getValue("RdmaJniCache_main.cpp").toString("UTF-8")
        assertContains(cache, "sample/rdma/mmain/RdmaDefaultWrappers_mainKt")
        assertEquals(src.size, src.keys.map { it.lowercase() }.distinct().size)
        for ((index, pkg) in packages.sorted().withIndex()) {
            assertContains(cache, "GetStaticMethodID(g_rdmaCache.wrappersClazz, \"f$index\", \"(II)I\")")
            val function = "fun f$index"
            val wrapper = src.values.map { it.toString("UTF-8") }.single { function in it }
            assertContains(wrapper, "level = kotlin.DeprecationLevel.HIDDEN)")
            assertContains(wrapper, "import $pkg.*")
            assertContains(wrapper, "return $pkg.limit(n)")
            assertContains(wrapper, "@file:JvmName(\"RdmaDefaultWrappers_mainKt\")")
        }
    }

    @Test
    fun `suspend JNI entries agree with Kotlin facades across case-only packages`() {
        val packages = listOf("pkg.a", "pkg.A")
        val classes = packages.map { pkg ->
            RdmaClassInfo(pkg, "Thing", "$pkg.Thing", emptyList(),
                listOf(MethodInfo("fetch", "kotlin.Int", emptyList(), isSuspend = true)), emptyList())
        }
        val functions = packages.map { pkg ->
            RdmaFunctionInfo("fetch", "$pkg.fetch", "$pkg.ApiKt", false, emptyList(),
                RdmaTypeRef(RdmaType.Primitive("kotlin.Int")), suspend = true)
        }
        val output = mutableMapOf<String, ByteArrayOutputStream>()
        val emit = { name: String, _: String -> ByteArrayOutputStream().also { output[name] = it } }
        RdmaSuspendBridgeGenerator("sample", "core", emit).generate(classes, functions)
        CppGenerator("core", "sample", emit).generate(classes.reversed(), functions.reversed())

        val cache = output.getValue("RdmaJniCache_core.cpp").toString("UTF-8")
        assertContains(cache, "sample/rdma/mcore/RdmaSuspendBridge_coreKt")
        for ((index, pkg) in packages.sorted().withIndex()) {
            val part = output.getValue("RdmaSuspendBridge_core_$index.kt").toString("UTF-8")
            assertContains(part, "fun s$index(completionId: Long)")
            assertContains(part, "$pkg.fetch()")
            assertContains(part, "fun a$index(completionId: Long, self: $pkg.Thing)")
            val receiver = pkg.replace('.', '/')
            assertContains(cache, "GetStaticMethodID(g_rdmaCache.suspendClazz, \"s$index\", \"(J)V\")")
            assertContains(cache, "GetStaticMethodID(g_rdmaCache.suspendClazz, \"a$index\", \"(JL$receiver/Thing;)V\")")
        }
    }

    @Test
    fun `cross-parameter default resolves against the resolved value`() {
        val fn = RdmaFunctionInfo(
            name = "add",
            qualifiedName = "com.example.kernel.add",
            facadeClass = "com.example.kernel.DefaultKt",
            composable = false,
            parameters = listOf(
                RdmaParameterInfo("a", RdmaTypeRef(RdmaType.Primitive("kotlin.Int"))),
                RdmaParameterInfo("b", RdmaTypeRef(RdmaType.Primitive("kotlin.Int")), hasDefault = true, defaultValue = "a * 2"),
            ),
            returnType = RdmaTypeRef(RdmaType.Primitive("kotlin.Int")),
        )
        val src = generate(functions = listOf(fn))
        assertContains(src, "fun f0(_p0: Int, _p1: Int, mask: Int): Int {")
        assertContains(src, "val a = _p0")
        assertContains(src, "val b = if (mask and 2 != 0) (a * 2) else _p1")
        assertContains(src, "return com.example.kernel.add(a, b)")
    }

    @Test
    fun `method default this is rewritten to self`() {
        val cls = RdmaClassInfo(
            packageName = "com.example.kernel",
            className = "Counter",
            qualifiedName = "com.example.kernel.Counter",
            constructors = emptyList(),
            methods = listOf(
                MethodInfo(
                    "bump", "kotlin.Int",
                    listOf(
                        ParameterInfo("value", "kotlin.Int"),
                        ParameterInfo("times", "kotlin.Int", hasDefault = true, defaultValue = "this.step"),
                    ),
                ),
            ),
            properties = emptyList(),
        )
        val src = generate(classInfos = listOf(cls))
        assertContains(src, "fun m0(self: com.example.kernel.Counter, _p0: Int, _p1: Int, mask: Int): Int {")
        assertContains(src, "val times = if (mask and 2 != 0) (self.step) else _p1")
        assertContains(src, "return self.bump(value, times)")
    }

    @Test
    fun `nullable return carries the question mark`() {
        val fn = RdmaFunctionInfo(
            name = "describe",
            qualifiedName = "com.example.kernel.describe",
            facadeClass = "com.example.kernel.DefaultKt",
            composable = false,
            parameters = listOf(
                RdmaParameterInfo("label", RdmaTypeRef(RdmaType.Primitive("kotlin.String")), hasDefault = true, defaultValue = "\"x\""),
            ),
            returnType = RdmaTypeRef(RdmaType.Primitive("kotlin.String"), nullable = true),
        )
        val src = generate(functions = listOf(fn))
        assertContains(src, "): String? {")
    }

    @Test
    fun `constructor default generates new wrapper`() {
        val cls = RdmaClassInfo(
            packageName = "com.example.kernel",
            className = "Counter",
            qualifiedName = "com.example.kernel.Counter",
            constructors = listOf(ConstructorInfo(listOf(ParameterInfo("step", "kotlin.Int", hasDefault = true, defaultValue = "1")))),
            methods = emptyList(),
            properties = emptyList(),
        )
        val src = generate(classInfos = listOf(cls))
        assertContains(src, "fun c0(_p0: Int, mask: Int): com.example.kernel.Counter {")
        assertContains(src, "val step = if (mask and 1 != 0) (1) else _p0")
    }

    @Test
    fun `composable widgets are not wrapped as plain functions`() {
        val fn = RdmaFunctionInfo(
            name = "Text",
            qualifiedName = "com.example.kernel.Text",
            facadeClass = "com.example.kernel.WidgetsKt",
            composable = true,
            parameters = listOf(RdmaParameterInfo("text", RdmaTypeRef(RdmaType.Primitive("kotlin.String")), hasDefault = true, defaultValue = "\"hi\"")),
            returnType = RdmaTypeRef(RdmaType.UnitType),
        )
        val src = generate(functions = listOf(fn))
        assertFalse(src.contains("fun "), "composable widgets must not be wrapped as plain default wrappers")
    }
}
