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

import io.github.dendygrobovshik.kardman.kernel.CppGenerator
import io.github.dendygrobovshik.kardman.types.RdmaBridgeNames
import io.github.dendygrobovshik.kardman.types.ConstructorInfo
import io.github.dendygrobovshik.kardman.types.MethodInfo
import io.github.dendygrobovshik.kardman.types.ParameterInfo
import io.github.dendygrobovshik.kardman.types.PropertyInfo
import io.github.dendygrobovshik.kardman.types.RdmaClassInfo
import org.junit.Test
import java.io.ByteArrayOutputStream
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IntegrationTest {

    private fun id(name: String, pkg: String = "com.example.kernel") = RdmaBridgeNames.nativeId(pkg, name)

    private val personInfo = RdmaClassInfo(
        packageName = "com.example.kernel", className = "Person",
        qualifiedName = "com.example.kernel.Person",
        constructors = listOf(ConstructorInfo(listOf(
            ParameterInfo("name", "kotlin.String"),
            ParameterInfo("age", "kotlin.Int")
        ))),
        methods = listOf(
            MethodInfo("greet", "kotlin.String", emptyList(), isOpen = true, vtableId = 0),
            MethodInfo("toString", "kotlin.String", emptyList()),
            MethodInfo("greetVampier", "kotlin.String", listOf(
                ParameterInfo("vampier", "com.example.kernel.VeryOldVampier")
            )),
            MethodInfo("getFriend", "com.example.kernel.Person", emptyList()),
        ),
        properties = listOf(
            PropertyInfo("name", "kotlin.String", false),
            PropertyInfo("age", "kotlin.Int", false)
        )
    )

    private val vampierInfo = RdmaClassInfo(
        packageName = "com.example.kernel", className = "VeryOldVampier",
        qualifiedName = "com.example.kernel.VeryOldVampier",
        constructors = listOf(ConstructorInfo(listOf(
            ParameterInfo("name", "kotlin.String")
        ))),
        methods = listOf(MethodInfo("grhhh", "kotlin.String", emptyList())),
        properties = listOf(PropertyInfo("name", "kotlin.String", false))
    )

    @Test
    fun `C++ files include all classes`() {
        val classes = listOf(personInfo, vampierInfo)
        val cppFiles = generateCpp(classes)

        assertTrue("RdmaProxy_0.cpp" in cppFiles)
        assertTrue("RdmaProxy_1.cpp" in cppFiles)
        assertTrue("RdmaBridge.cpp" in cppFiles)

        val bridge = cppFiles["RdmaBridge.cpp"]!!
        assertContains(bridge, "${RdmaBridgeNames.factory("Person")}")
        assertContains(bridge, "${RdmaBridgeNames.factory("VeryOldVampier")}")
    }

    @Test
    fun `RDMA type as method parameter`() {
        val classes = listOf(personInfo, vampierInfo)
        val cppFiles = generateCpp(classes)

        val personCpp = cppFiles["RdmaProxy_0.cpp"] ?: error("Person C++ not generated")
        assertContains(personCpp, "rdmaJsToJniTyped(env, r, jvm, args[0], \"com.example.kernel.VeryOldVampier\")")
        assertContains(personCpp, "getNativeState")
        assertContains(personCpp, "getObject()")
        assertContains(personCpp, "arg_vampier")
    }

    @Test
    fun `RDMA type as return value`() {
        val classes = listOf(personInfo)
        val cppFiles = generateCpp(classes)

        val personCpp = cppFiles["RdmaProxy_0.cpp"] ?: error("Person C++ not generated")
        assertContains(personCpp, "create${id("Person")}Wrapper")
        assertContains(personCpp, "NewGlobalRef")
        assertContains(personCpp, "setNativeState")
    }

    @Test
    fun `wrapper function includes all prototype methods`() {
        val classes = listOf(personInfo)
        val cppFiles = generateCpp(classes)

        val personCpp = cppFiles["RdmaProxy_0.cpp"] ?: error("Person C++ not generated")
        assertContains(personCpp, "jsi::Object create${id("Person")}Wrapper")
        assertContains(personCpp, "setProperty(rt, \"toString\"")
        assertContains(personCpp, "setProperty(rt, \"${RdmaBridgeNames.getter("name")}\"")
        assertContains(personCpp, "setProperty(rt, \"${RdmaBridgeNames.getter("age")}\"")
    }

    @Test
    fun `includes other RDMA class headers when used as parameter`() {
        val classes = listOf(personInfo, vampierInfo)
        val cppFiles = generateCpp(classes)

        val personCpp = cppFiles["RdmaProxy_0.cpp"] ?: error("Person C++ not generated")
        assertContains(personCpp, "#include \"RdmaProxy_1.h\"")
    }

    @Test
    fun `forward declares wrapper before usage`() {
        val classes = listOf(personInfo)
        val cppFiles = generateCpp(classes)

        val personCpp = cppFiles["RdmaProxy_0.cpp"] ?: error("Person C++ not generated")
        val wrapperDeclIdx = personCpp.indexOf("static jsi::Object create${id("Person")}Wrapper")
        val wrapperDefIdx = personCpp.indexOf("jsi::Object create${id("Person")}Wrapper")
        assertTrue(wrapperDeclIdx < wrapperDefIdx, "Forward declaration must appear before definition")
    }

    @Test
    fun `createWithOverrides generates vtable setup code`() {
        val classes = listOf(personInfo)
        val cppFiles = generateCpp(classes)
        val bridgeCpp = cppFiles["RdmaBridge.cpp"] ?: error("Bridge not generated")

        assertContains(bridgeCpp, "createWithOverrides")
        // The `createWithOverrides` HostFunction is registered by the aggregate bridge
        // (app-side), not by the per-module bridge; the module only emits its definition.
        assertContains(bridgeCpp, "RdmaVtable")
        assertContains(bridgeCpp, "GetFieldID")
        assertContains(bridgeCpp, "\"__vtable\"")
        assertContains(bridgeCpp, "SetLongField")
        assertContains(bridgeCpp, "getPropertyNames")
        assertContains(bridgeCpp, "make_shared")
    }

    @Test
    fun `override survives in JS-side call`() {
        val classes = listOf(personInfo)
        val cppFiles = generateCpp(classes)
        val bridgeCpp = cppFiles["RdmaBridge.cpp"] ?: error("Bridge not generated")
        assertContains(bridgeCpp, "new RdmaVtable")
        assertContains(bridgeCpp, "getPropertyNames")
        assertContains(bridgeCpp, "asFunction")
    }

    @Test
    fun `wrapUserObject dispatches to createXWrapper by cached class`() {
        val classes = listOf(personInfo, vampierInfo)
        val cppFiles = generateCpp(classes)
        val bridgeCpp = cppFiles["RdmaBridge.cpp"] ?: error("Bridge not generated")

        assertContains(bridgeCpp, "jsi::Value wrapUserObject")
        // Exact-class dispatch against the cached class refs — no Class.getName / string compare.
        assertContains(bridgeCpp, "env->IsSameObject(objClass, g_rdmaCache.${id("Person")}_cache.clazz)")
        assertContains(bridgeCpp, "result = create${id("Person")}Wrapper(rt, jvm, env->NewGlobalRef(obj))")
        assertContains(bridgeCpp, "env->IsSameObject(objClass, g_rdmaCache.${id("VeryOldVampier")}_cache.clazz)")
        assertContains(bridgeCpp, "result = create${id("VeryOldVampier")}Wrapper(rt, jvm, env->NewGlobalRef(obj))")
        assertFalse(bridgeCpp.contains("FindClass(\"java/lang/Class\")"), "wrapUserObject must not look classes up by name")
    }

    @Test
    fun `List property getter wraps via createListHandle`() {
        val holder = RdmaClassInfo(
            packageName = "com.example.kernel", className = "Holder",
            qualifiedName = "com.example.kernel.Holder",
            constructors = listOf(ConstructorInfo(emptyList())),
            methods = emptyList(),
            properties = listOf(
                PropertyInfo("items", "kotlin.collections.List", false, isList = true, listElementType = "com.example.kernel.Person"),
            ),
        )
        val cppFiles = generateCpp(listOf(holder, personInfo))
        val holderCpp = cppFiles["RdmaProxy_0.cpp"] ?: error("Holder C++ not generated")

        assertContains(holderCpp, "createListHandle")
        assertContains(holderCpp, "getter_items")
    }

    @Test
    fun `List constructor param materializes JS array`() {
        val wrapper = RdmaClassInfo(
            packageName = "com.example.kernel", className = "Wrapper",
            qualifiedName = "com.example.kernel.Wrapper",
            constructors = listOf(ConstructorInfo(listOf(
                ParameterInfo("items", "kotlin.collections.List", isList = true, listElementType = "com.example.kernel.Person"),
            ))),
            methods = emptyList(),
            properties = emptyList(),
        )
        val cppFiles = generateCpp(listOf(wrapper, personInfo))
        val wrapperCpp = cppFiles["RdmaProxy_1.cpp"] ?: error("Wrapper C++ not generated")

        assertContains(wrapperCpp, "materializeArray")
        assertContains(wrapperCpp, "arg_items")
    }

    @Test
    fun `Map property getter wraps via createMapHandle`() {
        val holder = RdmaClassInfo(
            packageName = "com.example.kernel", className = "HeaderHolder",
            qualifiedName = "com.example.kernel.HeaderHolder",
            constructors = listOf(ConstructorInfo(emptyList())),
            methods = emptyList(),
            properties = listOf(
                PropertyInfo("headers", "kotlin.collections.Map", false, isMap = true, mapKeyType = "kotlin.String", mapValueType = "kotlin.String"),
            ),
        )
        val cppFiles = generateCpp(listOf(holder, personInfo))
        val holderCpp = cppFiles["RdmaProxy_0.cpp"] ?: error("HeaderHolder C++ not generated")

        assertContains(holderCpp, "createMapHandle")
        assertContains(holderCpp, "getter_headers")
    }

    @Test
    fun `Map constructor param materializes JS map`() {
        val wrapper = RdmaClassInfo(
            packageName = "com.example.kernel", className = "MapWrapper",
            qualifiedName = "com.example.kernel.MapWrapper",
            constructors = listOf(ConstructorInfo(listOf(
                ParameterInfo("headers", "kotlin.collections.Map", isMap = true, mapKeyType = "kotlin.String", mapValueType = "kotlin.String"),
            ))),
            methods = emptyList(),
            properties = emptyList(),
        )
        val cppFiles = generateCpp(listOf(wrapper, personInfo))
        val wrapperCpp = cppFiles["RdmaProxy_0.cpp"] ?: error("MapWrapper C++ not generated")

        assertContains(wrapperCpp, "materializeMap")
        assertContains(wrapperCpp, "arg_headers")
    }

    private fun generateCpp(classes: List<RdmaClassInfo>): Map<String, String> {
        val files = mutableMapOf<String, ByteArrayOutputStream>()
        CppGenerator { fileName, _ ->
            ByteArrayOutputStream().also { files[fileName] = it }
        }.generate(classes)
        return files.mapValues { it.value.use { it.toString("UTF-8") } }
    }
}
