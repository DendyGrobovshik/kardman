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
import io.github.dendygrobovshik.kardman.types.RdmaFunctionInfo
import io.github.dendygrobovshik.kardman.types.RdmaManifest
import io.github.dendygrobovshik.kardman.types.RdmaParameterInfo
import io.github.dendygrobovshik.kardman.types.RdmaType
import io.github.dendygrobovshik.kardman.types.RdmaTypeRef
import kotlinx.serialization.json.Json
import org.junit.Test
import java.io.ByteArrayOutputStream
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RdmaTypeValidatorTest {

    @Test
    fun `primitives and RDMA refs are valid`() {
        val type = RdmaTypeRef(
            RdmaType.FunctionType(
                listOf(RdmaTypeRef(RdmaType.Ref("com.example.kernel.Person"))),
                RdmaTypeRef(RdmaType.UnitType),
            )
        )
        assertTrue(RdmaTypeValidator.validate(type) { it == "com.example.kernel.Person" }.isEmpty())
    }

    @Test
    fun `non-RDMA type is rejected`() {
        val type = RdmaTypeRef(RdmaType.Ref("com.example.kernel.NotRDMA"))
        val errors = RdmaTypeValidator.validate(type) { it == "com.example.kernel.Person" }
        assertEquals(1, errors.size)
        assertContains(errors[0], "NotRDMA")
    }

    @Test
    fun `map type validates key and value recursively`() {
        val type = RdmaTypeRef(RdmaType.MapType(
            RdmaTypeRef(RdmaType.Primitive("kotlin.String")),
            RdmaTypeRef(RdmaType.ListType(RdmaTypeRef(RdmaType.Ref("com.example.kernel.Person")))),
        ))
        assertTrue(RdmaTypeValidator.validate(type) { it == "com.example.kernel.Person" }.isEmpty())
    }

    @Test
    fun `map with non-RDMA value is rejected`() {
        val type = RdmaTypeRef(RdmaType.MapType(
            RdmaTypeRef(RdmaType.Primitive("kotlin.String")),
            RdmaTypeRef(RdmaType.Ref("com.example.Unknown")),
        ))
        val errors = RdmaTypeValidator.validate(type) { it == "com.example.kernel.Person" }
        assertEquals(1, errors.size)
        assertContains(errors[0], "com.example.Unknown")
    }

    @Test
    fun `non-RDMA type inside function parameter is rejected`() {
        val fn = RdmaFunctionInfo(
            name = "foo",
            qualifiedName = "com.example.kernel.foo",
            facadeClass = "com.example.kernel.Kt",
            composable = false,
            parameters = listOf(RdmaParameterInfo("x", RdmaTypeRef(RdmaType.Ref("com.example.Unknown")))),
            returnType = RdmaTypeRef(RdmaType.UnitType),
        )
        val errors = RdmaTypeValidator.validateFunction(fn) { it == "com.example.kernel.Person" }
        assertTrue(errors.isNotEmpty())
        assertContains(errors[0], "com.example.Unknown")
    }

    @Test
    fun `valid function produces no errors`() {
        val fn = RdmaFunctionInfo(
            name = "forEach",
            qualifiedName = "com.example.kernel.forEach",
            facadeClass = "com.example.kernel.WidgetsKt",
            composable = false,
            parameters = listOf(
                RdmaParameterInfo("items", RdmaTypeRef(RdmaType.ListType(RdmaTypeRef(RdmaType.Ref("com.example.kernel.Person"))))),
                RdmaParameterInfo("action", RdmaTypeRef(RdmaType.FunctionType(
                    listOf(RdmaTypeRef(RdmaType.Ref("com.example.kernel.Person"))),
                    RdmaTypeRef(RdmaType.UnitType),
                ))),
            ),
            returnType = RdmaTypeRef(RdmaType.UnitType),
        )
        assertTrue(RdmaTypeValidator.validateFunction(fn) { it == "com.example.kernel.Person" }.isEmpty())
    }

    @Test
    fun `class members with RDMA and nested lists are valid`() {
        val cls = RdmaClassInfo(
            packageName = "com.example.kernel", className = "Box",
            qualifiedName = "com.example.kernel.Box",
            constructors = listOf(ConstructorInfo(listOf(
                ParameterInfo("items", "kotlin.collections.List", isList = true, listElementType = "list:kotlin.Int"),
            ))),
            methods = listOf(MethodInfo(
                name = "tags",
                returnType = "kotlin.collections.List",
                parameters = emptyList(),
                isList = true,
                listElementType = "com.example.kernel.Person",
            )),
            properties = listOf(PropertyInfo("names", "kotlin.collections.List", false, isList = true, listElementType = "kotlin.String")),
        )
        val errors = RdmaTypeValidator.validateClass(cls) { it == "com.example.kernel.Person" }
        assertTrue(errors.isEmpty(), errors.joinToString("\n"))
    }

    @Test
    fun `class member with non-RDMA type is rejected`() {
        val cls = RdmaClassInfo(
            packageName = "com.example.kernel", className = "Box",
            qualifiedName = "com.example.kernel.Box",
            constructors = listOf(ConstructorInfo(listOf(ParameterInfo("x", "com.example.Unknown")))),
            methods = emptyList(),
            properties = emptyList(),
        )
        val errors = RdmaTypeValidator.validateClass(cls) { it == "com.example.kernel.Person" }
        assertTrue(errors.isNotEmpty())
        assertContains(errors[0], "com.example.Unknown")
    }

    @Test
    fun `open suspend method is rejected`() {
        val cls = RdmaClassInfo(
            packageName = "com.example.kernel", className = "Svc",
            qualifiedName = "com.example.kernel.Svc",
            constructors = emptyList(),
            methods = listOf(MethodInfo("fetch", "kotlin.String", emptyList(), isOpen = true, isSuspend = true)),
            properties = emptyList(),
        )
        val errors = RdmaTypeValidator.validateClass(cls) { it == "com.example.kernel.Person" }
        assertTrue(errors.isNotEmpty())
        assertContains(errors[0], "not supported")
    }

    @Test
    fun `non-open suspend method is accepted`() {
        val cls = RdmaClassInfo(
            packageName = "com.example.kernel", className = "Svc",
            qualifiedName = "com.example.kernel.Svc",
            constructors = emptyList(),
            methods = listOf(MethodInfo("fetch", "kotlin.String", emptyList(), isSuspend = true)),
            properties = emptyList(),
        )
        val errors = RdmaTypeValidator.validateClass(cls) { it == "com.example.kernel.Person" }
        assertTrue(errors.isEmpty(), errors.joinToString("\n"))
    }
}

class RdmaFunctionCodegenTest {

    private fun id(name: String) = RdmaBridgeNames.nativeId("com.example.kernel", name)

    private fun person() = RdmaClassInfo(
        packageName = "com.example.kernel", className = "Person",
        qualifiedName = "com.example.kernel.Person",
        constructors = listOf(ConstructorInfo(listOf(ParameterInfo("name", "kotlin.String")))),
        methods = emptyList(),
        properties = listOf(PropertyInfo("name", "kotlin.String", false))
    )

    private fun forEachFn() = RdmaFunctionInfo(
        name = "forEach",
        qualifiedName = "com.example.kernel.forEach",
        facadeClass = "com.example.kernel.WidgetsKt",
        composable = false,
        parameters = listOf(
            RdmaParameterInfo("items", RdmaTypeRef(RdmaType.ListType(RdmaTypeRef(RdmaType.Ref("com.example.kernel.Person"))))),
            RdmaParameterInfo("action", RdmaTypeRef(RdmaType.FunctionType(
                listOf(RdmaTypeRef(RdmaType.Ref("com.example.kernel.Person"))),
                RdmaTypeRef(RdmaType.UnitType),
            ))),
        ),
        returnType = RdmaTypeRef(RdmaType.UnitType),
    )

    private fun generate(classInfos: List<RdmaClassInfo>, functions: List<RdmaFunctionInfo>): Map<String, String> {
        val files = mutableMapOf<String, ByteArrayOutputStream>()
        CppGenerator { fileName, _ ->
            ByteArrayOutputStream().also { files[fileName] = it }
        }.generate(classInfos, functions)
        return files.mapValues { it.value.use { it.toString("UTF-8") } }
    }

    @Test
    fun `generates JNI cache entries for functions`() {
        val generated = generate(listOf(person()), listOf(forEachFn()))
        val cacheH = generated["RdmaJniCache.h"] ?: error("missing cache header")
        assertContains(cacheH, "fn_${id("forEach")}_clazz")
        assertContains(cacheH, "fn_${id("forEach")}_method")

        val cacheCpp = generated["RdmaJniCache.cpp"] ?: error("missing cache cpp")
        assertContains(cacheCpp, "GetStaticMethodID")
        assertContains(cacheCpp, "com/example/kernel/WidgetsKt")
    }

    @Test
    fun `generates host function for a top-level function`() {
        val generated = generate(listOf(person()), listOf(forEachFn()))
        val bridge = generated["RdmaBridge.cpp"] ?: error("missing bridge")
        assertContains(bridge, "rdma_fn_${id("forEach")}")
        assertContains(bridge, """PropNameID::forAscii(rt, "forEach")""")
        assertContains(bridge, "CallStaticVoidMethod")
    }

    @Test
    fun `lambda parameter wraps into RdmaFunction of matching arity`() {
        val generated = generate(listOf(person()), listOf(forEachFn()))
        val bridge = generated["RdmaBridge.cpp"] ?: error("missing bridge")
        assertContains(bridge, "createRdmaFunction(env, 1, id_action)")
    }

    @Test
    fun `function returning RDMA ref wraps result`() {
        val fn = RdmaFunctionInfo(
            name = "first",
            qualifiedName = "com.example.kernel.first",
            facadeClass = "com.example.kernel.WidgetsKt",
            composable = false,
            parameters = emptyList(),
            returnType = RdmaTypeRef(RdmaType.Ref("com.example.kernel.Person")),
        )
        val generated = generate(listOf(person()), listOf(fn))
        val bridge = generated["RdmaBridge.cpp"] ?: error("missing bridge")
        assertContains(bridge, "create${id("Person")}Wrapper")
        assertContains(bridge, "NewGlobalRef")
    }

    @Test
    fun `nested list param and return use recursive element type`() {
        val nested = RdmaTypeRef(RdmaType.ListType(RdmaTypeRef(RdmaType.ListType(RdmaTypeRef(RdmaType.Primitive("kotlin.Int"))))))
        val fn = RdmaFunctionInfo(
            name = "echoNested",
            qualifiedName = "com.example.kernel.echoNested",
            facadeClass = "com.example.kernel.WidgetsKt",
            composable = false,
            parameters = listOf(RdmaParameterInfo("items", nested)),
            returnType = nested,
        )
        val generated = generate(listOf(person()), listOf(fn))
        val bridge = generated["RdmaBridge.cpp"] ?: error("missing bridge")
        assertContains(bridge, """materializeArray(env, r, jvm, listObj_items, "list:kotlin.Int")""")
        assertContains(bridge, """createListHandle(r, jvm, globalRet, "list:kotlin.Int")""")
    }

    @Test
    fun `composable functions are not codegen'd`() {
        val fn = RdmaFunctionInfo(
            name = "Text",
            qualifiedName = "com.example.kernel.Text",
            facadeClass = "com.example.kernel.WidgetsKt",
            composable = true,
            parameters = emptyList(),
            returnType = RdmaTypeRef(RdmaType.UnitType),
        )
        val generated = generate(listOf(person()), listOf(fn))
        val bridge = generated["RdmaBridge.cpp"] ?: error("missing bridge")
        assertTrue(!bridge.contains("rdma_fn_${id("Text")}"))
    }

    @Test
    fun `map param and return use key and value types`() {
        val mapType = RdmaTypeRef(RdmaType.MapType(
            RdmaTypeRef(RdmaType.Primitive("kotlin.String")),
            RdmaTypeRef(RdmaType.ListType(RdmaTypeRef(RdmaType.Primitive("kotlin.Int")))),
        ))
        val fn = RdmaFunctionInfo(
            name = "echoMap",
            qualifiedName = "com.example.kernel.echoMap",
            facadeClass = "com.example.kernel.WidgetsKt",
            composable = false,
            parameters = listOf(RdmaParameterInfo("headers", mapType)),
            returnType = mapType,
        )
        val generated = generate(listOf(person()), listOf(fn))
        val bridge = generated["RdmaBridge.cpp"] ?: error("missing bridge")
        assertContains(bridge, """materializeMap(env, r, jvm, mapObj_headers, "kotlin.String", "list:kotlin.Int")""")
        assertContains(bridge, """createMapHandle(r, jvm, globalRet, "kotlin.String", "list:kotlin.Int")""")
    }
}

class RdmaManifestSerializationTest {

    @Test
    fun `manifest round-trips through kotlinx`() {
        val manifest = RdmaManifest(
            classes = listOf(RdmaClassInfo(
                packageName = "com.example.kernel", className = "Person",
                qualifiedName = "com.example.kernel.Person",
                constructors = listOf(ConstructorInfo(listOf(ParameterInfo("name", "kotlin.String")))),
                methods = emptyList(), properties = emptyList(),
            )),
            functions = listOf(
                RdmaFunctionInfo(
                    name = "Text",
                    qualifiedName = "com.example.kernel.Text",
                    facadeClass = "com.example.kernel.WidgetsKt",
                    composable = true,
                    parameters = emptyList(),
                    returnType = RdmaTypeRef(RdmaType.UnitType),
                ),
                RdmaFunctionInfo(
                    name = "forEach",
                    qualifiedName = "com.example.kernel.forEach",
                    facadeClass = "com.example.kernel.WidgetsKt",
                    composable = false,
                    parameters = listOf(
                        RdmaParameterInfo("items", RdmaTypeRef(RdmaType.ListType(RdmaTypeRef(RdmaType.Ref("com.example.kernel.Person"))))),
                        RdmaParameterInfo("action", RdmaTypeRef(RdmaType.FunctionType(
                            listOf(RdmaTypeRef(RdmaType.Ref("com.example.kernel.Person"))),
                            RdmaTypeRef(RdmaType.UnitType),
                        ))),
                    ),
                    returnType = RdmaTypeRef(RdmaType.UnitType),
                ),
            ),
        )

        val json = Json.encodeToString(RdmaManifest.serializer(), manifest)
        val decoded = Json.decodeFromString(RdmaManifest.serializer(), json)

        assertEquals(manifest, decoded)
        assertContains(json, "Person")
        assertContains(json, "forEach")
        assertContains(json, "\"kind\":\"function\"")
    }

    @Test
    fun `rdma type tree round-trips`() {
        val type = RdmaTypeRef(
            RdmaType.FunctionType(
                listOf(RdmaTypeRef(RdmaType.ListType(RdmaTypeRef(RdmaType.Primitive("kotlin.String"))))),
                RdmaTypeRef(RdmaType.Ref("com.example.kernel.Person")),
            )
        )
        val json = Json.encodeToString(RdmaTypeRef.serializer(), type)
        val decoded = Json.decodeFromString(RdmaTypeRef.serializer(), json)
        assertEquals(type, decoded)
    }

    @Test
    fun `map type round-trips`() {
        val type = RdmaTypeRef(RdmaType.MapType(
            RdmaTypeRef(RdmaType.Primitive("kotlin.Int")),
            RdmaTypeRef(RdmaType.ListType(RdmaTypeRef(RdmaType.Ref("com.example.kernel.Person")))),
        ))
        val json = Json.encodeToString(RdmaTypeRef.serializer(), type)
        val decoded = Json.decodeFromString(RdmaTypeRef.serializer(), json)
        assertEquals(type, decoded)
        assertContains(json, "\"kind\":\"map\"")
    }

    @Test
    fun `suspend flags round-trip`() {
        val manifest = RdmaManifest(
            classes = listOf(RdmaClassInfo(
                packageName = "com.example.kernel", className = "Svc",
                qualifiedName = "com.example.kernel.Svc",
                constructors = emptyList(),
                methods = listOf(MethodInfo("fetch", "kotlin.String", emptyList(), isSuspend = true)),
                properties = emptyList(),
            )),
            functions = listOf(RdmaFunctionInfo(
                name = "computeSum",
                qualifiedName = "com.example.kernel.computeSum",
                facadeClass = "com.example.kernel.SuspendDemoKt",
                composable = false,
                parameters = emptyList(),
                returnType = RdmaTypeRef(RdmaType.Primitive("kotlin.Int")),
                suspend = true,
            )),
        )

        val json = Json.encodeToString(RdmaManifest.serializer(), manifest)
        val decoded = Json.decodeFromString(RdmaManifest.serializer(), json)

        assertEquals(manifest, decoded)
        assertContains(json, "\"suspend\":true")
        assertContains(json, "\"isSuspend\":true")
    }
}
