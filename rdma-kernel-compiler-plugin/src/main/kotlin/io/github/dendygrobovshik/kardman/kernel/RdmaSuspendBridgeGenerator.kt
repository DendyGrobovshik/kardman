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

import io.github.dendygrobovshik.kardman.types.MethodInfo
import io.github.dendygrobovshik.kardman.types.ParameterInfo
import io.github.dendygrobovshik.kardman.types.RdmaClassInfo
import io.github.dendygrobovshik.kardman.types.RdmaFunctionInfo
import io.github.dendygrobovshik.kardman.types.RdmaType
import io.github.dendygrobovshik.kardman.types.RdmaTypeRef
import java.io.OutputStream

/**
 * Generates the JVM-side async bridge wrappers for `@RDMA suspend` functions and
 * methods. Each wrapper launches the suspend body on the framework scope and
 * completes through `RdmaSuspend.completeResult`/`completeError`.
 *
 * The wrappers are top-level functions in one generated JVM facade per module
 * so the generated C++ glue has a single class to resolve for `GetStaticMethodID`.
 */
class RdmaSuspendBridgeGenerator(
    private val kernelPackage: String,
    private val moduleId: String = "",
    private val output: (String, String) -> OutputStream,
) {

    fun generate(classInfos: List<RdmaClassInfo>, functions: List<RdmaFunctionInfo>) {
        val ids = JniEntryIds(classInfos, functions)
        val suspendFunctions = functions.filter { it.suspend && !it.composable }
        val suspendMethods = classInfos.flatMap { cls ->
            cls.methods.filter { it.isSuspend }.map { cls to it }
        }
        val wrappers = buildList {
            suspendFunctions.forEach { add(it.kotlinPackage to wrapperForFunction(it, ids.function(it))) }
            suspendMethods.forEach { (cls, method) -> add(cls.packageName to wrapperForMethod(cls, method, ids.method(cls, method))) }
        }
        val facade = "RdmaSuspendBridge" + if (moduleId.isEmpty()) "" else "_$moduleId"
        writeJniFacade(output, facade, jniWrapperPackage(kernelPackage, moduleId), wrappers, listOf("io.github.dendygrobovshik.kardman.runtime.RdmaSuspend"))
    }

    private fun wrapperForFunction(fn: RdmaFunctionInfo, wrapper: String): String {
        val hasDefaults = fn.parameters.any { it.hasDefault }
        val declParams = buildList {
            add("completionId: Long")
            fn.parameters.forEachIndexed { i, p -> add("${RdmaDefaultSupport.raw(i)}: ${RdmaDefaultSupport.jvmRawType(renderType(p.type), RdmaDefaultSupport.nullablePlaceholder(p))}") }
            if (hasDefaults) add("mask: Int")
        }
        val resolutions = StringBuilder()
        fn.parameters.forEachIndexed { i, p ->
            val d = p.defaultValue
            val resolved = if (p.hasDefault && d != null) {
                "if (${RdmaDefaultSupport.omitted(i)}) (${RdmaDefaultSupport.rewriteThis(d)}) else ${RdmaDefaultSupport.jvmValue(i, RdmaDefaultSupport.nullablePlaceholder(p))}"
            } else {
                RdmaDefaultSupport.jvmValue(i, RdmaDefaultSupport.nullablePlaceholder(p))
            }
            resolutions.append("        val ${p.name} = $resolved\n")
        }
        val callArgs = fn.parameters.joinToString(", ") { it.name }
        val body = tryCatchBlock("${fn.qualifiedName}($callArgs)")
        return "fun $wrapper(${declParams.joinToString(", ")}) {\n    RdmaSuspend.launch(completionId) {\n$resolutions$body    }\n}\n"
    }

    private fun wrapperForMethod(cls: RdmaClassInfo, m: MethodInfo, wrapper: String): String {
        val hasDefaults = m.parameters.any { it.hasDefault }
        val declParams = buildList {
            add("completionId: Long")
            add("self: ${cls.qualifiedName}")
            m.parameters.forEachIndexed { i, p -> add("${RdmaDefaultSupport.raw(i)}: ${RdmaDefaultSupport.jvmRawType(renderParamType(p), RdmaDefaultSupport.nullablePlaceholder(p))}") }
            if (hasDefaults) add("mask: Int")
        }
        val resolutions = StringBuilder()
        m.parameters.forEachIndexed { i, p ->
            val d = p.defaultValue
            val resolved = if (p.hasDefault && d != null) {
                "if (${RdmaDefaultSupport.omitted(i)}) (${RdmaDefaultSupport.rewriteThis(d)}) else ${RdmaDefaultSupport.jvmValue(i, RdmaDefaultSupport.nullablePlaceholder(p))}"
            } else {
                RdmaDefaultSupport.jvmValue(i, RdmaDefaultSupport.nullablePlaceholder(p))
            }
            resolutions.append("        val ${p.name} = $resolved\n")
        }
        val callArgs = m.parameters.joinToString(", ") { it.name }
        val body = tryCatchBlock("self.${m.name}($callArgs)")
        return "fun $wrapper(${declParams.joinToString(", ")}) {\n    RdmaSuspend.launch(completionId) {\n$resolutions$body    }\n}\n"
    }

    private fun tryCatchBlock(call: String): String =
        "        try { RdmaSuspend.completeResult(completionId, $call) }\n" +
            "        catch (t: Throwable) { RdmaSuspend.completeError(completionId, t) }\n"

}

private fun renderType(t: RdmaTypeRef): String {
    val base = when (val ty = t.type) {
        is RdmaType.Primitive -> simpleType(ty.fqn)
        is RdmaType.Ref -> ty.fqn
        is RdmaType.ListType -> "List<${renderType(ty.element)}>"
        is RdmaType.MapType -> "Map<${renderType(ty.key)}, ${renderType(ty.value)}>"
        is RdmaType.FunctionType -> return if (t.nullable) "(${renderFunctionType(ty)})?" else renderFunctionType(ty)
        is RdmaType.UnitType -> "Unit"
    }
    return if (t.nullable) "$base?" else base
}

private fun renderFunctionType(t: RdmaType.FunctionType): String {
    val params = t.parameters.joinToString(", ") { renderType(it) }
    return "($params) -> ${renderType(t.returnType)}"
}

private fun renderParamType(p: ParameterInfo): String {
    p.functionType?.let { return renderType(it) }
    val base = when {
        p.isList -> "List<${renderDescriptor(p.listElementType ?: "kotlin.Any")}>"
        p.isMap -> {
            val (k, v) = splitMapDescriptor(p.mapKeyType, p.mapValueType)
            "Map<${renderDescriptor(k)}, ${renderDescriptor(v)}>"
        }
        else -> simpleType(p.type)
    }
    return if (p.nullable) "$base?" else base
}

private fun splitMapDescriptor(key: String?, value: String?): Pair<String, String> =
    (key ?: "kotlin.Any") to (value ?: "kotlin.Any")

private fun renderDescriptor(d: String): String = when {
    d.startsWith("list:") -> "List<${renderDescriptor(d.removePrefix("list:"))}>"
    d.startsWith("map:") -> {
        val rest = d.removePrefix("map:")
        val (k, v) = splitDescriptor(rest)
        "Map<${renderDescriptor(k)}, ${renderDescriptor(v)}>"
    }
    else -> simpleType(d)
}

// Splits `key:value` where each part is itself a (possibly nested) descriptor.
private fun splitDescriptor(s: String): Pair<String, String> {
    if (s.startsWith("list:")) {
        val (elem, rest) = splitDescriptor(s.removePrefix("list:"))
        return "list:$elem" to rest
    }
    if (s.startsWith("map:")) {
        val (key, rest1) = splitDescriptor(s.removePrefix("map:"))
        val (value, rest2) = splitDescriptor(rest1)
        return "map:$key:$value" to rest2
    }
    val idx = s.indexOf(':')
    return if (idx < 0) s to "" else s.substring(0, idx) to s.substring(idx + 1)
}

private fun simpleType(fqn: String): String = when (fqn) {
    "kotlin.Int" -> "Int"
    "kotlin.Long" -> "Long"
    "kotlin.Float" -> "Float"
    "kotlin.Double" -> "Double"
    "kotlin.Boolean" -> "Boolean"
    "kotlin.String" -> "String"
    "kotlin.Unit" -> "Unit"
    else -> fqn
}
