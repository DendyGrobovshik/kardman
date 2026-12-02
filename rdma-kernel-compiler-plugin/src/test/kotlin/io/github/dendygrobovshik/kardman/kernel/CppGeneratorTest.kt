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

import io.github.dendygrobovshik.kardman.types.RdmaBridgeNames
import io.github.dendygrobovshik.kardman.types.ConstructorInfo
import io.github.dendygrobovshik.kardman.types.MethodInfo
import io.github.dendygrobovshik.kardman.types.ParameterInfo
import io.github.dendygrobovshik.kardman.types.PropertyInfo
import io.github.dendygrobovshik.kardman.types.RdmaClassInfo
import io.github.dendygrobovshik.kardman.types.RdmaEnumInfo
import io.github.dendygrobovshik.kardman.types.RdmaFunctionInfo
import io.github.dendygrobovshik.kardman.types.RdmaParameterInfo
import io.github.dendygrobovshik.kardman.types.RdmaType
import io.github.dendygrobovshik.kardman.types.RdmaTypeRef
import io.github.dendygrobovshik.kardman.types.StaticInfo
import org.junit.Test
import java.io.ByteArrayOutputStream
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CppGeneratorTest {

    private fun id(name: String, pkg: String = "com.example.kernel") = RdmaBridgeNames.nativeId(pkg, name)

    @Test
    fun `same short names in different packages have independent JNI targets and package exports`() {
        val packages = listOf("pkg.a", "pkg.A")
        val classes = packages.map { pkg ->
            createPerson().copy(
                packageName = pkg,
                qualifiedName = "$pkg.Person",
                methods = listOf(MethodInfo("getAge", "kotlin.Int", listOf(ParameterInfo("year", "kotlin.Int")))),
            )
        }
        val functions = packages.map { pkg ->
            RdmaFunctionInfo("load", "$pkg.load", "$pkg.ApiKt", false, emptyList(), RdmaTypeRef(RdmaType.UnitType))
        }
        val files = generate(classes, functions)
        val bridge = files.getValue("RdmaBridge.cpp")
        val cache = files.getValue("RdmaJniCache.cpp")
        assertTrue(files.keys.map { it.lowercase() }.distinct().size == files.size)
        for ((index, pkg) in packages.sorted().withIndex()) {
            val classId = id("Person", pkg)
            val fnId = id("load", pkg)
            val exports = "pkg_" + id("exports", pkg)
            val proxy = files.getValue("RdmaProxy_$index.cpp")
            assertContains(proxy, "#include \"RdmaProxy_$index.h\"")
            assertContains(proxy, "${classId}NativeState::")
            assertContains(bridge, "#include \"RdmaProxy_$index.h\"")
            assertContains(proxy, "proto.setProperty(rt, \"getAge\"")
            assertContains(proxy, "proto.setProperty(rt, \"${RdmaBridgeNames.getter("age")}\"")
            assertContains(bridge, "auto $exports = rdmaPackageObject(rt, \"${RdmaBridgeNames.packageObject(pkg)}\")")
            assertContains(bridge, "$exports.setProperty(rt, \"load\"")
            assertContains(bridge, "$exports.setProperty(rt, \"${RdmaBridgeNames.factory("Person")}\"")
            assertContains(bridge, "if (className == \"$pkg.Person\")")
            assertContains(bridge, "return rdma_fn_${fnId}(r, jvm")
            assertContains(cache, "g_rdmaCache.fn_${fnId}_method = env->GetStaticMethodID(g_rdmaCache.fn_${fnId}_clazz, \"load\"")
        }
    }

    @Test
    fun `generates all expected files for Person class`() {
        val generated = generate(createPerson())

        assertTrue("RdmaProxy_0.h" in generated, "Missing RdmaProxy_0.h, got: ${generated.keys}")
        assertTrue("RdmaProxy_0.cpp" in generated, "Missing RdmaProxy_0.cpp")
        assertTrue("RdmaBridge.h" in generated, "Missing RdmaBridge.h")
        assertTrue("RdmaBridge.cpp" in generated, "Missing RdmaBridge.cpp")
        assertTrue("RdmaJniCache.h" in generated, "Missing RdmaJniCache.h")
        assertTrue("RdmaJniCache.cpp" in generated, "Missing RdmaJniCache.cpp")
    }

    @Test
    fun `JNI cache struct has correct fields`() {
        val generated = generate(createPerson())
        val cacheH = generated["RdmaJniCache.h"] ?: error("RdmaJniCache.h not generated")

        assertContains(cacheH, "${id("Person")}Cache")
        assertContains(cacheH, "jmethodID constructor")
        assertContains(cacheH, "jmethodID method_toString")
        assertContains(cacheH, "jmethodID getter_name")
        assertContains(cacheH, "jmethodID getter_age")
        assertContains(cacheH, "${id("Person")}_cache")
    }

    @Test
    fun `factory function registered in bridge`() {
        val generated = generate(createPerson())
        val bridgeCpp = generated["RdmaBridge.cpp"] ?: error("RdmaBridge.cpp not generated")

        assertContains(bridgeCpp, "${RdmaBridgeNames.factory("Person")}")
        assertContains(bridgeCpp, "pkg_${id("exports")}.setProperty")
        assertContains(bridgeCpp, """PropNameID::forAscii(rt, "${RdmaBridgeNames.factory("Person")}")""")
    }

    @Test
    fun `generates for multiple classes`() {
        val classes = listOf(
            createPerson(),
            RdmaClassInfo(
                packageName = "com.example.kernel", className = "Vampier",
                qualifiedName = "com.example.kernel.Vampier",
                constructors = listOf(ConstructorInfo(listOf(ParameterInfo("name", "kotlin.String")))),
                methods = listOf(MethodInfo("grhh", "kotlin.String", emptyList())),
                properties = listOf(PropertyInfo("name", "kotlin.String", false))
            )
        )

        val generated = generate(*classes.toTypedArray())

        assertTrue("RdmaProxy_0.h" in generated, "Missing Person files")
        assertTrue("RdmaProxy_1.h" in generated, "Missing Vampier files")
        val bridgeCpp = generated["RdmaBridge.cpp"] ?: error("Bridge not generated")
        assertContains(bridgeCpp, "${RdmaBridgeNames.factory("Person")}")
        assertContains(bridgeCpp, "${RdmaBridgeNames.factory("Vampier")}")
    }

    @Test
    fun `generates setter for mutable property`() {
        val mutable = RdmaClassInfo(
            packageName = "com.example.kernel", className = "Device",
            qualifiedName = "com.example.kernel.Device",
            constructors = emptyList(),
            methods = emptyList(),
            properties = listOf(PropertyInfo("status", "kotlin.String", isMutable = true))
        )

        val generated = generate(mutable)
        val cpp = generated["RdmaProxy_0.cpp"] ?: error("Not generated")
        assertContains(cpp, "${RdmaBridgeNames.setter("status")}")
        assertContains(cpp, "PropNameID::forAscii(rt, \"${RdmaBridgeNames.setter("status")}\")")
        assertContains(cpp, "setProperty(rt, \"${RdmaBridgeNames.setter("status")}\"")
    }

    @Test
    fun `rehydrated proxies share the class prototype that carries mutable property setters`() {
        // Regression: the rehydration path (createXxxWrapper) must carry property setters,
        // not just the constructor path. Objects returned from the native side (e.g. list
        // elements) are rehydrated via the wrapper; writing a mutable property on them used to
        // fail with "undefined is not a function".
        val mutable = RdmaClassInfo(
            packageName = "com.example.kernel", className = "Device",
            qualifiedName = "com.example.kernel.Device",
            constructors = emptyList(),
            methods = emptyList(),
            properties = listOf(PropertyInfo("status", "kotlin.String", isMutable = true))
        )

        val generated = generate(mutable)
        val cpp = generated["RdmaProxy_0.cpp"] ?: error("Not generated")

        // The setter lives on the shared class prototype (docs/design/runtime_rework.md §3.7) …
        val register = cpp.substringAfter("register${id("Device")}Bridge(").substringBefore("create${id("Device")}Instance(")
        assertContains(register, """proto.setProperty(rt, "${RdmaBridgeNames.setter("status")}"""")
        // … and both the rehydration path and the constructor path create proxies from it.
        val wrapper = cpp.substringAfter("jsi::Object create${id("Device")}Wrapper(")
        assertContains(wrapper, "jsi::Object::create(rt, jsi::Value(rt, *g_${id("Device")}Proto))")
    }

    @Test
    fun `generates companion static getter registered in bridge`() {
        val alignment = RdmaClassInfo(
            packageName = "com.example.kernel", className = "Alignment",
            qualifiedName = "com.example.kernel.Alignment",
            constructors = listOf(ConstructorInfo(listOf(ParameterInfo("ordinal", "kotlin.Int")))),
            methods = emptyList(),
            properties = listOf(PropertyInfo("ordinal", "kotlin.Int", false)),
            statics = listOf(StaticInfo("Center", "com.example.kernel.Alignment")),
        )

        val generated = generate(alignment)
        val cacheH = generated["RdmaJniCache.h"] ?: error("RdmaJniCache.h not generated")
        assertContains(cacheH, "companionClazz")
        assertContains(cacheH, "companionField")
        assertContains(cacheH, "static_get_Center")

        val cacheCpp = generated["RdmaJniCache.cpp"] ?: error("RdmaJniCache.cpp not generated")
        assertContains(cacheCpp, "\$Companion")
        assertContains(cacheCpp, "GetStaticFieldID")
        assertContains(cacheCpp, "\"getCenter\"")

        val bridgeCpp = generated["RdmaBridge.cpp"] ?: error("RdmaBridge.cpp not generated")
        assertContains(bridgeCpp, "rdma_static_${id("Alignment")}_Center")
        assertContains(bridgeCpp, "GetStaticObjectField")
        assertContains(bridgeCpp, "create${id("Alignment")}Wrapper")
        assertContains(bridgeCpp, """PropNameID::forAscii(rt, "${RdmaBridgeNames.staticMember("Alignment", "Center")}")""")
    }

    @Test
    fun `generates null check for nullable param`() {
        val info = RdmaClassInfo(
            packageName = "com.example.kernel", className = "Person",
            qualifiedName = "com.example.kernel.Person",
            constructors = listOf(ConstructorInfo(listOf(ParameterInfo("name", "kotlin.String")))),
            methods = listOf(MethodInfo("greetMaybe", "kotlin.String", listOf(
                ParameterInfo("vampier", "com.example.kernel.Vampier", nullable = true)
            ), nullableReturn = true)),
            properties = emptyList()
        )

        val classes = listOf(info, RdmaClassInfo(
            packageName = "com.example.kernel", className = "Vampier",
            qualifiedName = "com.example.kernel.Vampier",
            constructors = emptyList(), methods = emptyList(), properties = emptyList()
        ))

        val generated = generate(classes)
        val cpp = generated["RdmaProxy_0.cpp"] ?: error("Not generated")
        assertContains(cpp, "= nullptr")
        assertContains(cpp, "isNull()")
        assertContains(cpp, "return jsi::Value::null()")
    }

    @Test
    fun `cross-module RDMA param uses typed marshalling and return uses wrapAny`() {
        val info = RdmaClassInfo(
            packageName = "com.example.kernel.user.clive", className = "Widget",
            qualifiedName = "com.example.kernel.user.clive.Widget",
            constructors = listOf(ConstructorInfo(listOf(
                ParameterInfo("color", "com.example.kernel.internal.Color")
            ))),
            methods = listOf(MethodInfo("getColor", "com.example.kernel.internal.Color", emptyList())),
            properties = emptyList()
        )

        val generated = generate(listOf(info))
        val cpp = generated["RdmaProxy_0.cpp"] ?: error("Not generated")

        // Cross-module parameters use the typed runtime bridge, which also accepts JS-owned classes.
        assertContains(cpp, "rdmaJsToJniTyped(env, rt, jvm, args[0], \"com.example.kernel.internal.Color\")")
        assertFalse(cpp.contains("ColorNativeState"), "should not reference a concrete type from another module")

        // Cross-module return dispatches at runtime by class name.
        assertContains(cpp, "wrapAny(r, jvm, jret)")
        assertFalse(cpp.contains("createColorWrapper"), "should not reference a concrete wrapper from another module")
    }

    @Test
    fun `same-module RDMA return keeps fast concrete wrapper`() {
        val person = createPerson()
        val info = person.copy(
            methods = listOf(MethodInfo("fight", "com.example.kernel.Person", listOf(
                ParameterInfo("opponent", "com.example.kernel.Person")
            )))
        )

        val generated = generate(listOf(info))
        val cpp = generated["RdmaProxy_0.cpp"] ?: error("Not generated")

        assertContains(cpp, "create${id("Person")}Wrapper")
    }

    @Test
    fun `method calls capture host exceptions`() {
        val generated = generate(createPerson())
        val cpp = generated["RdmaProxy_0.cpp"] ?: error("RdmaProxy_0.cpp not generated")
        assertContains(cpp, "checkAndThrowJs(env, r)", message = "method JNI calls should capture host exceptions")
    }

    @Test
    fun `generates suspend async wrapper and completion registration`() {
        val fn = RdmaFunctionInfo(
            name = "computeSum",
            qualifiedName = "com.example.kernel.computeSum",
            facadeClass = "com.example.kernel.SuspendDemoKt",
            composable = false,
            parameters = listOf(
                RdmaParameterInfo("a", RdmaTypeRef(RdmaType.Primitive("kotlin.Int"))),
                RdmaParameterInfo("b", RdmaTypeRef(RdmaType.Primitive("kotlin.Int"))),
            ),
            returnType = RdmaTypeRef(RdmaType.Primitive("kotlin.Int")),
            suspend = true,
        )
        val files = mutableMapOf<String, ByteArrayOutputStream>()
        CppGenerator(moduleId = "", kernelPackage = "com.example.kernel") { fileName, _ ->
            ByteArrayOutputStream().also { files[fileName] = it }
        }.generate(emptyList(), listOf(fn))
        val generated = files.mapValues { it.value.use { it.toString("UTF-8") } }

        val bridge = generated["RdmaBridge.cpp"] ?: error("RdmaBridge.cpp not generated")
        assertContains(bridge, "rdma_suspend_fn_${id("computeSum")}")
        assertContains(bridge, "rdmaRegisterSuspendResultType(completionId, \"kotlin.Int\")")
        assertContains(bridge, """PropNameID::forAscii(rt, "${RdmaBridgeNames.async("computeSum")}")""")

        val cache = generated["RdmaJniCache.cpp"] ?: error("RdmaJniCache.cpp not generated")
        assertContains(cache, "suspendClazz")
        assertContains(cache, "suspend_fn_${id("computeSum")}Async")
    }

    @Test
    fun `suspend method generates async wrapper with receiver`() {
        val service = RdmaClassInfo(
            packageName = "com.example.kernel", className = "SuspendService",
            qualifiedName = "com.example.kernel.SuspendService",
            constructors = emptyList(),
            methods = listOf(MethodInfo("fetch", "kotlin.String", listOf(ParameterInfo("id", "kotlin.Int")), isSuspend = true)),
            properties = emptyList(),
        )
        val files = mutableMapOf<String, ByteArrayOutputStream>()
        CppGenerator(moduleId = "", kernelPackage = "com.example.kernel") { fileName, _ ->
            ByteArrayOutputStream().also { files[fileName] = it }
        }.generate(listOf(service), emptyList())
        val generated = files.mapValues { it.value.use { it.toString("UTF-8") } }

        val bridge = generated["RdmaBridge.cpp"] ?: error("RdmaBridge.cpp not generated")
        assertContains(bridge, "rdma_suspend_method_${id("SuspendService")}_fetch")
        assertContains(bridge, """PropNameID::forAscii(rt, "${RdmaBridgeNames.asyncMethod("SuspendService", "fetch")}")""")

        // The suspend method must not be generated as a synchronous proxy method.
        val proxy = generated["RdmaProxy_0.cpp"] ?: error("RdmaProxy_0.cpp not generated")
        assertFalse(proxy.contains("SuspendService_fetch("), "suspend method should not get a sync proxy method")
    }

    @Test
    fun `suspend return type descriptors cover RDMA, map and list`() {
        val person = createPerson()
        val cases = listOf(
            RdmaTypeRef(RdmaType.Ref("com.example.kernel.Person")) to "com.example.kernel.Person",
            RdmaTypeRef(RdmaType.MapType(
                RdmaTypeRef(RdmaType.Primitive("kotlin.String")),
                RdmaTypeRef(RdmaType.Primitive("kotlin.Int")),
            )) to "map:kotlin.String:kotlin.Int",
            RdmaTypeRef(RdmaType.ListType(RdmaTypeRef(RdmaType.Primitive("kotlin.Int")))) to "list:kotlin.Int",
        )
        val functions = cases.mapIndexed { i, (ret, _) ->
            RdmaFunctionInfo(
                name = "suspendCase$i",
                qualifiedName = "com.example.kernel.suspendCase$i",
                facadeClass = "com.example.kernel.SuspendDemoKt",
                composable = false,
                parameters = emptyList(),
                returnType = ret,
                suspend = true,
            )
        }
        val files = mutableMapOf<String, ByteArrayOutputStream>()
        CppGenerator(moduleId = "", kernelPackage = "com.example.kernel") { fileName, _ ->
            ByteArrayOutputStream().also { files[fileName] = it }
        }.generate(listOf(person), functions)
        val generated = files.mapValues { it.value.use { it.toString("UTF-8") } }
        val bridge = generated["RdmaBridge.cpp"] ?: error("RdmaBridge.cpp not generated")

        cases.forEachIndexed { i, (_, desc) ->
            assertContains(bridge, "rdmaRegisterSuspendResultType(completionId, \"$desc\")")
            assertContains(bridge, "rdma_suspend_fn_${id("suspendCase$i")}")
        }
    }

    @Test
    fun `scalar params extract with the host function's runtime parameter name`() {
        // `fromJsi` templates carry a `%r` runtime placeholder: the extract must
        // name the enclosing host function's `jsi::Runtime&` parameter (`r` for
        // bridge host functions), never a hardcoded `rt` — that once broke every
        // generated `Long` parameter at compile time.
        val fn = RdmaFunctionInfo(
            name = "echoLong",
            qualifiedName = "com.example.kernel.echoLong",
            facadeClass = "com.example.kernel.LongDemoKt",
            composable = false,
            parameters = listOf(RdmaParameterInfo("value", RdmaTypeRef(RdmaType.Primitive("kotlin.Long")))),
            returnType = RdmaTypeRef(RdmaType.Primitive("kotlin.Long")),
            suspend = false,
        )
        val generated = generate(emptyList(), listOf(fn))
        val bridge = generated["RdmaBridge.cpp"] ?: error("RdmaBridge.cpp not generated")

        assertContains(bridge, "rdma_fn_${id("echoLong")}(jsi::Runtime& r,")
        assertContains(bridge, "rdmaCheckedJLong(r, args[0])")
        assertContains(bridge, "rdmaLongToJs(r,")
        assertFalse(bridge.contains("rdmaCheckedJLong(rt,"), "template leaked the wrong runtime name")
    }

    private fun createPerson() = RdmaClassInfo(
        packageName = "com.example.kernel", className = "Person",
        qualifiedName = "com.example.kernel.Person",
        constructors = listOf(ConstructorInfo(listOf(
            ParameterInfo("name", "kotlin.String"),
            ParameterInfo("age", "kotlin.Int")
        ))),
        methods = listOf(MethodInfo("toString", "kotlin.String", emptyList())),
        properties = listOf(
            PropertyInfo("name", "kotlin.String", false),
            PropertyInfo("age", "kotlin.Int", false)
        )
    )

    private fun generate(classes: List<RdmaClassInfo>, functions: List<RdmaFunctionInfo> = emptyList(), enums: List<RdmaEnumInfo> = emptyList()): Map<String, String> {
        val files = mutableMapOf<String, ByteArrayOutputStream>()
        CppGenerator { fileName, _ ->
            ByteArrayOutputStream().also { files[fileName] = it }
        }.generate(classes, functions, enums)
        return files.mapValues { it.value.use { it.toString("UTF-8") } }
    }

    @Test
    fun `enum cache and host functions are generated`() {
        val enum = RdmaEnumInfo(
            packageName = "com.example.kernel",
            enumName = "HttpMethod",
            qualifiedName = "com.example.kernel.HttpMethod",
            entries = listOf("GET", "POST"),
        )
        val fn = RdmaFunctionInfo(
            name = "echoMethod",
            qualifiedName = "com.example.kernel.echoMethod",
            facadeClass = "com.example.kernel.Kt",
            composable = false,
            parameters = listOf(RdmaParameterInfo("method", RdmaTypeRef(RdmaType.Ref("com.example.kernel.HttpMethod")))),
            returnType = RdmaTypeRef(RdmaType.Ref("com.example.kernel.HttpMethod")),
        )
        val generated = generate(emptyList(), listOf(fn), listOf(enum))

        val cacheH = generated["RdmaJniCache.h"] ?: error("RdmaJniCache.h not generated")
        assertContains(cacheH, "jclass enumClazz")
        assertContains(cacheH, "jmethodID enumName")
        assertContains(cacheH, "jmethodID enumOrdinal")
        assertContains(cacheH, "jclass enum_${id("HttpMethod")}_clazz")
        assertContains(cacheH, "jmethodID enum_${id("HttpMethod")}_valueOf")

        val bridgeCpp = generated["RdmaBridge.cpp"] ?: error("RdmaBridge.cpp not generated")
        assertContains(bridgeCpp, """pkg_${id("exports")}.setProperty(rt, "${RdmaBridgeNames.enumOrdinal("HttpMethod")}"""")
        assertContains(bridgeCpp, """pkg_${id("exports")}.setProperty(rt, "${RdmaBridgeNames.enumValueOf("HttpMethod")}"""")
        assertContains(bridgeCpp, "rdma_enum_${id("HttpMethod")}_ordinal")
        assertContains(bridgeCpp, "rdma_enum_${id("HttpMethod")}_valueof")

        val bridgeCppAll = bridgeCpp
        assertContains(bridgeCppAll, "enum_${id("HttpMethod")}_valueOf")
        assertContains(bridgeCppAll, "CallObjectMethod(jret, g_rdmaCache.enumName)")
    }

    @Test
    fun `boolean property accessors use the JVM getter and setter names`() {
        val session = RdmaClassInfo(
            packageName = "com.example.kernel", className = "Session",
            qualifiedName = "com.example.kernel.Session",
            constructors = listOf(ConstructorInfo(emptyList())),
            methods = emptyList(),
            properties = listOf(
                PropertyInfo("isAuthorized", "kotlin.Boolean", true),
                PropertyInfo("enabled", "kotlin.Boolean", true),
                PropertyInfo("issue", "kotlin.String", false),
            ),
        )
        val cache = generate(session)["RdmaJniCache.cpp"] ?: error("RdmaJniCache.cpp not generated")
        assertContains(cache, "\"isAuthorized\", \"()Z\"")
        assertContains(cache, "\"setAuthorized\", \"(Z)V\"")
        assertContains(cache, "\"getEnabled\", \"()Z\"")
        assertContains(cache, "\"setEnabled\", \"(Z)V\"")
        assertContains(cache, "\"getIssue\"")
        assertFalse(cache.contains("isIsAuthorized") || cache.contains("isEnabled"))
    }

    private fun generate(vararg classes: RdmaClassInfo) = generate(classes.toList())
}
