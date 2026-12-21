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
import io.github.dendygrobovshik.kardman.types.PropertyInfo
import io.github.dendygrobovshik.kardman.types.RdmaClassInfo
import io.github.dendygrobovshik.kardman.types.RdmaFunctionInfo
import io.github.dendygrobovshik.kardman.types.RdmaParameterInfo
import io.github.dendygrobovshik.kardman.types.RdmaType
import io.github.dendygrobovshik.kardman.types.RdmaTypeRef
import org.junit.Test
import java.io.ByteArrayOutputStream
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CAbiCppGeneratorTest {

    private fun generate(classInfos: List<RdmaClassInfo>, functions: List<RdmaFunctionInfo>): Map<String, String> {
        val files = mutableMapOf<String, ByteArrayOutputStream>()
        CAbiCppGenerator("") { fileName, _ ->
            ByteArrayOutputStream().also { files[fileName] = it }
        }.generate(classInfos, functions)
        return files.mapValues { it.value.use { it.toString("UTF-8") } }
    }

    @Test
    fun `a module with nothing to bridge still gets its bridge files`() {
        val files = mutableMapOf<String, ByteArrayOutputStream>()
        CAbiCppGenerator("empty_mod") { fileName, _ -> ByteArrayOutputStream().also { files[fileName] = it } }
            .generate(emptyList(), emptyList())
        val generated = files.mapValues { it.value.toString("UTF-8") }
        assertTrue("RdmaBridge_empty_mod.h" in generated, "files: ${generated.keys}")
        assertTrue("RdmaBridge_empty_mod.cpp" in generated, "files: ${generated.keys}")
        assertFalse(generated.getValue("RdmaBridge_empty_mod.h").contains("jni.h"))
    }

    @Test
    fun `two packages with the same names keep separate proxies functions and widgets`() {
        val packages = listOf("sample.left", "sample.right")
        val classes = packages.map { pkg ->
            RdmaClassInfo(pkg, "Item", "$pkg.Item", listOf(ConstructorInfo(emptyList())), emptyList(), emptyList())
        }
        val functions = packages.map { pkg ->
            RdmaFunctionInfo("greet", "$pkg.greet", "$pkg.ApiKt", false, emptyList(), RdmaTypeRef(RdmaType.UnitType))
        }
        val files = generate(classes, functions)
        val bridge = files.getValue("RdmaBridge.cpp")
        val shims = ByteArrayOutputStream()
        CAbiKotlinGenerator("", "sample") { _, _ -> shims }.generate(classes, functions)
        val names = CAbi.Names("", classes, functions, emptyList())

        for ((i, pkg) in packages.withIndex()) {
            assertContains(bridge, """auto pkg$i = rdmaPackageObject(rt, "RDMA_sample_${pkg.substringAfterLast('.')}")""")
            assertContains(bridge, """pkg$i.setProperty(rt, "greet"""")
            assertContains(bridge, """pkg$i.setProperty(rt, "rdmaZnew_Item"""")
            assertContains(bridge, """if (className == "$pkg.Item")""")
            assertTrue(names.symbol("class", "$pkg.Item") + "Proxy.cpp" in files)
            val symbol = names.symbol("fn", "$pkg.greet")
            assertContains(bridge, "$symbol(")
            assertContains(shims.toString("UTF-8"), """rdmaRegisterFunction("$symbol", staticCFunction(::$symbol))""")
        }

        val widgetFiles = mutableMapOf<String, ByteArrayOutputStream>()
        val write: (String, String) -> ByteArrayOutputStream = { name, _ ->
            ByteArrayOutputStream().also { widgetFiles[name] = it }
        }
        val widgets = functions.mapIndexed { i, fn ->
            fn.copy(composable = true, parameters = listOf(
                RdmaParameterInfo("item", RdmaTypeRef(RdmaType.Ref(classes[i].qualifiedName))),
            ))
        }
        CAbiWidgetGenerator(write, write).generate(widgets)
        for ((i, widget) in widgets.withIndex()) {
            val cpp = widgetFiles.getValue("RdmaWidgetBridge.cpp").toString("UTF-8")
            assertContains(cpp, """pkg$i.setProperty(rt, "rdmaZwidget_greet"""")
            val symbol = CAbi.widget("", widget)
            assertContains(cpp, "$symbol(")
            val entries = widgetFiles.getValue("RdmaWidgetEntries_$i.kt").toString("UTF-8")
            assertContains(entries, "staticCFunction(::$symbol)")
            assertContains(entries, "import ${classes[i].qualifiedName}\n")
            assertFalse(entries.contains("import ${classes[1 - i].qualifiedName}\n"))
        }
    }

    @Test
    fun `C ABI header does not use Kotlin parameter names that are C keywords`() {
        val fn = RdmaFunctionInfo(
            name = "pick",
            qualifiedName = "com.example.kernel.pick",
            facadeClass = "com.example.kernel.PickKt",
            composable = false,
            parameters = listOf(
                RdmaParameterInfo("default", RdmaTypeRef(RdmaType.Primitive("kotlin.Int"))),
                RdmaParameterInfo("fn", RdmaTypeRef(RdmaType.Primitive("kotlin.Int"))),
            ),
            returnType = RdmaTypeRef(RdmaType.Primitive("kotlin.Int")),
        )
        val header = generate(emptyList(), listOf(fn)).entries.first { it.key.startsWith("RdmaCAbi") && it.key.endsWith(".h") }.value
        assertContains(header, "inline int32_t rdma_fn0(int32_t a0, int32_t a1)")
        assertContains(header, "return fn(a0, a1);")
    }

    @Test
    fun `suspend function generates async host function and registration`() {
        val fn = RdmaFunctionInfo(
            name = "computeSum",
            qualifiedName = "com.example.kernel.computeSum",
            facadeClass = "com.example.kernel.SuspendDemoKt",
            composable = false,
            parameters = listOf(
                RdmaParameterInfo("a", RdmaTypeRef(RdmaType.Primitive("kotlin.Int"))),
            ),
            returnType = RdmaTypeRef(RdmaType.Primitive("kotlin.Int")),
            suspend = true,
        )
        val generated = generate(emptyList(), listOf(fn))
        val bridge = generated["RdmaBridge.cpp"] ?: error("RdmaBridge.cpp not generated")
        assertContains(bridge, "static jsi::Value js_rdma_async0(")
        assertContains(bridge, "rdmaRegisterSuspendResultType(completionId, \"kotlin.Int\")")
        assertContains(bridge, "rdma_async0(completionId, cpp_a)")
        assertContains(bridge, """PropNameID::forAscii(rt, "rdmaZasync_computeSum")""")
    }

    @Test
    fun `suspend method generates async host function and skips sync wrapper`() {
        val service = RdmaClassInfo(
            packageName = "com.example.kernel", className = "SuspendService",
            qualifiedName = "com.example.kernel.SuspendService",
            constructors = emptyList(),
            methods = listOf(MethodInfo("fetch", "kotlin.String", listOf(ParameterInfo("id", "kotlin.Int")), isSuspend = true)),
            properties = emptyList(),
        )
        val generated = generate(listOf(service), emptyList())
        val bridge = generated["RdmaBridge.cpp"] ?: error("RdmaBridge.cpp not generated")
        assertContains(bridge, "static jsi::Value js_rdma_asyncMethod0_fetch(")
        assertContains(bridge, "rdmaRegisterSuspendResultType(completionId, \"kotlin.String\")")
        assertContains(bridge, """PropNameID::forAscii(rt, "rdmaZasyncMethod_SuspendServiceZsfetch")""")

        // The suspend method must not be emitted as a synchronous C-ABI wrapper.
        val header = generated["RdmaCAbi.h"] ?: error("RdmaCAbi.h not generated")
        assertFalse(header.contains("rdma_method0_fetch("), "suspend method should not get a sync C-ABI wrapper")
    }

    @Test
    fun `required primitive params are extracted in the C-ABI function bridge`() {
        // Regression: a required (non-defaulted) primitive parameter must still be read from
        // `args[idx]`. The C-ABI generator's emitParam used to emit only the zero-init declaration
        // for required params, silently leaving them at their zero value.
        val fn = RdmaFunctionInfo(
            name = "addWithDefaults",
            qualifiedName = "com.example.kernel.addWithDefaults",
            facadeClass = "com.example.kernel.DefaultParamsKt",
            composable = false,
            parameters = listOf(
                RdmaParameterInfo("a", RdmaTypeRef(RdmaType.Primitive("kotlin.Int"))),
                RdmaParameterInfo("b", RdmaTypeRef(RdmaType.Primitive("kotlin.Int")), hasDefault = true, defaultValue = "a * 2"),
            ),
            returnType = RdmaTypeRef(RdmaType.Primitive("kotlin.Int")),
        )
        val generated = generate(emptyList(), listOf(fn))
        val bridge = generated["RdmaBridge.cpp"] ?: error("RdmaBridge.cpp not generated")
        // `a` is required: must be extracted from args[0].
        assertContains(bridge, "cpp_a = (int32_t)args[0].getNumber();")
        // `b` is defaulted: zero-init + guarded extraction + mask.
        assertContains(bridge, "mask |= (1 << 1);")
        assertContains(bridge, "rdma_fn0(cpp_a, cpp_b, mask)")
    }

    @Test
    fun `rehydrated proxies share the class prototype that carries mutable property setters`() {
        // Regression: the rehydration path (createXxxWrapper) must carry property setters,
        // not just the constructor path (createXxxInstance). Objects returned from the native
        // side (e.g. list elements) are rehydrated via the wrapper; writing a mutable property
        // on them used to fail with "undefined is not a function".
        val device = RdmaClassInfo(
            packageName = "com.example.kernel", className = "Device",
            qualifiedName = "com.example.kernel.Device",
            constructors = emptyList(),
            methods = emptyList(),
            properties = listOf(PropertyInfo("status", "kotlin.String", isMutable = true)),
        )
        val generated = generate(listOf(device), emptyList())
        val cpp = generated["rdma_class0Proxy.cpp"] ?: error("rdma_class0Proxy.cpp not generated")

        // The setter lives on the shared class prototype (docs/design/runtime_rework.md §3.7) …
        val register = cpp.substringAfter("registerrdma_class0Bridge(").substringBefore("createrdma_class0Instance(")
        assertContains(register, """proto.setProperty(rt, "rdmaZset_status"""")
        // … and both the rehydration path and the constructor path create proxies from it.
        val wrapper = cpp.substringAfter("jsi::Object createrdma_class0Wrapper(")
        assertContains(wrapper, "jsi::Object::create(rt, jsi::Value(rt, *g_rdma_class0Proto))")
    }
}
