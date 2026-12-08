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
import io.github.dendygrobovshik.kardman.types.RdmaFunctionInfo
import io.github.dendygrobovshik.kardman.types.RdmaType
import io.github.dendygrobovshik.kardman.types.RdmaTypeRef
import io.github.dendygrobovshik.kardman.types.widgetWireIndex
import io.github.dendygrobovshik.kardman.types.widgetWireName
import java.io.OutputStream

/**
 * C-ABI variant of [RdmaWidgetGenerator] for the iOS backend. Emits:
 *  - `RdmaWidgetEntries_<mod>_<index>.kt` — the C-compatible widget entry STUBS (the body is
 *    injected as IR by [CAbiWidgetIrGenerator]), non-restartable source trampolines,
 *    and the `@EagerInitialization` + `staticCFunction` registration;
 *  - `RdmaWidgetBridge_<mod>.h/cpp` — JSI `HostFunction`s that call the entry through
 *    the function-pointer registry (no composer/changed crossing) inside `rdmaCallUi`.
 *
 * The entry forwards raw parameters and the optional default mask into its source trampoline.
 * Defaults and block wrappers are resolved there, inside the active composition. In particular,
 * callbacks/content use the existing remembered runtime wrappers, just as on Android.
 */
class CAbiWidgetGenerator(
    private val cppOutput: (String, String) -> OutputStream,
    private val kotlinOutput: (String, String) -> OutputStream,
    kernelPackage: String = "com.example.kernel",
    private val moduleId: String = "",
) {

    private val widgetEntriesPackage = "$kernelPackage.rdma"
    private val fileSuffix: String = if (moduleId.isEmpty()) "" else "_$moduleId"
    private val entriesFileBase = "RdmaWidgetEntries$fileSuffix"
    private val nsOpen: String = if (moduleId.isEmpty()) "" else "namespace $moduleId {\n"
    private val nsClose: String = if (moduleId.isEmpty()) "" else "} // namespace $moduleId\n"

    private sealed class Param {
        abstract val name: String
        abstract val hasDefault: Boolean
        abstract val defaultValue: String?

        data class Value(override val name: String, val jvmType: String, override val hasDefault: Boolean = false, override val defaultValue: String? = null, val nullable: Boolean = false) : Param() {
            /** A `String?`: crosses as a null C string for `null`. */
            val nullableString: Boolean get() = nullable && jvmType == "kotlin.String"
        }
        data class Boxed(override val name: String, val type: RdmaTypeRef, override val hasDefault: Boolean, override val defaultValue: String?) : Param()
        data class Ref(override val name: String, val fqn: String, val nullable: Boolean, override val hasDefault: Boolean = false, override val defaultValue: String? = null) : Param()
        data class Content(override val name: String, val arity: Int, override val hasDefault: Boolean = false, override val defaultValue: String? = null) : Param()
        data class Callback(override val name: String, val arity: Int, val paramTypes: List<RdmaTypeRef>, override val hasDefault: Boolean = false, override val defaultValue: String? = null) : Param()
        data class ListVal(override val name: String, val elemType: RdmaTypeRef, override val hasDefault: Boolean = false, override val defaultValue: String? = null) : Param()
        data class ListHandle(override val name: String, val arity: Int, override val hasDefault: Boolean = false, override val defaultValue: String? = null) : Param()

        val idName: String get() = when (this) {
            is Content -> name + "Id"
            is Callback -> name + "Id"
            else -> name
        }
    }

    private fun simpleName(fqn: String): String = fqn.substringAfterLast('.')

    fun generate(widgets: List<RdmaFunctionInfo>) {
        for ((index, group) in widgets.groupBy { it.facadeClass }.values.withIndex()) {
            generateKotlinEntries(index, group)
        }
        generateCppHeader(widgets)
        generateCpp(widgets)
    }

    private fun classify(fn: RdmaFunctionInfo): List<Param> = fn.parameters.map { p ->
        val fnType = p.type.type as? RdmaType.FunctionType
        val listType = p.type.type as? RdmaType.ListType
        when {
            fnType != null && p.composable -> Param.Content(p.name, fnType.parameters.size, p.hasDefault, p.defaultValue)
            fnType != null -> Param.Callback(p.name, fnType.parameters.size, fnType.parameters, p.hasDefault, p.defaultValue)
            listType != null -> {
                val elem = listType.element
                if (elem.type is RdmaType.FunctionType) Param.ListHandle(p.name, (elem.type as RdmaType.FunctionType).parameters.size, p.hasDefault, p.defaultValue)
                else Param.ListVal(p.name, elem, p.hasDefault, p.defaultValue)
            }
            p.type.type is RdmaType.Ref ->
                Param.Ref(p.name, (p.type.type as RdmaType.Ref).fqn, p.type.nullable, p.hasDefault, p.defaultValue)
            p.type.type is RdmaType.MapType ||
                p.type.nullable && p.type.type is RdmaType.Primitive && valueFqn(p.type.type) != "kotlin.String" ->
                Param.Boxed(p.name, p.type, p.hasDefault, p.defaultValue)
            else -> Param.Value(p.name, valueFqn(p.type.type), p.hasDefault, p.defaultValue, p.type.nullable)
        }
    }

    private fun valueFqn(t: RdmaType): String = when (t) {
        is RdmaType.Primitive -> t.fqn
        is RdmaType.Ref -> t.fqn
        else -> "kotlin.Any"
    }

    private fun changedIntCount(paramCount: Int): Int =
        if (paramCount == 0) 1 else (paramCount + 9) / 10

    private fun changedCallArgs(paramCount: Int): String =
        (0 until changedIntCount(paramCount)).joinToString(", ") { "0" }

    private fun kotlinType(jvmType: String): String = when (jvmType) {
        "kotlin.String" -> "String"
        "kotlin.Int" -> "Int"
        "kotlin.Long" -> "Long"
        "kotlin.Boolean" -> "Boolean"
        "kotlin.Double" -> "Double"
        "kotlin.Float" -> "Float"
        "kotlin.Unit" -> "Unit"
        else -> "Any?"
    }

    private fun refKotlinType(t: RdmaTypeRef): String = when (val ty = t.type) {
        is RdmaType.Primitive -> kotlinType(ty.fqn)
        is RdmaType.Ref -> ty.fqn
        is RdmaType.ListType -> "List<${refKotlinType(ty.element)}>"
        is RdmaType.MapType -> "Map<${refKotlinType(ty.key)}, ${refKotlinType(ty.value)}>"
        is RdmaType.FunctionType -> "kotlin.Function${ty.parameters.size}"
        is RdmaType.UnitType -> "Unit"
    }

    // ---------------------------------------------------------- Kotlin entries

    private fun generateKotlinEntries(index: Int, widgets: List<RdmaFunctionInfo>) {
        val fileName = "${entriesFileBase}_$index.kt"
        val out = kotlinOutput(fileName, fileName).bufferedWriter()
        out.write("""@file:Suppress("FunctionName", "unused")
@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class, kotlin.ExperimentalStdlibApi::class)

package $widgetEntriesPackage

import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import io.github.dendygrobovshik.kardman.runtime.rdmaRememberContent0
import io.github.dendygrobovshik.kardman.runtime.rdmaRememberContent1
import io.github.dendygrobovshik.kardman.runtime.rdmaRememberCallback0
import io.github.dendygrobovshik.kardman.runtime.rdmaRememberCallback1
import io.github.dendygrobovshik.kardman.runtime.rdmaRememberCallback2
import io.github.dendygrobovshik.kardman.runtime.rdmaRememberCallback3
import io.github.dendygrobovshik.kardman.runtime.rdmaRememberCallbackList
import io.github.dendygrobovshik.kardman.runtime.rdmaRegisterFunction
import io.github.dendygrobovshik.kardman.runtime.rdmaToKString
import kotlin.native.EagerInitialization
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString

""")
        // Defaults use the original package scope; types in the generated signatures use FQNs.
        val pkg = widgets.first().kotlinPackage
        if (pkg.isNotEmpty()) out.write("import $pkg.*\n")
        val refFqns = widgets
            .flatMap { classify(it) }
            .flatMap { p ->
                when (p) {
                    is Param.Ref -> listOf(p.fqn)
                    is Param.Callback -> p.paramTypes.flatMap { t ->
                        when (val ty = t.type) {
                            is RdmaType.Ref -> listOf(ty.fqn)
                            else -> emptyList()
                        }
                    }
                    is Param.ListVal -> when (val ty = p.elemType.type) {
                        is RdmaType.Ref -> listOf(ty.fqn)
                        else -> emptyList()
                    }
                    else -> emptyList()
                }
            }
            .distinct()
            .sorted()
        for (refs in refFqns.groupBy(::simpleName).values) {
            if (refs.size == 1) out.write("import ${refs.single()}\n")
        }
        out.write("\n")
        out.write("private fun <T : Any> COpaquePointer.obj(): T = asStableRef<Any>().get() as T\n\n")
        for (fn in widgets) {
            out.write(stub(fn))
            out.write(trampoline(fn))
        }
        out.write(registration(index, widgets))
        out.close()
    }

    private fun stub(fn: RdmaFunctionInfo): String {
        val params = classify(fn)
        val signature = rawSignature(params)
        val result = if (fn.returnType.type is RdmaType.UnitType) "" else ": COpaquePointer?"
        val body = if (fn.returnType.type is RdmaType.UnitType) "" else "return null"
        return "fun ${CAbi.widget(moduleId, fn)}($signature)$result {\n    $body\n}\n"
    }

    private fun rawSignature(params: List<Param>): String = (params.mapIndexed { i, p ->
        "${RdmaDefaultSupport.raw(i)}: ${cParamKotlinType(p)}"
    } + if (params.any { it.hasDefault }) listOf("mask: Int") else emptyList()).joinToString(", ")

    /** Resolve ids inside the composition, using the same remembered wrappers as Android. */
    private fun trampoline(fn: RdmaFunctionInfo): String = buildString {
        val params = classify(fn)
        appendLine("@Composable")
        appendLine("@NonRestartableComposable")
        appendLine("fun ${CAbi.widget(moduleId, fn)}_widget(${rawSignature(params)}): ${RdmaComposablePolyfills.type(fn.returnType)} {")
        val indices = if (fn.receiverClass == null) params.indices.toList() else listOf(params.lastIndex) + (0 until params.lastIndex)
        for (i in indices) {
            val p = params[i]
            val raw = RdmaDefaultSupport.raw(i)
            val converted = when (p) {
                is Param.Content -> when (p.arity) {
                    0 -> "rdmaRememberContent0($raw)"
                    1 -> "rdmaRememberContent1($raw)"
                    else -> error("Content lambda arity ${p.arity} is not supported (only 0 or 1)")
                }
                is Param.Callback -> if (p.arity == 0) "rdmaRememberCallback0($raw)" else {
                    require(p.arity <= 3) { "Callback arity ${p.arity} is not supported (at most 3)" }
                    "rdmaRememberCallback${p.arity}<${p.paramTypes.joinToString { refKotlinType(it) }}>($raw, \"${RdmaCallbackDescs.joined(p.paramTypes)}\")"
                }
                is Param.ListHandle -> {
                    require(p.arity == 0) { "List callback arity ${p.arity} is not supported (only 0)" }
                    "rdmaRememberCallbackList($raw.obj<List<Long>>())"
                }
                is Param.ListVal -> "$raw.obj<List<${refKotlinType(p.elemType)}>>()"
                else -> convertExpr(p, raw)
            }
            val default = p.defaultValue?.let(fn::widgetDefault)
            // Definite assignment preserves the expected type of a composable default lambda.
            appendLine("    val ${p.name}: ${resolvedType(p)}")
            if (p.hasDefault && default != null) {
                appendLine("    if (${RdmaDefaultSupport.omitted(i)}) {")
                appendLine("        ${p.name} = ($default)")
                appendLine("    } else {")
                appendLine("        ${p.name} = $converted")
                appendLine("    }")
            } else appendLine("    ${p.name} = $converted")
        }
        val arguments = if (fn.receiverClass == null) params else params.dropLast(1)
        appendLine("    return ${fn.widgetTarget}(${arguments.joinToString { "${it.name} = ${it.name}" }})")
        appendLine("}")
    }

    private fun resolvedType(p: Param): String = when (p) {
        is Param.Value -> kotlinType(p.jvmType) + if (p.nullableString) "?" else ""
        is Param.Boxed -> RdmaComposablePolyfills.type(p.type)
        is Param.Ref -> "${p.fqn}${if (p.nullable) "?" else ""}"
        is Param.Content -> if (p.arity == 0) "@Composable () -> Unit" else "@Composable (Int) -> Unit"
        is Param.Callback -> if (p.arity == 0) "() -> Unit"
        else "(" + p.paramTypes.joinToString(", ") { refKotlinType(it) } + ") -> Unit"
        is Param.ListVal -> "List<${refKotlinType(p.elemType)}>"
        is Param.ListHandle -> "List<() -> Unit>"
    }

    private fun convertExpr(p: Param, raw: String): String = when (p) {
        is Param.Value -> when {
            p.nullableString -> "$raw?.toKString()"
            p.jvmType == "kotlin.String" -> "rdmaToKString($raw)"
            else -> raw
        }
        is Param.Boxed -> {
            val valueType = RdmaComposablePolyfills.type(p.type.copy(nullable = false))
            if (p.type.nullable) "$raw?.obj<$valueType>()" else "$raw!!.obj<$valueType>()"
        }
        is Param.Ref -> "$raw.obj<${p.fqn}>()"
        else -> error("Function/list arguments are resolved in the composition")
    }

    private fun registration(index: Int, widgets: List<RdmaFunctionInfo>): String {
        if (widgets.isEmpty()) return ""
        val calls = widgets.joinToString("\n") { fn ->
            val cName = CAbi.widget(moduleId, fn)
            "    rdmaRegisterFunction(\"$cName\", staticCFunction(::$cName))"
        }
        return "\n@EagerInitialization\nprivate val _rdma_widgets_register_$index = run {\n$calls\n    Unit\n}\n"
    }

    private fun cParamSig(p: Param): String = "${p.idName}: ${cParamKotlinType(p)}"

    private fun cParamKotlinType(p: Param): String = when (p) {
        is Param.Value -> when (p.jvmType) {
            "kotlin.String" -> "CPointer<ByteVar>?"
            else -> kotlinType(p.jvmType)
        }
        is Param.Boxed -> "COpaquePointer?"
        is Param.Ref -> "COpaquePointer"
        is Param.Content, is Param.Callback -> "Long"
        is Param.ListVal, is Param.ListHandle -> "COpaquePointer"
    }

    private fun cParamTypeOnly(p: Param): String = when (p) {
        is Param.Value -> when (p.jvmType) {
            "kotlin.String" -> "const char*"
            "kotlin.Int" -> "int32_t"
            "kotlin.Long" -> "int64_t"
            "kotlin.Boolean" -> "bool"
            "kotlin.Double", "kotlin.Float" -> "double"
            else -> "void*"
        }
        is Param.Boxed -> "void*"
        is Param.Ref -> "void*"
        is Param.Content, is Param.Callback -> "int64_t"
        is Param.ListVal, is Param.ListHandle -> "void*"
    }

    private fun cParamType(p: Param): String = "${cParamTypeOnly(p)} ${p.idName}"

    private fun cWrapper(fn: RdmaFunctionInfo): String {
        val params = classify(fn)
        val hasDefaults = params.any { it.hasDefault }
        val cName = CAbi.widget(moduleId, fn)
        val decl = params.joinToString(", ") { cParamType(it) } +
            (if (hasDefaults) (if (params.isNotEmpty()) ", " else "") + "int32_t mask" else "")
        val types = params.joinToString(", ") { cParamTypeOnly(it) } +
            (if (hasDefaults) (if (params.isNotEmpty()) ", " else "") + "int32_t" else "")
        val args = params.joinToString(", ") { it.idName } +
            (if (hasDefaults) (if (params.isNotEmpty()) ", " else "") + "mask" else "")
        // Cached registry lookup: once per function, not per call (runtime_rework §3.9).
        val result = if (fn.returnType.type is RdmaType.UnitType) "void" else "void*"
        return "inline $result $cName($decl) { static auto fn = ($result (*)($types))rdma_lookupFunction(\"$cName\"); " +
            "if (__builtin_expect(fn == nullptr, 0)) fn = ($result (*)($types))rdma_lookupFunction(\"$cName\"); ${if (result == "void") "" else "return "}fn($args); }"
    }

    // ---------------------------------------------------------------- C++ glue

    private fun generateCppHeader(widgets: List<RdmaFunctionInfo>) {
        val out = cppOutput("RdmaWidgetBridge$fileSuffix.h", "RdmaWidgetBridge$fileSuffix.h").bufferedWriter()
        out.write("""#pragma once
#include <jsi/jsi.h>
#include <cstdint>
#include "RdmaComposeCAbi.h"

""")
        for (fn in widgets) {
            out.write(cWrapper(fn) + "\n")
        }
        out.write("""
namespace facebook {
namespace rdma {
$nsOpen
void installRdmaWidgetBridge(jsi::Runtime& rt, jsi::Object& rdma);

$nsClose} // namespace rdma
} // namespace facebook
""")
        out.close()
    }

    private fun generateCpp(widgets: List<RdmaFunctionInfo>) {
        val out = cppOutput("RdmaWidgetBridge$fileSuffix.cpp", "RdmaWidgetBridge$fileSuffix.cpp").bufferedWriter()
        out.write("""#include "RdmaWidgetBridge$fileSuffix.h"
#include "RdmaComposeCAbi.h"
#include "RdmaJsLong.h"
#include <RdmaPackageObject.h>
#include <RdmaHostArgs.h>

#include <memory>
#include <string>

namespace facebook {
namespace rdma {
$nsOpen
void* materializeList(jsi::Runtime& rt, jsi::Object& jsObj, const std::string& elementType);

void installRdmaWidgetBridge(jsi::Runtime& rt, jsi::Object& rdma) {
""")
        for ((index, group) in widgets.groupBy { it.kotlinPackage }.entries.withIndex()) {
            val target = "pkg$index"
            out.write("    auto $target = rdmaPackageObject(rt, \"${RdmaBridgeNames.packageObject(group.key)}\");\n")
            for (fn in group.value) out.write(hostFunction(fn, target))
        }
        out.write("""}

$nsClose} // namespace rdma
} // namespace facebook
""")
        out.close()
    }

    private fun hostFunction(fn: RdmaFunctionInfo, target: String): String {
        val params = classify(fn)
        val hasDefaults = params.any { it.hasDefault }
        val jsName = fn.widgetWireName
        val cName = CAbi.widget(moduleId, fn)
        val arity = params.size
        val extractions = params.mapIndexed { i, p -> extraction(i, fn.widgetWireIndex(i), p) }.joinToString("")
        val captures = params.mapIndexed { i, p -> captureExpr(i, p) }.joinToString(", ")
        val captureList = buildString {
            if (captures.isNotEmpty()) append(captures)
            if (hasDefaults) append(if (captures.isEmpty()) "mask" else ", mask")
        }
        val callArgs = buildList {
            addAll(params.mapIndexed { i, p -> callArgExpr(i, p) })
            if (hasDefaults) add("mask")
        }.joinToString(", ")
        val ownedCleanups = params.mapIndexedNotNull { i, p ->
            if (p is Param.Ref) "                if (owned_p$i && cpp_p$i) rdma_disposeStableRef(cpp_p$i);\n" else null
        }.joinToString("")
        val functionResult = fn.returnType.type as? RdmaType.FunctionType
        val jsResult = when {
            fn.returnType.type is RdmaType.UnitType -> "return jsi::Value::undefined();"
            functionResult == null -> "return rdmaResultToJsiCAbi(r, result);"
            else -> """return rdmaWrapNativeFunctionCAbi(r, result.ref, "${RdmaCallbackDescs.joined(functionResult.parameters)}", "${RdmaCallbackDescs.of(functionResult.returnType)}");"""
        }
        return """
    {
        auto fn = jsi::Function::createFromHostFunction(
            rt, jsi::PropNameID::forAscii(rt, "$jsName"), $arity,
            [](jsi::Runtime& r, const jsi::Value&, const jsi::Value* argv, size_t count) -> jsi::Value {
                const RdmaHostArgs args(r, argv, count, ${fn.requiredWidgetArguments});
${if (hasDefaults) "                int32_t mask = 0;\n" else ""}$extractions
                RdmaResult result = rdmaCallUi([$captureList]() -> RdmaResult {
                    ${if (fn.returnType.type is RdmaType.UnitType) "" else "void* returned = "}$cName($callArgs);
                    RdmaResult err;
                    if (captureCAbiError(err)) return err;
                    ${if (fn.returnType.type is RdmaType.UnitType) "return RdmaResult::undefined();" else "return RdmaResult::hostValue(returned, \"${RdmaCallbackDescs.of(fn.returnType)}\");"}
                });
$ownedCleanups                if (result.kind == RdmaResultKind::Error) return rdmaResultToJsiCAbi(r, result);
                $jsResult
            });
        $target.setProperty(rt, "$jsName", std::move(fn));
    }
"""
    }

    private fun captureExpr(i: Int, p: Param): String = when (p) {
        is Param.Value -> if (p.nullableString) "cpp_p$i, null_p$i" else "cpp_p$i"
        is Param.Boxed -> "cpp_p$i"
        is Param.Ref -> "cpp_p$i"
        is Param.Content, is Param.Callback -> "cpp_p$i"
        is Param.ListVal, is Param.ListHandle -> "cpp_p$i"
    }

    private fun callArgExpr(i: Int, p: Param): String = when (p) {
        is Param.Value -> when {
            p.nullableString -> "(null_p$i ? nullptr : cpp_p$i.c_str())"
            p.jvmType == "kotlin.String" -> "cpp_p$i.c_str()"
            else -> "cpp_p$i"
        }
        is Param.Boxed -> "cpp_p$i"
        is Param.Ref -> "cpp_p$i"
        is Param.Content, is Param.Callback -> "cpp_p$i"
        is Param.ListVal, is Param.ListHandle -> "cpp_p$i"
    }

    private fun extraction(i: Int, wire: Int, p: Param): String {
        val guarded = p.hasDefault
        fun maskLine() = if (guarded) "                if (args[$wire].isUndefined()) mask |= (1 << $i);\n" else ""
        fun notUndef() = if (guarded) "!args[$wire].isUndefined() && " else ""
        return when (p) {
            is Param.Boxed -> {
                val type = p.type.type
                val hold = if (type is RdmaType.MapType) {
                    // Ordinary map materialization lets the original JS value adopt the
                    // handle. An empty immutable map has no proxy to own its temporary ref.
                    val key = RdmaCallbackDescs.of(type.key)
                    val value = RdmaCallbackDescs.of(type.value)
                    "                void* cpp_p$i = nullptr;\n" +
                        "                std::unique_ptr<void, decltype(&rdma_disposeStableRef)> owned_p$i(nullptr, rdma_disposeStableRef);\n" +
                        "                if (count > $wire && !args[$wire].isUndefined() && !args[$wire].isNull()) {\n" +
                        "                    auto obj = args[$wire].asObject(r);\n" +
                        "                    cpp_p$i = rdmaMaterializeMapCAbi(r, obj, \"$key\", \"$value\");\n" +
                        "                    if (!rdmaMapHandleOf(r, args[$wire])) owned_p$i.reset(cpp_p$i);\n" +
                        "                }\n"
                } else {
                    "                void* cpp_p$i = count > $wire ? jsiToHandle(r, args[$wire], \"${RdmaCallbackDescs.of(p.type)}\") : nullptr;\n" +
                        "                std::unique_ptr<void, decltype(&rdma_disposeStableRef)> owned_p$i(cpp_p$i, rdma_disposeStableRef);\n"
                }
                hold + maskLine()
            }
            is Param.Value -> when (p.jvmType) {
                "kotlin.String" ->
                    "                std::string cpp_p$i = count > $wire && ${notUndef()}args[$wire].isString() ? args[$wire].getString(r).utf8(r) : std::string();\n" +
                        (if (p.nullableString) "                bool null_p$i = count > $wire && args[$wire].isNull();\n" else "") +
                        maskLine()
                "kotlin.Int" ->
                    "                int32_t cpp_p$i = count > $wire && ${notUndef()}args[$wire].isNumber() ? (int32_t)args[$wire].getNumber() : 0;\n" +
                        maskLine()
                "kotlin.Long" ->
                    // A plugin Long is a Kotlin/JS object (low, high), never a JS number.
                    "                int64_t cpp_p$i = 0;\n" +
                        "                if (${notUndef()}count > $wire && !args[$wire].isUndefined() && !args[$wire].isNull()) cpp_p$i = (int64_t)rdmaCheckedJLong(r, args[$wire]);\n" +
                        maskLine()
                "kotlin.Boolean" ->
                    "                bool cpp_p$i = count > $wire && ${notUndef()}args[$wire].isBool() ? args[$wire].getBool() : false;\n" +
                        maskLine()
                "kotlin.Double", "kotlin.Float" ->
                    "                double cpp_p$i = count > $wire && ${notUndef()}args[$wire].isNumber() ? args[$wire].getNumber() : 0.0;\n" +
                        maskLine()
                else ->
                    "                void* cpp_p$i = nullptr;\n"
            }
            is Param.Ref ->
                // An `@RDMA` enum crosses as its entry name: rebuilt into an owned handle,
                // disposed after the call.
                "                void* cpp_p$i = nullptr;\n" +
                    "                bool owned_p$i = false;\n" +
                    "                if (${notUndef()}count > $wire && args[$wire].isObject() && args[$wire].asObject(r).hasNativeState(r)) {\n" +
                    "                    auto argObj_$i = args[$wire].asObject(r);\n" +
                    "                    auto argState_$i = std::static_pointer_cast<RdmaObjectNativeStateCAbi>(argObj_$i.getNativeState(r));\n" +
                    "                    if (argState_$i) cpp_p$i = argState_$i->handle();\n" +
                    "                } else if (${notUndef()}count > $wire && args[$wire].isString()) {\n" +
                    "                    std::string name_$i = args[$wire].getString(r).utf8(r);\n" +
                    "                    cpp_p$i = rdma_enumValueOfHandle(\"${p.fqn}\", name_$i.c_str());\n" +
                    "                    if (!cpp_p$i) throw jsi::JSError(r, \"no entry '\" + name_$i + \"' in ${p.fqn}\");\n" +
                    "                    owned_p$i = true;\n" +
                    "                }\n" +
                    maskLine()
            is Param.Content, is Param.Callback ->
                "                int64_t cpp_p$i = count > $wire && ${notUndef()}args[$wire].isNumber() ? (int64_t)args[$wire].getNumber() : 0;\n" +
                    maskLine()
            is Param.ListVal, is Param.ListHandle -> {
                val elemType = if (p is Param.ListVal) elemTypeFqn(p.elemType) else "rdma.BlockId" // block ids are plain JS numbers
                "                void* cpp_p$i = nullptr;\n" +
                    "                if (${notUndef()}count > $wire && args[$wire].isObject()) {\n" +
                    "                    auto listObj_$i = args[$wire].asObject(r);\n" +
                    "                    cpp_p$i = materializeList(r, listObj_$i, \"$elemType\");\n" +
                    "                }\n" +
                    maskLine()
            }
        }
    }

    private fun elemTypeFqn(t: RdmaTypeRef): String = when (val ty = t.type) {
        is RdmaType.Primitive -> ty.fqn
        is RdmaType.Ref -> ty.fqn
        is RdmaType.ListType -> "list:" + elemTypeFqn(ty.element)
        else -> "kotlin.Any"
    }
}
