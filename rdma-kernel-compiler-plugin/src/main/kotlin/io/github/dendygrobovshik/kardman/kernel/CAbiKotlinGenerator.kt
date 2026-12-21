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
import io.github.dendygrobovshik.kardman.types.PropertyInfo
import io.github.dendygrobovshik.kardman.types.RdmaClassAbi
import io.github.dendygrobovshik.kardman.types.RdmaClassInfo
import io.github.dendygrobovshik.kardman.types.RdmaEnumInfo
import io.github.dendygrobovshik.kardman.types.RdmaFunctionInfo
import io.github.dendygrobovshik.kardman.types.RdmaType
import io.github.dendygrobovshik.kardman.types.RdmaTypeRef
import io.github.dendygrobovshik.kardman.types.StaticInfo
import java.io.BufferedWriter
import java.io.OutputStream

/**
 * Generates the Kotlin/Native C-ABI bridge for a kernel module: the C-compatible
 * functions the iOS C++ proxies call (via the function-pointer registry) instead
 * of JNI.
 *
 * Every object crosses as a StableRef handle (`COpaquePointer`); primitives cross
 * by value; a `String` crosses as a `const char*` (`CPointer<ByteVar>?`); a lambda
 * crosses as a block id (`Long`) and is wrapped into the concrete Kotlin function
 * type inline. The `rdma_..._typeIdOf` entry powers `wrapAny` (integer type
 * registry instead of `Class.getName`).
 *
 * All generated functions are registered in the C++ function-pointer registry via
 * `@EagerInitialization` + `staticCFunction` (replacing the former `@CName` symbol
 * linkage).
 */
class CAbiKotlinGenerator(
    private val moduleId: String,
    private val kernelPackage: String,
    private val output: (String, String) -> OutputStream,
) {
    private val fileSuffix: String = if (moduleId.isEmpty()) "" else "_$moduleId"

    // A class-member type carries its kind explicitly (List/Map + element/key/value types).
    private data class MemberType(
        val type: String,
        val isList: Boolean = false,
        val listElementType: String? = null,
        val isMap: Boolean = false,
        val mapKeyType: String? = null,
        val mapValueType: String? = null,
        val nullable: Boolean = false,
    )

    private lateinit var names: CAbi.Names

    fun generate(classInfos: List<RdmaClassInfo>, functions: List<RdmaFunctionInfo>, enums: List<RdmaEnumInfo> = emptyList()) {
        val plainFunctions = functions.filter { !it.composable }
        names = CAbi.Names(moduleId, classInfos, plainFunctions, enums)
        // A module with only widgets (or nothing) still gets its bridge: the app aggregates every module.
        enumFqns = enums.map { it.qualifiedName }.toSet()
        extraRegistryKeys.clear()

        val registered = mutableListOf<String>()
        val out = output("RdmaCAbi$fileSuffix.kt", "RdmaCAbi$fileSuffix.kt").bufferedWriter()
        out.write("""@file:Suppress("FunctionName", "unused", "UNUSED_PARAMETER", "UNCHECKED_CAST")
@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class, kotlin.ExperimentalStdlibApi::class)

package $kernelPackage

import io.github.dendygrobovshik.kardman.runtime.RdmaSuspend
import io.github.dendygrobovshik.kardman.runtime.rdmaCaptureError
import io.github.dendygrobovshik.kardman.runtime.rdmaRegisterFunction
import io.github.dendygrobovshik.kardman.runtime.rdmaBoundaryCStr
import io.github.dendygrobovshik.kardman.runtime.rdmaStringToCStr
import kotlin.native.EagerInitialization
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.toLong

private fun <T : Any> T.handle(): COpaquePointer = StableRef.create(this).asCPointer()

private fun <T : Any> COpaquePointer.obj(): T = asStableRef<Any>().get() as T

""")
        for (info in classInfos.filter { it.nativeReplacement }) {
            val shell = names.symbol("shell", info.qualifiedName)
            val block = names.symbol("classBlock", info.qualifiedName)
            val args = info.constructors.single().parameters.joinToString { parameter ->
                when {
                    parameter.nullable -> "null"
                    parameter.type == "kotlin.String" -> "\"\""
                    parameter.type == "kotlin.Boolean" -> "false"
                    parameter.type == "kotlin.Float" -> "0f"
                    parameter.type == "kotlin.Double" -> "0.0"
                    else -> "0"
                }
            }
            out.write("""
fun $shell(id: Long): COpaquePointer? =
    rdmaCaptureError(null) { $kernelPackage.rdma_classShell(id) { ${info.qualifiedName}($args) }.handle() }
fun $block(handle: COpaquePointer): Long =
    $kernelPackage.rdma_classBlock(handle.obj<Any>())

""")
            registered += shell
            registered += block
        }
        for (info in classInfos) {
            writeCtor(out, info, registered)
            for (method in info.methods) {
                if (method.isSuspend) writeSuspendMethod(out, info, method, registered)
                else writeMethod(out, info, method, registered)
            }
            for (prop in info.properties) writeProperty(out, info, prop, registered)
            for (static in info.statics) writeStatic(out, info, static, registered)
            for (method in info.staticMethods) writeStaticMethod(out, info, method, registered)
            writeVtableSetter(out, info, registered)
        }
        for (fn in plainFunctions) {
            if (fn.suspend) writeSuspendFunction(out, fn, registered)
            else writeFunction(out, fn, registered)
        }
        writeEnumMembers(out, enums, registered)
        writeTypeIdOf(out, classInfos, registered)
        writeRegistration(out, registered)
        out.close()
    }

    private var enumFqns: Set<String> = emptySet()
    // Extra registry aliases (lookup key -> generated symbol), e.g. the
    // `rdma_enum_valueOf:<fqn>` keys the generic runtime resolves by descriptor.
    private val extraRegistryKeys = mutableListOf<Pair<String, String>>()

    private fun isEnumType(typeName: String): Boolean = typeName in enumFqns

    // --------------------------------------------------------------- helpers

    private fun kotlinType(m: MemberType): String = when {
        m.isList -> if (m.nullable) "COpaquePointer?" else "COpaquePointer"
        m.isMap -> if (m.nullable) "COpaquePointer?" else "COpaquePointer"
        m.type.startsWith("kotlin.Function") -> "Long"
        m.type == "kotlin.String" || isEnumType(m.type) -> "CPointer<ByteVar>?"
        CAbi.isPrimitive(m.type) || CAbi.isVoid(m.type) -> CAbi.forMemberType(m.type).kotlinType
        else -> if (m.nullable) "COpaquePointer?" else "COpaquePointer"
    }

    // Return types for handle-returning members are always nullable: the error path
    // passes `null` as the rdmaCaptureError default, and the C++ side rethrows via
    // checkKotlinError before dereferencing the (null) handle.
    private fun kotlinReturnType(m: MemberType): String = when {
        m.isList -> "COpaquePointer?"
        m.isMap -> "COpaquePointer?"
        // A kernel lambda handed to the plugin crosses as a handle; C++ wraps it as a JS function.
        m.type.startsWith("kotlin.Function") -> "COpaquePointer?"
        m.type == "kotlin.String" || isEnumType(m.type) -> "CPointer<ByteVar>?"
        CAbi.isPrimitive(m.type) || CAbi.isVoid(m.type) -> CAbi.forMemberType(m.type).kotlinType
        else -> "COpaquePointer?"
    }

    private fun fromC(expr: String, m: MemberType): String {
        if (m.isList) {
            val elem = descriptorKotlinType(m.listElementType ?: "kotlin.Any")
            return if (m.nullable) "$expr?.obj<List<$elem>>()" else "$expr.obj<List<$elem>>()"
        }
        if (m.isMap) {
            val key = descriptorKotlinType(m.mapKeyType ?: "kotlin.Any")
            val value = descriptorKotlinType(m.mapValueType ?: "kotlin.Any")
            return if (m.nullable) "$expr?.obj<Map<$key, $value>>()" else "$expr.obj<Map<$key, $value>>()"
        }
        return when {
            m.type == "kotlin.String" -> if (m.nullable) "$expr?.toKString()" else "$expr?.toKString() ?: \"\""
            // Enum params cross as name strings; validate/materialize via `valueOf`.
            isEnumType(m.type) -> "${m.type}.valueOf($expr?.toKString() ?: \"\")"
            CAbi.isPrimitive(m.type) || CAbi.isVoid(m.type) -> expr
            m.type.startsWith("kotlin.Function") -> expr
            else -> if (m.nullable) "$expr?.obj<${m.type}>()" else "$expr.obj<${m.type}>()"
        }
    }

    // Renders a recursive element descriptor (`list:list:kotlin.Int`,
    // `map:kotlin.String:list:kotlin.Int`) back into a Kotlin type
    // (`List<List<Int>>`, `Map<String, List<Int>>`).
    private fun descriptorKotlinType(descriptor: String): String =
        when {
            descriptor.startsWith("list:") ->
                "List<${descriptorKotlinType(descriptor.removePrefix("list:"))}>"
            descriptor.startsWith("map:") -> {
                val (key, value) = splitMapDescriptor(descriptor.removePrefix("map:"))
                "Map<${descriptorKotlinType(key)}, ${descriptorKotlinType(value)}>"
            }
            else -> descriptor
        }

    // Splits the front descriptor off [s]; returns (front, remainder). Mirrors the
    // validator's splitDescriptor: a descriptor is a leaf FQN, `list:<elem>`, or
    // `map:<key>:<value>`.
    private fun splitMapDescriptor(s: String): Pair<String, String> {
        if (s.startsWith("list:")) {
            val (elem, rest) = splitMapDescriptor(s.removePrefix("list:"))
            return "list:$elem" to rest
        }
        if (s.startsWith("map:")) {
            val (key, rest1) = splitMapDescriptor(s.removePrefix("map:"))
            val (value, rest2) = splitMapDescriptor(rest1)
            return "map:$key:$value" to rest2
        }
        val idx = s.indexOf(':')
        return if (idx < 0) s to "" else s.substring(0, idx) to s.substring(idx + 1)
    }

    private fun toC(expr: String, m: MemberType): String = when {
        m.isList -> if (m.nullable) "$expr?.handle()" else "$expr.handle()"
        m.isMap -> if (m.nullable) "$expr?.handle()" else "$expr.handle()"
        m.type == "kotlin.String" -> if (m.nullable) "$expr?.let { rdmaBoundaryCStr(it) }" else "rdmaBoundaryCStr($expr)"
        // Enum returns cross as their name string.
        isEnumType(m.type) -> "rdmaStringToCStr(($expr).name)"
        CAbi.isPrimitive(m.type) || CAbi.isVoid(m.type) -> expr
        m.type.startsWith("kotlin.Function") -> if (m.nullable) "$expr?.handle()" else "$expr.handle()"
        else -> if (m.nullable) "$expr?.handle()" else "$expr.handle()"
    }

    private fun defaultForC(m: MemberType): String = when {
        m.isList || m.isMap || m.type == "kotlin.String" || isEnumType(m.type) -> "null"
        m.type == "kotlin.Int" -> "0"
        m.type == "kotlin.Long" -> "0L"
        m.type == "kotlin.Boolean" -> "false"
        m.type == "kotlin.Double" -> "0.0"
        m.type == "kotlin.Float" -> "0.0f"
        else -> "null"
    }

    // --------------------------------------------------------------- classes

    private fun writeCtor(out: BufferedWriter, info: RdmaClassInfo, registered: MutableList<String>) {
        for (ctor in info.constructors) {
            val name = names.symbol("ctor", info.qualifiedName)
            val hasDefaults = ctor.parameters.any { it.hasDefault }
            val params = buildString {
                append(ctor.parameters.mapIndexed { i, p -> "${RdmaDefaultSupport.raw(i)}: ${kotlinType(p.toMemberType())}" }.joinToString(", "))
                if (hasDefaults) {
                    if (ctor.parameters.isNotEmpty()) append(", ")
                    append("mask: Int")
                }
            }
            val resolutions = StringBuilder()
            ctor.parameters.forEachIndexed { i, p ->
                memberLambdaDecl(p, RdmaDefaultSupport.raw(i))?.let { resolutions.append(it) }
                val converted = memberParamFromC(p, RdmaDefaultSupport.raw(i))
                val d = p.defaultValue
                val resolved = if (p.hasDefault && d != null) {
                    "if (${RdmaDefaultSupport.omitted(i)}) (${RdmaDefaultSupport.rewriteThis(d)}) else $converted"
                } else {
                    converted
                }
                resolutions.append("    val ${p.name} = $resolved\n")
            }
            val args = ctor.parameters.joinToString(", ") { it.name }
            out.write("""
fun $name($params): COpaquePointer {
$resolutions    return ${info.qualifiedName}($args).handle()
}
""")
            registered += name
        }
    }

    /**
     * A lambda parameter of a method or constructor arrives as a block id: wrap it into the
     * Kotlin function type, holding the block (runtime_rework §4) with its parameter
     * descriptors (§4.5). Id 0 (null/absent) → null.
     */
    private fun memberLambdaDecl(p: ParameterInfo, raw: String): String? = lambdaDecl(p.functionType, raw)

    private fun lambdaDecl(functionType: RdmaTypeRef?, raw: String): String? {
        val ty = functionType?.type as? RdmaType.FunctionType ?: return null
        val fnType = functionParamKotlinFnType(ty)
        return "    val ${raw}_fn: ($fnType)? = if ($raw == 0L) null else ${blockLambda(ty, raw)}\n"
    }

    private fun memberParamFromC(p: ParameterInfo, raw: String): String =
        if (p.functionType != null) (if (p.functionType!!.nullable) "${raw}_fn" else "${raw}_fn!!") else fromC(raw, p.toMemberType())

    private fun writeMethod(out: BufferedWriter, info: RdmaClassInfo, method: MethodInfo, registered: MutableList<String>) {
        val retM = MemberType(method.returnType, method.isList, method.listElementType, method.isMap, method.mapKeyType, method.mapValueType, method.nullableReturn)
        val name = names.symbol("method", info.qualifiedName, method.name)
        val hasDefaults = method.parameters.any { it.hasDefault }
        val params = buildList {
            add("handle: COpaquePointer")
            method.parameters.forEachIndexed { i, p -> add("${RdmaDefaultSupport.raw(i)}: ${kotlinType(p.toMemberType())}") }
            if (hasDefaults) add("mask: Int")
        }.joinToString(", ")
        val resolutions = StringBuilder()
        resolutions.append("    val self = handle.obj<${info.qualifiedName}>()\n")
        method.parameters.forEachIndexed { i, p ->
            memberLambdaDecl(p, RdmaDefaultSupport.raw(i))?.let { resolutions.append(it) }
            val converted = memberParamFromC(p, RdmaDefaultSupport.raw(i))
            val d = p.defaultValue
            val resolved = if (p.hasDefault && d != null) {
                "if (${RdmaDefaultSupport.omitted(i)}) (${RdmaDefaultSupport.rewriteThis(d)}) else $converted"
            } else {
                converted
            }
            resolutions.append("    val ${p.name} = $resolved\n")
        }
        val args = method.parameters.joinToString(", ") { it.name }
        val call = "self.${method.name}($args)"
        val body = if (CAbi.isVoid(method.returnType)) {
            "$resolutions    rdmaCaptureError(Unit) {\n        $call\n    }\n"
        } else {
            "$resolutions    return rdmaCaptureError(${defaultForC(retM)}) { ${toC(call, retM)} }\n"
        }
        out.write("""
fun $name($params): ${kotlinReturnType(retM)} {
$body}
""")
        registered += name
    }

    private fun writeProperty(out: BufferedWriter, info: RdmaClassInfo, prop: PropertyInfo, registered: MutableList<String>) {
        val m = MemberType(prop.type, prop.isList, prop.listElementType, prop.isMap, prop.mapKeyType, prop.mapValueType, prop.nullable)
        val call = "handle.obj<${info.qualifiedName}>().${prop.name}"
        val getterName = names.symbol("get", info.qualifiedName, prop.name)
        out.write("""
fun $getterName(handle: COpaquePointer): ${kotlinReturnType(m)} {
    return rdmaCaptureError(${defaultForC(m)}) { ${toC(call, m)} }
}
""")
        registered += getterName
        if (prop.isMutable) {
            val setterName = names.symbol("set", info.qualifiedName, prop.name)
            // A lambda-typed property receives the plugin's block id and holds it as a Kotlin lambda.
            val lambda = lambdaDecl(prop.functionType, "value")
            val assigned = if (lambda == null) fromC("value", m) else if (prop.nullable) "value_fn" else "value_fn!!"
            out.write("""
fun $setterName(handle: COpaquePointer, value: ${kotlinType(m)}) {
${lambda ?: ""}    rdmaCaptureError(Unit) { handle.obj<${info.qualifiedName}>().${prop.name} = $assigned }
}
""")
            registered += setterName
        }
    }

    private fun writeStatic(out: BufferedWriter, info: RdmaClassInfo, static: StaticInfo, registered: MutableList<String>) {
        val m = MemberType(static.type, nullable = static.nullable)
        val call = "${info.qualifiedName}.${static.name}"
        val name = names.symbol("static", info.qualifiedName, static.name)
        out.write("""
fun $name(): ${kotlinReturnType(m)} {
    return rdmaCaptureError(${defaultForC(m)}) { ${toC(call, m)} }
}
""")
        registered += name
    }

    private fun writeStaticMethod(out: BufferedWriter, info: RdmaClassInfo, method: MethodInfo, registered: MutableList<String>) {
        val m = MemberType(
            method.returnType, method.isList, method.listElementType, method.isMap,
            method.mapKeyType, method.mapValueType, method.nullableReturn,
        )
        val call = "${info.qualifiedName}.${method.name}()"
        val name = names.symbol("static", info.qualifiedName, method.name)
        if (method.returnType == "kotlin.Unit" && !method.isList && !method.isMap) {
            out.write("""
fun $name() {
    rdmaCaptureError(Unit) { $call }
}
""")
        } else {
            out.write("""
fun $name(): ${kotlinReturnType(m)} {
    return rdmaCaptureError(${defaultForC(m)}) { ${toC(call, m)} }
}
""")
        }
        registered += name
    }

    private fun writeVtableSetter(out: BufferedWriter, info: RdmaClassInfo, registered: MutableList<String>) {
        val name = names.symbol("vt", info.qualifiedName)
        out.write("""
fun $name(handle: COpaquePointer, vtable: COpaquePointer) {
    io.github.dendygrobovshik.kardman.runtime.rdmaVtableSet(handle.obj<Any>(), vtable.toLong())
}
""")
        registered += name
    }

    // -------------------------------------------------------------- functions

    private fun functionParamKotlinType(t: RdmaTypeRef): String = when (val ty = t.type) {
        is RdmaType.UnitType -> "Unit"
        is RdmaType.Primitive -> if (ty.fqn == "kotlin.String") "CPointer<ByteVar>?" else CAbi.forMemberType(ty.fqn).kotlinType
        is RdmaType.Ref -> if (isEnumType(ty.fqn)) "CPointer<ByteVar>?" else "COpaquePointer?"
        is RdmaType.ListType -> "COpaquePointer?"
        is RdmaType.MapType -> "COpaquePointer?"
        is RdmaType.FunctionType -> "Long"
    }

    private fun functionReturnKotlinType(t: RdmaTypeRef): String = when (val ty = t.type) {
        is RdmaType.UnitType -> "Unit"
        is RdmaType.Primitive -> if (ty.fqn == "kotlin.String") "CPointer<ByteVar>?" else CAbi.forMemberType(ty.fqn).kotlinType
        is RdmaType.Ref -> if (isEnumType(ty.fqn)) "CPointer<ByteVar>?" else "COpaquePointer?"
        is RdmaType.ListType -> "COpaquePointer?"
        is RdmaType.MapType -> "COpaquePointer?"
        is RdmaType.FunctionType -> "COpaquePointer?"
    }

    private fun functionParamFromC(p: io.github.dendygrobovshik.kardman.types.RdmaParameterInfo, raw: String): String = when (val ty = p.type.type) {
        is RdmaType.UnitType -> raw
        is RdmaType.Primitive -> if (ty.fqn == "kotlin.String") (if (p.type.nullable) "$raw?.toKString()" else "$raw?.toKString() ?: \"\"") else raw
        is RdmaType.Ref -> when {
            isEnumType(ty.fqn) -> "${ty.fqn}.valueOf($raw?.toKString() ?: \"\")"
            p.type.nullable -> "$raw?.obj<${ty.fqn}>()"
            else -> "$raw!!.obj<${ty.fqn}>()"
        }
        is RdmaType.ListType -> if (p.type.nullable) "$raw?.obj<List<${listElemKotlin(ty)}>>()" else "$raw!!.obj<List<${listElemKotlin(ty)}>>()"
        is RdmaType.MapType -> if (p.type.nullable) "$raw?.obj<Map<${rdmaTypeKotlin(ty.key.type)}, ${rdmaTypeKotlin(ty.value.type)}>>()" else "$raw!!.obj<Map<${rdmaTypeKotlin(ty.key.type)}, ${rdmaTypeKotlin(ty.value.type)}>>()"
        is RdmaType.FunctionType -> if (p.type.nullable) "${raw}_fn" else "${raw}_fn!!"
    }

    private fun functionReturnToC(t: RdmaTypeRef, expr: String): String = when (val ty = t.type) {
        is RdmaType.UnitType -> ""
        is RdmaType.Primitive -> if (ty.fqn == "kotlin.String") (if (t.nullable) "$expr?.let { rdmaBoundaryCStr(it) }" else "rdmaBoundaryCStr($expr)") else expr
        is RdmaType.Ref -> if (isEnumType(ty.fqn)) "rdmaStringToCStr(($expr).name)" else "$expr.handle()"
        is RdmaType.ListType -> "$expr.handle()"
        is RdmaType.MapType -> "$expr.handle()"
        is RdmaType.FunctionType -> "$expr.handle()"
    }

    private fun rdmaTypeKotlin(t: RdmaType): String = when (t) {
        is RdmaType.Primitive -> CAbi.forMemberType(t.fqn).kotlinType
        is RdmaType.Ref -> t.fqn
        is RdmaType.ListType -> "List<${rdmaTypeKotlin(t.element.type)}>"
        is RdmaType.MapType -> "Map<${rdmaTypeKotlin(t.key.type)}, ${rdmaTypeKotlin(t.value.type)}>"
        is RdmaType.FunctionType -> "kotlin.Function${t.parameters.size}"
        is RdmaType.UnitType -> "Unit"
    }

    private fun listElemKotlin(t: RdmaType.ListType): String = rdmaTypeKotlin(t.element.type)

    private fun functionDefault(t: RdmaTypeRef): String = when (val ty = t.type) {
        is RdmaType.UnitType -> "Unit"
        is RdmaType.Primitive -> when (ty.fqn) {
            "kotlin.String" -> "null"
            "kotlin.Int" -> "0"
            "kotlin.Long" -> "0L"
            "kotlin.Boolean" -> "false"
            "kotlin.Double" -> "0.0"
            "kotlin.Float" -> "0.0f"
            else -> "null"
        }
        is RdmaType.Ref -> if (isEnumType(ty.fqn)) "null" else "null"
        else -> "null"
    }

    private fun functionParamKotlinFnType(t: RdmaType.FunctionType): String = buildString {
        append("(")
        append(t.parameters.joinToString(", ") { p -> refKotlin(p) })
        append(") -> ")
        append(refKotlin(t.returnType))
    }

    private fun refKotlin(t: RdmaTypeRef): String = when (val ty = t.type) {
        is RdmaType.FunctionType -> "(" + functionParamKotlinFnType(ty) + ")" + (if (t.nullable) "?" else "")
        else -> rdmaTypeKotlin(ty) + (if (t.nullable && ty !is RdmaType.UnitType) "?" else "")
    }

    /**
     * The Kotlin lambda that calls plugin block [rawId]: an `RdmaFunctionN` holding the block.
     * Without a result it posts the call (fire-and-forget); with one it waits for the value
     * on the Hermes thread (routed like a hotfix slot).
     */
    private fun blockLambda(ty: RdmaType.FunctionType, rawId: String): String {
        val n = ty.parameters.size
        require(n <= 3) { "lambda with $n parameters cannot cross (at most 3)" }
        val typeArgs = (ty.parameters.map { refKotlin(it) } + refKotlin(ty.returnType)).joinToString(", ")
        val pd = RdmaCallbackDescs.joined(ty.parameters)
        val rd = RdmaCallbackDescs.of(ty.returnType).let { if (it == "kotlin.Unit") "" else it }
        return "io.github.dendygrobovshik.kardman.runtime.RdmaFunction$n<$typeArgs>($rawId, \"$pd\", \"$rd\")"
    }

    private fun writeFunction(out: BufferedWriter, fn: RdmaFunctionInfo, registered: MutableList<String>) {
        val name = names.symbol("fn", fn.qualifiedName)
        val hasDefaults = fn.parameters.any { it.hasDefault }
        val params = buildString {
            append(fn.parameters.mapIndexed { i, p -> "${RdmaDefaultSupport.raw(i)}: ${functionParamKotlinType(p.type)}" }.joinToString(", "))
            if (hasDefaults) {
                if (fn.parameters.isNotEmpty()) append(", ")
                append("mask: Int")
            }
        }

        val lambdaDecls = fn.parameters.mapIndexedNotNull { i, p ->
            lambdaDecl(p.type, RdmaDefaultSupport.raw(i))
        }.joinToString("")

        val resolutions = StringBuilder()
        fn.parameters.forEachIndexed { i, p ->
            val converted = functionParamFromC(p, RdmaDefaultSupport.raw(i))
            val d = p.defaultValue
            val resolved = if (p.hasDefault && d != null) {
                "if (${RdmaDefaultSupport.omitted(i)}) (${RdmaDefaultSupport.rewriteThis(d)}) else $converted"
            } else {
                converted
            }
            resolutions.append("    val ${p.name} = $resolved\n")
        }
        val retK = functionReturnKotlinType(fn.returnType)
        val args = fn.parameters.joinToString(", ") { it.name }
        val invokeCall = "${fn.qualifiedName}" + (if (args.isEmpty()) "()" else "($args)")
        val body = if (fn.returnType.type is RdmaType.UnitType) {
            "$lambdaDecls$resolutions    rdmaCaptureError(Unit) { $invokeCall }\n"
        } else {
            "$lambdaDecls$resolutions    return rdmaCaptureError(${functionDefault(fn.returnType)}) { ${functionReturnToC(fn.returnType, invokeCall)} }\n"
        }
        out.write("""
fun $name($params): $retK {
$body}
""")
        registered += name
    }

    // -------------------------------------------------------------- suspend

    private fun writeSuspendFunction(out: BufferedWriter, fn: RdmaFunctionInfo, registered: MutableList<String>) {
        val name = names.symbol("async", fn.qualifiedName)
        val hasDefaults = fn.parameters.any { it.hasDefault }
        val declParams = buildList {
            add("completionId: Long")
            fn.parameters.forEachIndexed { i, p -> add("${RdmaDefaultSupport.raw(i)}: ${functionParamKotlinType(p.type)}") }
            if (hasDefaults) add("mask: Int")
        }
        val lambdaDecls = fn.parameters.mapIndexedNotNull { i, p ->
            lambdaDecl(p.type, RdmaDefaultSupport.raw(i))
        }.joinToString("")

        val resolutions = StringBuilder()
        fn.parameters.forEachIndexed { i, p ->
            val converted = functionParamFromC(p, RdmaDefaultSupport.raw(i))
            val d = p.defaultValue
            val resolved = if (p.hasDefault && d != null) {
                "if (${RdmaDefaultSupport.omitted(i)}) (${RdmaDefaultSupport.rewriteThis(d)}) else $converted"
            } else {
                converted
            }
            resolutions.append("        val ${p.name} = $resolved\n")
        }
        val args = fn.parameters.joinToString(", ") { it.name }
        val call = "${fn.qualifiedName}($args)"
        // Enum results cross back as their name string.
        val result = if ((fn.returnType.type as? RdmaType.Ref)?.let { isEnumType(it.fqn) } == true) "($call).name" else call
        out.write(suspendBody(name, declParams, lambdaDecls.toString() + resolutions, result))
        registered += name
    }

    /**
     * The body of a `suspend` bridge. The C arguments — UTF-8 strings, StableRef handles — are
     * valid only while the C call runs, and the coroutine starts later on another thread, so
     * they are converted first, synchronously; the coroutine captures only Kotlin values. A
     * failed conversion completes the call with the error instead of escaping into C.
     */
    private fun suspendBody(name: String, declParams: List<String>, conversions: String, result: String): String = """
fun $name(${declParams.joinToString(", ")}) {
    val call: suspend () -> Any? = try {
$conversions        val c: suspend () -> Any? = { $result }
        c
    } catch (t: Throwable) {
        RdmaSuspend.completeError(completionId, t)
        return
    }
    RdmaSuspend.launch(completionId) {
        try { RdmaSuspend.completeResult(completionId, call()) }
        catch (t: Throwable) { RdmaSuspend.completeError(completionId, t) }
    }
}
"""

    private fun writeSuspendMethod(out: BufferedWriter, info: RdmaClassInfo, method: MethodInfo, registered: MutableList<String>) {
        val name = names.symbol("asyncMethod", info.qualifiedName, method.name)
        val hasDefaults = method.parameters.any { it.hasDefault }
        val declParams = buildList {
            add("completionId: Long")
            add("receiver: COpaquePointer")
            method.parameters.forEachIndexed { i, p -> add("${RdmaDefaultSupport.raw(i)}: ${kotlinType(p.toMemberType())}") }
            if (hasDefaults) add("mask: Int")
        }
        val resolutions = StringBuilder()
        resolutions.append("        val self = receiver.obj<${info.qualifiedName}>()\n")
        method.parameters.forEachIndexed { i, p ->
            val converted = fromC(RdmaDefaultSupport.raw(i), p.toMemberType())
            val d = p.defaultValue
            val resolved = if (p.hasDefault && d != null) {
                "if (${RdmaDefaultSupport.omitted(i)}) (${RdmaDefaultSupport.rewriteThis(d)}) else $converted"
            } else {
                converted
            }
            resolutions.append("        val ${p.name} = $resolved\n")
        }
        val args = method.parameters.joinToString(", ") { it.name }
        val call = "self.${method.name}($args)"
        val result = if (method.returnType in enumFqns) "($call).name" else call
        out.write(suspendBody(name, declParams, resolutions.toString(), result))
        registered += name
    }

    /**
     * Kotlin/Native enum member bridges exposed through the function-pointer registry:
     * `<Enum>_ordinal(entryName)` and `<Enum>_valueOf(entryName)`. Both validate through
     * `valueOf`, so an invalid name surfaces as a kernel-side error. The
     * `<Enum>_valueOfHandle(entryName)` bridge additionally rebuilds the ENTRY as an
     * owned StableRef handle — the generic C-ABI runtime pulls it up by the channel's
     * type descriptor (`rdma_enumValueOfHandle`, docs/design/type_descriptors.md) to
     * marshal `@RDMA` enum state values and collection elements on iOS. It is
     * registered both under its symbol and under the canonical
     * `rdma_enum_valueOf:<fqn>` lookup key.
     */
    private fun writeEnumMembers(out: BufferedWriter, enums: List<RdmaEnumInfo>, registered: MutableList<String>) {
        for (e in enums) {
            val fqn = e.qualifiedName
            val ordinalName = names.symbol("ordinal", e.qualifiedName)
            val valueOfName = names.symbol("valueOf", e.qualifiedName)
            val valueOfHandleName = names.symbol("enumHandle", e.qualifiedName)
            out.write("""
fun $ordinalName(entryName: CPointer<ByteVar>?): Int {
    return rdmaCaptureError(0) { $fqn.valueOf(entryName?.toKString() ?: "").ordinal }
}

fun $valueOfName(entryName: CPointer<ByteVar>?): CPointer<ByteVar>? {
    return rdmaCaptureError(null) { rdmaStringToCStr($fqn.valueOf(entryName?.toKString() ?: "").name) }
}

fun $valueOfHandleName(entryName: CPointer<ByteVar>?): COpaquePointer? {
    return rdmaCaptureError(null) { $fqn.valueOf(entryName?.toKString() ?: "").handle() }
}

""")
            registered += ordinalName
            registered += valueOfName
            registered += valueOfHandleName
            extraRegistryKeys += "rdma_enum_valueOf:$fqn" to valueOfHandleName
        }
    }

    private fun writeTypeIdOf(out: BufferedWriter, infos: List<RdmaClassInfo>, registered: MutableList<String>) {
        val name = CAbi.typeIdOf(moduleId)
        val branches = infos.mapIndexed { i, info ->
            "        is ${info.qualifiedName} -> $i"
        }.joinToString("\n")
        out.write("""
fun $name(handle: COpaquePointer): Int {
    return when (handle.obj<Any>()) {
$branches
        else -> -1
    }
}
""")
        registered += name
    }

    private fun writeRegistration(out: BufferedWriter, registered: List<String>) {
        if (registered.isEmpty()) return
        val calls = (registered.map { it to it } + extraRegistryKeys).joinToString("\n") { (key, symbol) ->
            "    rdmaRegisterFunction(\"$key\", staticCFunction(::$symbol))"
        }
        out.write("""
@EagerInitialization
private val _rdma_${moduleId.ifEmpty { "default" }}_register = run {
$calls
    Unit
}
""")
    }

    private fun ParameterInfo.toMemberType() =
        MemberType(type, isList, listElementType, isMap, mapKeyType, mapValueType, nullable)
}
