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

import io.github.dendygrobovshik.kardman.types.RdmaFunctionInfo
import io.github.dendygrobovshik.kardman.types.RdmaType
import io.github.dendygrobovshik.kardman.types.RdmaTypeRef
import io.github.dendygrobovshik.kardman.types.widgetWireIndex
import io.github.dendygrobovshik.kardman.types.widgetWireName
import java.io.OutputStream

/**
 * Generates the typed, per-widget host bridge (Variant A):
 *  - `RdmaWidgetEntries_*.kt` — one `@Composable` entry per widget (runs in `rdma-runtime`),
 *    marshaling content/callback lambdas via `RdmaComposeHost.nativeInvokeScopeBlock`/`nativeInvokeCallback`.
 *  - `RdmaWidgetBridge.h/cpp` — one JSI `HostFunction` per widget on its Kotlin package object + JNI cache.
 *
 * Defaulted trailing parameters are supported via the "resolved-vals" scheme: the entry takes the
 * raw parameters as `_p0.._pN` plus a trailing `mask: Int`, and re-materializes each value with an
 * ordered `val <name> = if (mask and (1 shl i) != 0) (<default>) else <raw>` declaration before
 * delegating. The C++ host function computes the mask from `args[i].isUndefined()`.
 *
 * This replaces the hand-written `rdmaDispatch` string dispatch and the hand-written JS proxies.
 */
class RdmaWidgetGenerator(
    private val cppOutput: (String, String) -> OutputStream,
    private val kotlinOutput: (String, String) -> OutputStream,
    kernelPackage: String = "com.example.kernel",
    moduleId: String = "",
) {

    // Package of the generated host-side widget entries (RdmaWidgetEntries.kt).
    // This is user code, so it must not live in the framework runtime package.
    private val widgetEntriesPackage = jniWrapperPackage(kernelPackage, moduleId)
    private val fileSuffix: String = if (moduleId.isEmpty()) "" else "_$moduleId"
    private val entriesFileBase = "RdmaWidgetEntries$fileSuffix"
    private val widgetEntriesClass = "$widgetEntriesPackage.${entriesFileBase}Kt"
    private val nsOpen: String = if (moduleId.isEmpty()) "" else "namespace $moduleId {\n"
    private val nsClose: String = if (moduleId.isEmpty()) "" else "} // namespace $moduleId\n"

    private sealed class Param {
        abstract val name: String
        abstract val hasDefault: Boolean
        abstract val defaultValue: String?

        data class Value(override val name: String, val jvmType: String, override val hasDefault: Boolean = false, override val defaultValue: String? = null, val nullable: Boolean = false) : Param()
        data class Boxed(override val name: String, val type: RdmaTypeRef, override val hasDefault: Boolean, override val defaultValue: String?) : Param()
        data class Ref(override val name: String, val fqn: String, val nullable: Boolean, override val hasDefault: Boolean = false, override val defaultValue: String? = null) : Param()
        data class Content(override val name: String, val arity: Int, val paramTypes: List<RdmaTypeRef>, override val hasDefault: Boolean = false, override val defaultValue: String? = null) : Param()
        data class Callback(override val name: String, val arity: Int, val paramTypes: List<RdmaTypeRef>, override val hasDefault: Boolean = false, override val defaultValue: String? = null) : Param()
        data class ListVal(override val name: String, val elemFqn: String, override val hasDefault: Boolean = false, override val defaultValue: String? = null, val nullable: Boolean = false) : Param()
        data class ListHandle(override val name: String, val arity: Int, override val hasDefault: Boolean = false, override val defaultValue: String? = null, val nullable: Boolean = false) : Param()
    }

    private fun simpleName(fqn: String): String = fqn.substringAfterLast('.')

    fun generate(widgets: List<RdmaFunctionInfo>) {
        // Each original source facade has its own imports. Keeping its widget entries together
        // lets two files refer to different kernel types with the same simple name in defaults.
        val ids = JniEntryIds(emptyList(), widgets)
        widgets.groupBy { it.facadeClass }.toSortedMap().values.forEachIndexed { index, entries ->
            generateKotlinEntries(index, entries, ids)
        }
        generateCppHeader(widgets)
        generateCpp(widgets, ids)
    }

    private fun classify(fn: RdmaFunctionInfo): List<Param> = fn.parameters.map { p ->
        val fnType = p.type.type as? RdmaType.FunctionType
        val listType = p.type.type as? RdmaType.ListType
        when {
            fnType != null && p.composable -> Param.Content(p.name, fnType.parameters.size, fnType.parameters, p.hasDefault, p.defaultValue)
            fnType != null -> Param.Callback(p.name, fnType.parameters.size, fnType.parameters, p.hasDefault, p.defaultValue)
            listType != null -> {
                val elem = listType.element.type
                if (elem is RdmaType.FunctionType) Param.ListHandle(p.name, elem.parameters.size, p.hasDefault, p.defaultValue, p.type.nullable)
                else Param.ListVal(p.name, valueFqn(elem), p.hasDefault, p.defaultValue, p.type.nullable)
            }
            p.type.type is RdmaType.Ref ->
                Param.Ref(p.name, (p.type.type as RdmaType.Ref).fqn, p.type.nullable, p.hasDefault, p.defaultValue)
            p.type.type is RdmaType.MapType || p.type.nullable && isPrimitive(valueFqn(p.type.type)) ->
                Param.Boxed(p.name, p.type, p.hasDefault, p.defaultValue)
            else -> Param.Value(p.name, valueFqn(p.type.type), p.hasDefault, p.defaultValue, p.type.nullable)
        }
    }

    private fun valueFqn(t: RdmaType): String = when (t) {
        is RdmaType.Primitive -> t.fqn
        is RdmaType.Ref -> t.fqn
        is RdmaType.ListType -> "list:" + valueFqn(t.element.type)
        else -> "kotlin.Any"
    }

    private fun refJniType(fqn: String): String = "L${fqn.replace('.', '/')};"

    /**
     * Number of trailing `int` "changed" parameters the Compose compiler appends to a
     * `@Composable` function: `ceil(paramCount / SLOTS_PER_INT)` (10 slots per int), with a minimum
     * of one for a parameter-less function. See `ComposableFunctionBodyTransformer.changedParamCount`.
     */
    private fun changedIntCount(paramCount: Int): Int =
        if (paramCount == 0) 1 else (paramCount + 9) / 10

    private fun changedJniSuffix(paramCount: Int): String = "I".repeat(changedIntCount(paramCount))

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

    // Renders a recursive element descriptor (`list:list:kotlin.Int`) back into a
    // Kotlin type (`List<List<Int>>`). An `@RDMA` element is referenced by its fully
    // qualified class name (no import needed), so `List<Banner>` keeps its real type
    // instead of degrading to `List<Any?>` (matching the C ABI generator).
    private fun listKotlinType(elemFqn: String): String =
        if (elemFqn.startsWith("list:")) "List<${listKotlinType(elemFqn.removePrefix("list:"))}>"
        else if (elemFqn.startsWith("kotlin.")) kotlinType(elemFqn)
        else elemFqn

    private fun jniType(jvmType: String): String = when (jvmType) {
        "kotlin.String" -> "Ljava/lang/String;"
        "kotlin.Int" -> "I"
        "kotlin.Long" -> "J"
        "kotlin.Boolean" -> "Z"
        "kotlin.Double" -> "D"
        "kotlin.Float" -> "F"
        else -> "Ljava/lang/Object;"
    }

    private fun isPrimitive(jvmType: String): Boolean =
        jvmType in setOf("kotlin.Int", "kotlin.Long", "kotlin.Boolean", "kotlin.Double", "kotlin.Float")

    private fun Param.jniType(): String = when (this) {
        is Param.Value -> jniType(jvmType)
        is Param.Boxed -> when (val t = type.type) {
            is RdmaType.MapType -> "Ljava/util/Map;"
            is RdmaType.Primitive -> when (t.fqn) {
                "kotlin.Int" -> "Ljava/lang/Integer;"
                "kotlin.Long" -> "Ljava/lang/Long;"
                "kotlin.Boolean" -> "Ljava/lang/Boolean;"
                "kotlin.Double" -> "Ljava/lang/Double;"
                "kotlin.Float" -> "Ljava/lang/Float;"
                else -> error("Unsupported boxed widget argument ${t.fqn}")
            }
            else -> error("Unsupported boxed widget argument $t")
        }
        is Param.Ref -> refJniType(fqn)
        is Param.Content, is Param.Callback -> "J" // block id is a Long
        is Param.ListVal, is Param.ListHandle -> "Ljava/util/List;"
    }

    // ---------------------------------------------------------- Kotlin entries

    private fun generateKotlinEntries(index: Int, widgets: List<RdmaFunctionInfo>, ids: JniEntryIds) {
        val fileName = "${entriesFileBase}_$index.kt"
        val out = kotlinOutput(fileName, fileName).bufferedWriter()
        out.write("""@file:JvmName("${entriesFileBase}Kt")
@file:JvmMultifileClass
package $widgetEntriesPackage

import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.currentComposer
import io.github.dendygrobovshik.kardman.runtime.RdmaComposeHost
import io.github.dendygrobovshik.kardman.runtime.rdmaRememberCallback0
import io.github.dendygrobovshik.kardman.runtime.rdmaRememberCallback1
import io.github.dendygrobovshik.kardman.runtime.rdmaRememberCallback2
import io.github.dendygrobovshik.kardman.runtime.rdmaRememberCallback3
import io.github.dendygrobovshik.kardman.runtime.rdmaRememberCallbackList
import io.github.dendygrobovshik.kardman.runtime.rdmaRememberContent0
import io.github.dendygrobovshik.kardman.runtime.rdmaRememberContent1
""")
        val pkg = widgets.first().kotlinPackage
        if (pkg.isNotEmpty()) out.write("import $pkg.*\n")
        val refFqns = widgets
            .flatMap { classify(it) }
            .flatMap { p ->
                when (p) {
                    is Param.Ref -> listOf(p.fqn)
                    is Param.Content -> p.paramTypes.flatMap(::refFqnsOf)
                    is Param.Callback -> p.paramTypes.flatMap(::refFqnsOf)
                    else -> emptyList()
                }
            }
            .distinct()
            .sorted()
        // Types in signatures are fully qualified. A simple name may still occur in an
        // original default expression (e.g. Modifier()), so import its unambiguous type.
        for ((_, refs) in refFqns.groupBy(::simpleName)) {
            if (refs.size == 1) out.write("import ${refs.single()}\n")
        }
        out.write("\n")
        for (fn in widgets) {
            out.write(entry(fn, ids.function(fn)))
        }
        out.close()
    }

    private fun refFqnsOf(t: RdmaTypeRef): List<String> = when (val ty = t.type) {
        is RdmaType.Ref -> listOf(ty.fqn)
        is RdmaType.ListType -> refFqnsOf(ty.element)
        is RdmaType.MapType -> refFqnsOf(ty.key) + refFqnsOf(ty.value)
        else -> emptyList()
    }

    private fun entry(fn: RdmaFunctionInfo, entryName: String): String {
        val params = classify(fn)
        val hasDefaults = params.any { it.hasDefault }
        val sig = params.mapIndexed { i, p -> "${RdmaDefaultSupport.raw(i)}: ${rawKotlinType(p)}" }
            .plus(if (hasDefaults) listOf("mask: Int") else emptyList())
            .joinToString(", ")
        return buildString {
            appendLine(JNI_ENTRY_ANNOTATION)
            appendLine("@Composable")
            appendLine("@NonRestartableComposable")
            appendLine("fun $entryName($sig)${if (fn.returnType.type is RdmaType.UnitType) "" else ": Any?"} {")
            if (fn.receiverClass != null) append(resolvedDecl(fn, params.last(), params.lastIndex))
            val arguments = if (fn.receiverClass == null) params else params.dropLast(1)
            arguments.forEachIndexed { i, p -> append(resolvedDecl(fn, p, i)) }
            appendLine("    ${if (fn.returnType.type is RdmaType.UnitType) "" else "return "}${fn.widgetTarget}(")
            arguments.forEach { p -> appendLine("        ${p.name} = ${p.name},") }
            appendLine("    )")
            appendLine("}")
            appendLine()
        }
    }

    /**
     * The raw (un-resolved) Kotlin type of a parameter as it appears in the entry
     * signature. Raws are nullable: the host passes `null`/0 for an omitted
     * parameter and the mask selects the default (or asserts non-null below) —
     * the public widget's own parameter types are unchanged.
     */
    private fun rawKotlinType(p: Param): String = when (p) {
        // A primitive crosses JNI unboxed (`jniType` gives `I`/`J`/`Z`/`D`/`F`), so its
        // raw must be the primitive itself: an omitted argument arrives as 0 and the
        // mask selects the default.
        is Param.Value -> if (isPrimitive(p.jvmType)) kotlinType(p.jvmType) else "${kotlinType(p.jvmType)}?"
        is Param.Boxed -> RdmaComposablePolyfills.type(p.type.copy(nullable = true))
        is Param.Ref -> "${p.fqn}?"
        is Param.Content, is Param.Callback -> "Long" // block id
        is Param.ListVal -> "List<${listKotlinType(p.elemFqn)}>?"
        is Param.ListHandle -> "List<Long>?" // block ids
    }

    /** The Kotlin type of a parameter's resolved value (default applied). */
    private fun resolvedType(p: Param): String = when (p) {
        is Param.Value -> "${kotlinType(p.jvmType)}${if (p.nullable) "?" else ""}"
        is Param.Boxed -> RdmaComposablePolyfills.type(p.type)
        is Param.Ref -> "${p.fqn}${if (p.nullable) "?" else ""}"
        is Param.Content -> "@Composable ${lambdaType(p.arity, p.paramTypes)}"
        is Param.Callback -> lambdaType(p.arity, p.paramTypes)
        is Param.ListVal -> "List<${listKotlinType(p.elemFqn)}>${if (p.nullable) "?" else ""}"
        is Param.ListHandle -> "List<() -> Unit>${if (p.nullable) "?" else ""}"
    }

    private fun lambdaType(arity: Int, paramTypes: List<RdmaTypeRef>): String {
        val params = paramTypes.joinToString(", ") { rdmaTypeKotlin(it) }
        return if (params.isEmpty()) "() -> Unit" else "($params) -> Unit"
    }

    private fun rdmaTypeKotlin(t: RdmaTypeRef): String = when (val ty = t.type) {
        is RdmaType.Primitive -> kotlinType(ty.fqn)
        is RdmaType.Ref -> ty.fqn
        is RdmaType.ListType -> "List<${rdmaTypeKotlin(ty.element)}>"
        is RdmaType.MapType -> "Map<${rdmaTypeKotlin(ty.key)}, ${rdmaTypeKotlin(ty.value)}>"
        is RdmaType.FunctionType -> lambdaType(ty.parameters.size, ty.parameters)
        is RdmaType.UnitType -> "Unit"
    }

    private fun resolvedDecl(fn: RdmaFunctionInfo, p: Param, i: Int): String {
        // A `@Composable` lambda default cannot be expressed as an `if`-expression branch (Kotlin
        // does not propagate the `@Composable` expected type into branches). Use definite assignment
        // so each `content = ...` assignment coerces against the declared `@Composable` type.
        if (p is Param.Content && p.hasDefault && p.defaultValue != null) {
            val converted = contentExpr(p, RdmaDefaultSupport.raw(i))
            return "    val ${p.name}: ${resolvedType(p)}\n" +
                "    if (${RdmaDefaultSupport.omitted(i)}) {\n" +
                "        ${p.name} = {}\n" +
                "    } else {\n" +
                "        ${p.name} = $converted\n" +
                "    }\n"
        }
        return "    val ${p.name}: ${resolvedType(p)} = ${resolvedExpr(fn, p, i)}\n"
    }

    private fun contentExpr(p: Param.Content, raw: String): String = when (p.arity) {
        0 -> "rdmaRememberContent0($raw)"
        1 -> "rdmaRememberContent1($raw)"
        else -> error("Content lambda arity ${p.arity} is not supported (only 0 or 1)")
    }

    private fun resolvedExpr(fn: RdmaFunctionInfo, p: Param, i: Int): String {
        val raw = RdmaDefaultSupport.raw(i)
        // The raw is nullable (an omitted argument arrives as `null`); the resolved
        // value asserts non-null where the parameter type is non-null — a caller that
        // omits a value without a default gets a loud error instead of a null leak.
        val rawOrAssert = if (resolvedNullable(p) || (p is Param.Value && isPrimitive(p.jvmType))) raw else "$raw!!"
        val converted = when (p) {
            is Param.Value, is Param.Boxed, is Param.Ref, is Param.ListVal -> rawOrAssert
            // Composition-owned block lambdas (docs/design/runtime_rework.md §4.4): the
            // holder is remembered by block id, so a stable plugin lambda yields the
            // same Kotlin lambda (the widget can be skipped) and a replaced one is
            // released at once.
            is Param.Content -> contentExpr(p, raw)
            is Param.Callback -> if (p.arity == 0) {
                "rdmaRememberCallback0($raw)"
            } else {
                if (p.arity > 3) error("Callback arity ${p.arity} is not supported (at most 3)")
                val typeArgs = p.paramTypes.joinToString(", ") { rdmaTypeKotlin(it) }
                "rdmaRememberCallback${p.arity}<$typeArgs>($raw, \"${RdmaCallbackDescs.joined(p.paramTypes)}\")"
            }
            is Param.ListHandle -> when (p.arity) {
                0 -> if (resolvedNullable(p)) "$raw?.let { rdmaRememberCallbackList(it) }" else "rdmaRememberCallbackList($raw!!)"
                else -> error("List callback arity ${p.arity} is not supported (only 0)")
            }
        }
        val d = p.defaultValue
        return if (p.hasDefault && d != null) {
            "if (${RdmaDefaultSupport.omitted(i)}) (${fn.widgetDefault(d)}) else $converted"
        } else {
            converted
        }
    }

    private fun resolvedNullable(p: Param): Boolean = when (p) {
        is Param.Value -> p.nullable
        is Param.Boxed -> p.type.nullable
        is Param.Ref -> p.nullable
        is Param.ListVal -> p.nullable
        is Param.ListHandle -> p.nullable
        is Param.Content, is Param.Callback -> false
    }

    // ---------------------------------------------------------------- C++ glue

    private fun generateCppHeader(widgets: List<RdmaFunctionInfo>) {
        val out = cppOutput("RdmaWidgetBridge$fileSuffix.h", "RdmaWidgetBridge$fileSuffix.h").bufferedWriter()
        out.write("""#pragma once
#include <jni.h>
#include <jsi/jsi.h>

namespace facebook {
namespace rdma {
$nsOpen
struct WidgetJniCache {
    jclass entriesClass = nullptr;
""")
        for (fn in widgets) {
            out.write("    jmethodID widget_${fn.jniId} = nullptr;\n")
        }
        out.write("""};

extern WidgetJniCache g_widgetCache;

void initWidgetJniCache(JNIEnv* env);

void installRdmaWidgetBridge(jsi::Runtime& rt, JavaVM* jvm, jsi::Object& rdma);

$nsClose} // namespace rdma
} // namespace facebook
""")
        out.close()
    }

    private fun generateCpp(widgets: List<RdmaFunctionInfo>, ids: JniEntryIds) {
        val out = cppOutput("RdmaWidgetBridge$fileSuffix.cpp", "RdmaWidgetBridge$fileSuffix.cpp").bufferedWriter()
        out.write("""#include "RdmaWidgetBridge$fileSuffix.h"
#include "RdmaCompose.h"
#include "ListHandle.h"
#include "RdmaPackageObject.h"
#include <RdmaHostArgs.h>

#include <string>
#include <memory>

namespace facebook {
namespace rdma {
$nsOpen
WidgetJniCache g_widgetCache;

void initWidgetJniCache(JNIEnv* env) {
""")
        if (widgets.isNotEmpty()) {
            out.write("""    jclass local = env->FindClass("${widgetEntriesClass.replace('.', '/')}");
    g_widgetCache.entriesClass = (jclass)env->NewGlobalRef(local);
    env->DeleteLocalRef(local);
""")
        }
        for (fn in widgets) {
            val params = classify(fn)
            val hasDefaults = params.any { it.hasDefault }
            val sig = params.joinToString("") { it.jniType() } +
                (if (hasDefaults) "I" else "") +
                "Landroidx/compose/runtime/Composer;" +
                changedJniSuffix(if (hasDefaults) params.size + 1 else params.size)
            out.write("    g_widgetCache.widget_${fn.jniId} = env->GetStaticMethodID(g_widgetCache.entriesClass, \"${ids.function(fn)}\", \"(${sig})${if (fn.returnType.type is RdmaType.UnitType) "V" else "Ljava/lang/Object;"}\");\n")
        }
        out.write("""}

void installRdmaWidgetBridge(jsi::Runtime& rt, JavaVM* jvm, jsi::Object& rdma) {
""")
        out.write(packageLocals(widgets.map { it.kotlinPackage }))
        for (fn in widgets) {
            out.write(hostFunction(fn))
        }
        out.write("""}

$nsClose} // namespace rdma
} // namespace facebook
""")
        out.close()
    }

    private fun hostFunction(fn: RdmaFunctionInfo): String {
        val params = classify(fn)
        val hasDefaults = params.any { it.hasDefault }
        val jsName = fn.widgetWireName
        val arity = params.size
        val extractions = params.mapIndexed { i, p -> extraction(i, fn.widgetWireIndex(i), p) }.joinToString("")
        val captures = params.mapIndexed { i, p -> captureExpr(i, p) }.joinToString(", ")
        val captureList = buildString {
            if (captures.isNotEmpty()) append(", ").append(captures)
            if (hasDefaults) append(", mask")
        }
        val callArgs = buildList {
            addAll(params.mapIndexed { i, p -> callArgExpr(i, p) })
            if (hasDefaults) add("mask")
        }.joinToString("") { "$it, " } // each argument carries its separator: a widget may have none
        val cleanups = params.mapIndexedNotNull { i, p ->
            when {
                p is Param.Value && p.jvmType == "kotlin.String" -> "        if (j_p${i}g) e->DeleteGlobalRef(j_p${i}g);\n"
                p is Param.ListVal || p is Param.ListHandle || p is Param.Ref -> "        if (cpp_p$i) e->DeleteGlobalRef(cpp_p$i);\n"
                else -> null
            }
        }.joinToString("")
        val changedArgs = changedCallArgs(if (hasDefaults) arity + 1 else arity)
        val boxedDeleter = if (params.any { it is Param.Boxed }) {
            "                const auto deleteGlobal = [e](jobject ref) { e->DeleteGlobalRef(ref); };\n"
        } else ""
        val functionResult = fn.returnType.type as? RdmaType.FunctionType
        val jsResult = when {
            fn.returnType.type is RdmaType.UnitType -> "return jsi::Value::undefined();"
            functionResult == null -> "return rdmaResultToJsi(r, result);"
            else -> """try {
                    auto converted = rdmaWrapNativeFunction(r, jvm, static_cast<jobject>(result.ref), "${RdmaCallbackDescs.joined(functionResult.parameters)}", "${RdmaCallbackDescs.of(functionResult.returnType)}");
                    if (result.ref) e->DeleteGlobalRef(static_cast<jobject>(result.ref));
                    return converted;
                } catch (...) { if (result.ref) e->DeleteGlobalRef(static_cast<jobject>(result.ref)); throw; }"""
        }
        return """
    {
        auto fn = jsi::Function::createFromHostFunction(
            rt, jsi::PropNameID::forAscii(rt, "$jsName"), $arity,
            [jvm](jsi::Runtime& r, const jsi::Value&, const jsi::Value* argv, size_t count) -> jsi::Value {
                const RdmaHostArgs args(r, argv, count, ${fn.requiredWidgetArguments});
                JNIEnv* e = getEnv(jvm);
                if (!e) return jsi::Value::undefined();
${if (hasDefaults) "                int mask = 0;\n" else ""}$boxedDeleter$extractions
                jobject composer = g_currentComposer;
                RdmaResult result = rdmaCallUi([jvm, composer$captureList]() -> RdmaResult {
                    JNIEnv* e = getEnv(jvm);
                    if (!e) return RdmaResult::undefined();
                    ${if (fn.returnType.type is RdmaType.UnitType) "e->CallStaticVoidMethod" else "jobject returned = e->CallStaticObjectMethod"}(g_widgetCache.entriesClass, g_widgetCache.widget_${fn.jniId}, ${callArgs}composer, $changedArgs);
                    RdmaResult err;
                    bool failed = captureJniError(e, err);
$cleanups                    if (failed) return err;
                    ${if (fn.returnType.type is RdmaType.UnitType) "return RdmaResult::undefined();" else "jobject global = returned ? e->NewGlobalRef(returned) : nullptr; if (returned) e->DeleteLocalRef(returned); return RdmaResult::hostValue(global, \"${RdmaCallbackDescs.of(fn.returnType)}\");"}
                });
                if (result.kind == RdmaResultKind::Error) return rdmaResultToJsi(r, result);
                $jsResult
            });
        ${packageLocal(fn.kotlinPackage)}.setProperty(rt, "$jsName", std::move(fn));
    }
"""
    }

    private fun captureExpr(i: Int, p: Param): String = when (p) {
        is Param.Value -> if (p.jvmType == "kotlin.String") "j_p${i}g" else "cpp_p$i"
        is Param.Boxed -> "cpp_p$i = owned_p$i.get()"
        is Param.Ref -> "cpp_p$i"
        is Param.Content, is Param.Callback -> "cpp_p$i"
        is Param.ListVal, is Param.ListHandle -> "cpp_p$i"
    }

    private fun callArgExpr(i: Int, p: Param): String = when (p) {
        is Param.Value -> if (p.jvmType == "kotlin.String") "j_p${i}g" else "cpp_p$i"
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
                val desc = RdmaCallbackDescs.of(p.type)
                "                std::unique_ptr<_jobject, decltype(deleteGlobal)> owned_p$i(nullptr, deleteGlobal);\n" +
                    "                if (count > $wire) {\n" +
                    "                    jobject local = rdmaJsToJniTyped(e, r, jvm, args[$wire], \"$desc\");\n" +
                    "                    if (local) { owned_p$i.reset(e->NewGlobalRef(local)); e->DeleteLocalRef(local); }\n" +
                    "                }\n" + maskLine()
            }
            is Param.Value -> when (p.jvmType) {
                "kotlin.String" ->
                    "                jstring j_p$i = nullptr;\n" +
                        "                if (${notUndef()}count > $wire && args[$wire].isString()) {\n" +
                        "                    j_p$i = rdmaNewJString(e, r, args[$wire].getString(r));\n" +
                        "                }\n" +
                        "                jstring j_p${i}g = j_p$i ? (jstring)e->NewGlobalRef(j_p$i) : nullptr;\n" +
                        "                if (j_p$i) e->DeleteLocalRef(j_p$i);\n" +
                        maskLine()
                "kotlin.Int" ->
                    "                jint cpp_p$i = count > $wire && ${notUndef()}args[$wire].isNumber() ? (jint)args[$wire].getNumber() : 0;\n" +
                        maskLine()
                "kotlin.Long" ->
                    "                jlong cpp_p$i = 0;\n" +
                        // A plugin Long is a Kotlin/JS object (low, high), never a JS number.
                        "                if (${notUndef()}count > $wire && !args[$wire].isUndefined() && !args[$wire].isNull()) cpp_p$i = (jlong)rdmaCheckedJLong(r, args[$wire]);\n" +
                        maskLine()
                "kotlin.Boolean" ->
                    "                jboolean cpp_p$i = count > $wire && ${notUndef()}args[$wire].isBool() ? args[$wire].getBool() : false;\n" +
                        maskLine()
                "kotlin.Double", "kotlin.Float" ->
                    "                jdouble cpp_p$i = count > $wire && ${notUndef()}args[$wire].isNumber() ? args[$wire].getNumber() : 0.0;\n" +
                        maskLine()
                else ->
                    "                jobject cpp_p$i = nullptr;\n"
            }
            is Param.Ref ->
                // The op runs on the UI thread after this returns, so the argument is held by a
                // global reference of its own (released after the op). An `@RDMA` enum crosses
                // as its entry name and is rebuilt here.
                "                jobject cpp_p$i = nullptr;\n" +
                    "                if (${notUndef()}count > $wire && args[$wire].isObject() && args[$wire].asObject(r).hasNativeState(r)) {\n" +
                    "                    auto argObj_$i = args[$wire].asObject(r);\n" +
                    "                    auto argState_$i = std::static_pointer_cast<RdmaObjectNativeState>(argObj_$i.getNativeState(r));\n" +
                    "                    if (argState_$i && argState_$i->getObject()) cpp_p$i = e->NewGlobalRef(argState_$i->getObject());\n" +
                    "                } else if (${notUndef()}count > $wire && args[$wire].isString()) {\n" +
                    "                    jobject enum_$i = rdmaBoxEnumValue(e, r, args[$wire], \"${p.fqn}\");\n" +
                    "                    if (enum_$i) { cpp_p$i = e->NewGlobalRef(enum_$i); e->DeleteLocalRef(enum_$i); }\n" +
                    "                }\n" +
                    maskLine()
            is Param.Content, is Param.Callback ->
                "                jlong cpp_p$i = count > $wire && ${notUndef()}args[$wire].isNumber() ? (jlong)args[$wire].getNumber() : 0;\n" +
                    maskLine()
            is Param.ListVal, is Param.ListHandle -> {
                val elemType = if (p is Param.ListVal) p.elemFqn else "rdma.BlockId" // block ids are plain JS numbers
                "                jobject cpp_p$i = nullptr;\n" +
                    "                if (${notUndef()}count > $wire && args[$wire].isObject()) {\n" +
                    "                    auto listObj_$i = args[$wire].asObject(r);\n" +
                    "                    // materializeArray returns a local reference; the UI-thread op needs a\n" +
                    "                    // global one (released after the op).\n" +
                    "                    jobject local_$i = materializeArray(e, r, jvm, listObj_$i, \"$elemType\");\n" +
                    "                    if (local_$i) { cpp_p$i = e->NewGlobalRef(local_$i); e->DeleteLocalRef(local_$i); }\n" +
                    "                }\n" +
                    maskLine()
            }
        }
    }
}
