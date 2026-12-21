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

import io.github.dendygrobovshik.kardman.types.RdmaClassInfo
import io.github.dendygrobovshik.kardman.types.RdmaBridgeNames
import io.github.dendygrobovshik.kardman.types.RdmaEnumInfo
import io.github.dendygrobovshik.kardman.types.RdmaFunctionInfo
import io.github.dendygrobovshik.kardman.types.RdmaParameterInfo
import io.github.dendygrobovshik.kardman.types.RdmaType
import io.github.dendygrobovshik.kardman.types.RdmaTypeDescFormat
import io.github.dendygrobovshik.kardman.types.RdmaTypeRef
import io.github.dendygrobovshik.kardman.types.MethodInfo
import io.github.dendygrobovshik.kardman.types.ParameterInfo
import io.github.dendygrobovshik.kardman.types.StaticInfo
import java.io.BufferedWriter
import java.io.OutputStream

/**
 * Generates the iOS module bridge and its object proxies. Each package object exposes the
 * stable guest names. The compiled host resolves its Kotlin shims through the C registry.
 */
class CAbiCppGenerator(
    private val moduleId: String,
    private val output: (String, String) -> OutputStream,
) {
    private val fileSuffix: String = if (moduleId.isEmpty()) "" else "_$moduleId"
    private val nsOpen: String = if (moduleId.isEmpty()) "" else "namespace $moduleId {\n"
    private val nsClose: String = if (moduleId.isEmpty()) "" else "} // namespace $moduleId\n"

    private lateinit var names: CAbi.Names
    private val RdmaClassInfo.proxyName: String get() = names.symbol("class", qualifiedName)
    private val RdmaFunctionInfo.packageName: String get() = qualifiedName.substringBeforeLast('.', "")

    fun generate(classInfos: List<RdmaClassInfo>, functions: List<RdmaFunctionInfo>, enums: List<RdmaEnumInfo> = emptyList()) {
        val plainFunctions = functions.filter { !it.composable }
        names = CAbi.Names(moduleId, classInfos, plainFunctions, enums)
        // A module with only widgets (or nothing) still gets its bridge: the app aggregates every module.
        enumFqns = enums.map { it.qualifiedName }.toSet()
        generateCAbiHeader(classInfos, plainFunctions, enums)
        for (info in classInfos) {
            generateProxyHeader(info)
            generateProxyCpp(info, classInfos)
        }
        generateBridge(classInfos, plainFunctions, enums)
    }

    private var enumFqns: Set<String> = emptySet()

    private fun isEnumType(typeName: String): Boolean = typeName in enumFqns

    private fun isRdmaClass(typeName: String, allClasses: List<RdmaClassInfo>): Boolean =
        allClasses.any { it.qualifiedName == typeName }

    private fun rdmaClassByName(typeName: String, allClasses: List<RdmaClassInfo>): RdmaClassInfo? =
        allClasses.find { it.qualifiedName == typeName }

    private fun isObjectRef(typeName: String): Boolean =
        CAbi.forMemberType(typeName).isHandle

    private fun cParamType(p: RdmaParameterInfo): String = when (val ty = p.type.type) {
        is RdmaType.UnitType -> "void"
        is RdmaType.Primitive -> CAbi.forMemberType(ty.fqn).cppType
        // Enums cross as name strings.
        is RdmaType.Ref -> if (isEnumType(ty.fqn)) "const char*" else "void*"
        is RdmaType.ListType -> "void*"
        is RdmaType.MapType -> "void*"
        is RdmaType.FunctionType -> "int64_t"
    }

    private fun cRetType(t: RdmaTypeRef): String = when (val ty = t.type) {
        is RdmaType.UnitType -> "void"
        is RdmaType.Primitive -> CAbi.forMemberType(ty.fqn).cppType
        is RdmaType.Ref -> if (isEnumType(ty.fqn)) "const char*" else "void*"
        is RdmaType.ListType -> "void*"
        is RdmaType.MapType -> "void*"
        is RdmaType.FunctionType -> "void*"
    }

    /** C type for a class-member type string (enums cross as `const char*`). */
    private fun memberCppType(typeName: String): String =
        if (isEnumType(typeName)) "const char*" else CAbi.forMemberType(typeName).cppType

    // ------------------------------------------------------------ C ABI header

    /** A String argument for the C call: nullptr when a nullable parameter received `null`. */
    private fun cStrArg(cpp: String, index: Int, nullable: Boolean): String =
        if (nullable) "((count > $index && args[$index].isNull()) ? nullptr : $cpp.c_str())" else "$cpp.c_str()"

    private fun cWrapper(ret: String, name: String, params: List<Pair<String, String>>): String {
        // Positional names: a Kotlin parameter may be a C/C++ keyword (`default`, `register`)
        // or clash with the wrapper's own `fn`; callers pass arguments by position anyway.
        val decl = params.withIndex().joinToString(", ") { (i, p) -> "${p.first} a$i" }
        val types = params.joinToString(", ") { it.first }
        val args = params.indices.joinToString(", ") { "a$it" }
        // The registry lookup happens once per function (cached pointer), not per call
        // (docs/design/runtime_rework.md §3.9).
        val cast = "($ret (*)($types))"
        val lookup = "static auto fn = ${cast}rdma_lookupFunction(\"$name\"); " +
            "if (__builtin_expect(fn == nullptr, 0)) fn = ${cast}rdma_lookupFunction(\"$name\");"
        return if (ret == "void") {
            "inline void $name($decl) { $lookup fn($args); }"
        } else {
            "inline $ret $name($decl) { $lookup return fn($args); }"
        }
    }

    private fun generateCAbiHeader(infos: List<RdmaClassInfo>, functions: List<RdmaFunctionInfo>, enums: List<RdmaEnumInfo>) {
        val out = output("RdmaCAbi$fileSuffix.h", "RdmaCAbi$fileSuffix.h").bufferedWriter()
        out.write("""#pragma once
#include <cstdint>
#include "RdmaCAbiRegistry.h"

// Generated C ABI surface for this kernel module: one C function per @RDMA class
// member / top-level function, registered by the Kotlin/Native bridge and called
// through the function-pointer registry. The inline wrappers keep call sites
// unchanged.
""")
        for (info in infos.filter { it.nativeReplacement }) {
            out.write(cWrapper("void*", names.symbol("shell", info.qualifiedName), listOf("int64_t" to "id")) + "\n")
            out.write(cWrapper("int64_t", names.symbol("classBlock", info.qualifiedName), listOf("void*" to "handle")) + "\n")
        }
        for (info in infos) {
            for (ctor in info.constructors) {
                val params = ctor.parameters.map { memberCppType(it.type) to it.name }
                val withMask = if (ctor.parameters.any { it.hasDefault }) params + ("int32_t" to "mask") else params
                out.write(cWrapper("void*", names.symbol("ctor", info.qualifiedName), withMask) + "\n")
            }
            for (method in info.methods.filter { !it.isSuspend }) {
                // A lambda result crosses as a handle (the parameter form is a block id).
                val ret = if (method.returnFunctionType != null) "void*" else memberCppType(method.returnType)
                val params = buildList {
                    add("void*" to "handle")
                    method.parameters.forEach { add(memberCppType(it.type) to it.name) }
                }
                val withMask = if (method.parameters.any { it.hasDefault }) params + ("int32_t" to "mask") else params
                out.write(cWrapper(ret, names.symbol("method", info.qualifiedName, method.name), withMask) + "\n")
            }
            for (prop in info.properties) {
                val ret = if (prop.functionType != null) "void*" else memberCppType(prop.type)
                out.write(cWrapper(ret, names.symbol("get", info.qualifiedName, prop.name), listOf("void*" to "handle")) + "\n")
                if (prop.isMutable) {
                    out.write(cWrapper("void", names.symbol("set", info.qualifiedName, prop.name), listOf("void*" to "handle", memberCppType(prop.type) to "value")) + "\n")
                }
            }
            for (static in info.statics) {
                val ret = memberCppType(static.type)
                out.write(cWrapper(ret, names.symbol("static", info.qualifiedName, static.name), emptyList()) + "\n")
            }
            for (method in info.staticMethods) {
                val ret = memberCppType(method.returnType)
                out.write(cWrapper(ret, names.symbol("static", info.qualifiedName, method.name), emptyList()) + "\n")
            }
            out.write(cWrapper("void", names.symbol("vt", info.qualifiedName), listOf("void*" to "handle", "void*" to "vtable")) + "\n")
        }
        for (fn in functions.filter { !it.suspend }) {
            val ret = cRetType(fn.returnType)
            val params = fn.parameters.map { cParamType(it) to it.name }
            val withMask = if (fn.parameters.any { it.hasDefault }) params + ("int32_t" to "mask") else params
            out.write(cWrapper(ret, names.symbol("fn", fn.qualifiedName), withMask) + "\n")
        }
        for (fn in functions.filter { it.suspend }) {
            val params = listOf("int64_t" to "completionId") + fn.parameters.map { cParamType(it) to it.name }
            val withMask = if (fn.parameters.any { it.hasDefault }) params + ("int32_t" to "mask") else params
            out.write(cWrapper("void", names.symbol("async", fn.qualifiedName), withMask) + "\n")
        }
        for (info in infos) {
            for (method in info.methods.filter { it.isSuspend }) {
                val params = listOf("int64_t" to "completionId", "void*" to "receiver") +
                    method.parameters.map { memberCppType(it.type) to it.name }
                val withMask = if (method.parameters.any { it.hasDefault }) params + ("int32_t" to "mask") else params
                out.write(cWrapper("void", names.symbol("asyncMethod", info.qualifiedName, method.name), withMask) + "\n")
            }
        }
        for (e in enums) {
            out.write(cWrapper("int32_t", names.symbol("ordinal", e.qualifiedName), listOf("const char*" to "entryName")) + "\n")
            out.write(cWrapper("const char*", names.symbol("valueOf", e.qualifiedName), listOf("const char*" to "entryName")) + "\n")
        }
        out.write(cWrapper("int32_t", CAbi.typeIdOf(moduleId), listOf("void*" to "handle")) + "\n")
        out.close()
    }

    // ------------------------------------------------------------- proxy files

    private fun generateProxyHeader(info: RdmaClassInfo) {
        val constructorDeclaration = if (info.constructors.isEmpty()) "" else {
            "jsi::Object create${info.proxyName}Instance(jsi::Runtime& rt, const jsi::Value* args, size_t count);\n"
        }
        val out = output("${info.proxyName}Proxy.h", "${info.proxyName}Proxy.h").bufferedWriter()
        out.write("""#pragma once
#include <jsi/jsi.h>
#include <memory>
#include <string>
#include "RdmaVtable.h"
#include "RdmaJsLong.h"
#include "RdmaNativeStateCAbi.h"

namespace facebook {
namespace rdma {
$nsOpen
class ${info.proxyName}NativeState : public RdmaObjectNativeStateCAbi {
public:
    ${info.proxyName}NativeState(void* handle);
    ~${info.proxyName}NativeState() override;
    RdmaVtable* vtable_ = nullptr;
};

void register${info.proxyName}Bridge(jsi::Runtime& rt);
${constructorDeclaration}jsi::Object create${info.proxyName}Wrapper(jsi::Runtime& rt, void* handle);

$nsClose} // namespace rdma
} // namespace facebook
""")
        out.close()
    }

    private fun generateProxyCpp(info: RdmaClassInfo, allClasses: List<RdmaClassInfo>) {
        val out = output("${info.proxyName}Proxy.cpp", "${info.proxyName}Proxy.cpp").bufferedWriter()
        out.write("""#include "${info.proxyName}Proxy.h"
#include "RdmaCAbi$fileSuffix.h"
#include "RdmaBridge$fileSuffix.h"
#include "RdmaComposeCAbi.h"
#include <RdmaHostArgs.h>
#include <RdmaClassObjects.h>
#include "RdmaLog.h"
""")
        // Include the other value-type proxies so cross-referencing fields/params
        // (e.g. `Shape.cornerRadius: Dp?`) can call their `create*Wrapper`/`*NativeState`.
        for (other in allClasses) {
            if (other.qualifiedName != info.qualifiedName) {
                out.write("#include \"${other.proxyName}Proxy.h\"\n")
            }
        }
        out.write("""
#define LOG_TAG "Rdma${info.proxyName}"

namespace facebook {
namespace rdma {
$nsOpen
${info.proxyName}NativeState::${info.proxyName}NativeState(void* handle)
    : RdmaObjectNativeStateCAbi(handle) {}

${info.proxyName}NativeState::~${info.proxyName}NativeState() {
    delete vtable_;
}

""")
        // Property getters/setters
        for (prop in info.properties) {
            val getterName = RdmaBridgeNames.getter(prop.name)
            val getFn = names.symbol("get", info.qualifiedName, prop.name)
            val body = when {
                prop.functionType != null -> {
                    val ft = prop.functionType!!.type as RdmaType.FunctionType
                    "    void* h = $getFn(state->handle());\n" +
                        "    checkKotlinError(r);\n" +
                        "    return rdmaWrapNativeFunctionCAbi(r, h, \"${RdmaCallbackDescs.joined(ft.parameters)}\", \"${RdmaCallbackDescs.of(ft.returnType)}\");\n"
                }
                prop.isList -> {
                    val elem = prop.listElementType ?: "kotlin.Any"
                    "    void* h = $getFn(state->handle());\n" +
                        "    return createListHandle(r, h, \"$elem\");\n"
                }
                prop.isMap -> {
                    val key = prop.mapKeyType ?: "kotlin.Any"
                    val value = prop.mapValueType ?: "kotlin.Any"
                    "    void* h = $getFn(state->handle());\n" +
                        "    return createMapHandle(r, h, \"$key\", \"$value\");\n"
                }
                prop.type == "kotlin.String" -> "    const char* s = $getFn(state->handle());\n    return rdmaCStrToJs(r, s);\n"
                isEnumType(prop.type) -> "    const char* s = $getFn(state->handle());\n    return jsi::String::createFromUtf8(r, s);\n"
                prop.type == "kotlin.Int" -> "    return jsi::Value((double)$getFn(state->handle()));\n"
                prop.type == "kotlin.Boolean" -> "    return jsi::Value($getFn(state->handle()));\n"
                prop.type == "kotlin.Double" || prop.type == "kotlin.Float" -> "    return jsi::Value($getFn(state->handle()));\n"
                prop.type == "kotlin.Long" -> "    return rdmaLongToJs(r, (long long)$getFn(state->handle()));\n"
                else -> {
                    val type = rdmaClassByName(prop.type, allClasses)
                    val wrap = type?.let { "create${it.proxyName}Wrapper(r, h)" } ?: "wrapAnyCAbi(r, nullptr, h)"
                    "    void* h = $getFn(state->handle());\n    checkKotlinError(r);\n    return $wrap;\n"
                }
            }
            out.write("""static jsi::Value ${info.proxyName}_$getterName(jsi::Runtime& r, const jsi::Value& thisVal) {
    auto state = std::static_pointer_cast<${info.proxyName}NativeState>(thisVal.asObject(r).getNativeState(r));
$body}

""")
            if (prop.isMutable) {
                val setterName = RdmaBridgeNames.setter(prop.name)
                val setFn = names.symbol("set", info.qualifiedName, prop.name)
                val argBlock: String
                val argExpr: String
                when {
                    prop.functionType != null -> {
                        // The plugin's lambda crosses as its block id; the Kotlin glue wraps it.
                        argBlock = "    int64_t v = (count > 0 && args[0].isNumber()) ? (int64_t)args[0].getNumber() : 0;\n"
                        argExpr = "v"
                    }
                    prop.isList -> {
                        argBlock = "    void* v = nullptr;\n" +
                            "    if (!args[0].isNull() && args[0].isObject()) {\n" +
                            "        auto argObj = args[0].asObject(r);\n" +
                            "        v = materializeList(r, argObj, \"${prop.listElementType ?: ""}\");\n" +
                            "    }\n"
                        argExpr = "v"
                    }
                    prop.isMap -> {
                        argBlock = "    void* v = nullptr;\n" +
                            "    if (!args[0].isNull() && args[0].isObject()) {\n" +
                            "        auto argObj = args[0].asObject(r);\n" +
                            "        v = materializeMap(r, argObj, \"${prop.mapKeyType ?: ""}\", \"${prop.mapValueType ?: ""}\");\n" +
                            "    }\n"
                        argExpr = "v"
                    }
                    prop.type == "kotlin.String" -> {
                        argBlock = "    std::string v = rdmaUtf8Arg(r, args[0]);\n"
                        argExpr = if (prop.nullable) "(args[0].isNull() ? nullptr : v.c_str())" else "v.c_str()"
                    }
                    isEnumType(prop.type) -> { argBlock = ""; argExpr = "args[0].getString(r).utf8(r).c_str()" }
                    prop.type == "kotlin.Int" -> { argBlock = ""; argExpr = "(int32_t)args[0].getNumber()" }
                    prop.type == "kotlin.Boolean" -> { argBlock = ""; argExpr = "args[0].getBool()" }
                    prop.type == "kotlin.Long" -> { argBlock = ""; argExpr = "rdmaCheckedJLong(r, args[0])" }
                    prop.type == "kotlin.Double" || prop.type == "kotlin.Float" -> { argBlock = ""; argExpr = "args[0].getNumber()" }
                    else -> {
                        argBlock = "    RdmaClassArgumentCAbi classArg(r, args[0], \"${prop.type}\");\n"
                        argExpr = "classArg.handle()"
                    }
                }
                out.write("""static jsi::Value ${info.proxyName}_$setterName(jsi::Runtime& r, const jsi::Value& thisVal, const jsi::Value* argv, size_t count) {
    const RdmaHostArgs args(r, argv, count, 1);
    auto state = std::static_pointer_cast<${info.proxyName}NativeState>(thisVal.asObject(r).getNativeState(r));
$argBlock    $setFn(state->handle(), $argExpr);
    return jsi::Value::undefined();
}

""")
            }
        }

        // Methods
        for (method in info.methods.filter { !it.isSuspend }) {
            val isVoid = CAbi.isVoid(method.returnType)
            val ret = CAbi.forMemberType(method.returnType).cppType
            out.write("""static jsi::Value ${info.proxyName}_${RdmaBridgeNames.function(method.name)}(jsi::Runtime& r, const jsi::Value& thisVal, const jsi::Value* argv, size_t count) {
    const RdmaHostArgs args(r, argv, count, ${method.parameters.indexOfLast { !it.hasDefault } + 1});
    auto state = std::static_pointer_cast<${info.proxyName}NativeState>(thisVal.asObject(r).getNativeState(r));
""")
            if (method.isOpen && method.vtableId >= 0) {
                out.write("""    if (state->vtable_ && (size_t)${method.vtableId} < state->vtable_->entries.size() && state->vtable_->entries[${method.vtableId}]) {
        auto& irt = *(jsi::IRuntime*)&r;
        return state->vtable_->entries[${method.vtableId}]->call(irt, argv, count);
    }
""")
            }
            // Extract params into C types
            val hasDefaults = method.parameters.any { it.hasDefault }
            if (hasDefaults) out.write("    int32_t mask = 0;\n")
            val argNames = mutableListOf<String>()
            for ((idx, param) in method.parameters.withIndex()) {
                val guarded = param.hasDefault
                val expr: String
                if (param.type == "kotlin.String") {
                    out.write("    std::string cpp_${param.name};\n")
                    out.write("    if (count > $idx && !args[$idx].isUndefined()) { cpp_${param.name} = rdmaUtf8Arg(r, args[$idx]); }\n")
                    if (guarded) out.write("    if (count <= $idx || args[$idx].isUndefined()) mask |= (1 << $idx);\n")
                    expr = cStrArg("cpp_${param.name}", idx, param.nullable)
                } else if (param.functionType != null) {
                    // A lambda crosses as its block id (wrapped into a Kotlin lambda on the C side).
                    out.write("    int64_t cpp_${param.name} = 0;\n")
                    out.write("    if (count > $idx && args[$idx].isNumber()) cpp_${param.name} = (int64_t)args[$idx].getNumber();\n")
                    if (guarded) out.write("    if (count <= $idx || args[$idx].isUndefined()) mask |= (1 << $idx);\n")
                    expr = "cpp_${param.name}"
                } else if (isEnumType(param.type)) {
                    out.write("    std::string cpp_${param.name};\n")
                    out.write("    if (count > $idx && !args[$idx].isUndefined()) { cpp_${param.name} = args[$idx].isNull() ? \"\" : args[$idx].getString(r).utf8(r); }\n")
                    if (guarded) out.write("    if (count <= $idx || args[$idx].isUndefined()) mask |= (1 << $idx);\n")
                    expr = "cpp_${param.name}.c_str()"
                } else if (param.isList || isObjectRef(param.type)) {
                    if (!param.isList && !param.isMap) out.write("    RdmaClassArgumentCAbi classArg_${param.name}(r, args[$idx], \"${param.type}\");\n")
                    out.write("    void* arg_${param.name} = nullptr;\n")
                    out.write("    if (count > $idx && !args[$idx].isUndefined() && !args[$idx].isNull() && args[$idx].isObject()) {\n")
                    out.write("        auto argObj = args[$idx].asObject(r);\n")
                    if (param.isList) {
                        out.write("        arg_${param.name} = materializeList(r, argObj, \"${param.listElementType ?: ""}\");\n")
                    } else if (param.isMap) {
                        out.write("        arg_${param.name} = materializeMap(r, argObj, \"${param.mapKeyType ?: ""}\", \"${param.mapValueType ?: ""}\");\n")
                    } else {
                        out.write("        arg_${param.name} = classArg_${param.name}.handle();\n")
                    }
                    out.write("    }\n")
                    if (guarded) out.write("    if (count <= $idx || args[$idx].isUndefined()) mask |= (1 << $idx);\n")
                    expr = "arg_${param.name}"
                } else {
                    val cType = when (param.type) {
                        "kotlin.Int" -> "int32_t"
                        "kotlin.Boolean" -> "bool"
                        "kotlin.Long" -> "int64_t"
                        "kotlin.Double", "kotlin.Float" -> "double"
                        else -> "void*"
                    }
                    val zero = when (param.type) {
                        "kotlin.Int" -> "0"
                        "kotlin.Boolean" -> "false"
                        "kotlin.Long" -> "0"
                        else -> "0.0"
                    }
                    out.write("    $cType cpp_${param.name} = $zero;\n")
                    out.write("    if (count > $idx && !args[$idx].isUndefined()) { cpp_${param.name} = " +
                        when (param.type) {
                            "kotlin.Int" -> "(int32_t)args[$idx].getNumber();"
                            "kotlin.Boolean" -> "args[$idx].getBool();"
                            "kotlin.Long" -> "rdmaCheckedJLong(r, args[$idx]);"
                            "kotlin.Double", "kotlin.Float" -> "args[$idx].getNumber();"
                            else -> "nullptr;"
                        } + " }\n")
                    if (guarded) out.write("    if (count <= $idx || args[$idx].isUndefined()) mask |= (1 << $idx);\n")
                    expr = "cpp_${param.name}"
                }
                argNames.add(expr)
            }
            val callArgs = buildList {
                add("state->handle()")
                addAll(argNames)
                if (hasDefaults) add("mask")
            }.joinToString(", ")
            val call = "${names.symbol("method", info.qualifiedName, method.name)}($callArgs)"

            if (isVoid) {
                out.write("    $call;\n    checkKotlinError(r);\n    return jsi::Value::undefined();\n")
            } else {
                out.write("    auto jret = $call;\n    checkKotlinError(r);\n")
                val returnExpr = when {
                    method.returnFunctionType != null -> {
                        val ft = method.returnFunctionType!!.type as RdmaType.FunctionType
                        "    return rdmaWrapNativeFunctionCAbi(r, jret, \"${RdmaCallbackDescs.joined(ft.parameters)}\", \"${RdmaCallbackDescs.of(ft.returnType)}\");\n"
                    }
                    method.isList -> "    return createListHandle(r, jret, \"${method.listElementType ?: ""}\");\n"
                    method.isMap -> "    return createMapHandle(r, jret, \"${method.mapKeyType ?: ""}\", \"${method.mapValueType ?: ""}\");\n"
                    method.returnType == "kotlin.String" -> "    return rdmaCStrToJs(r, jret);\n"
                    isEnumType(method.returnType) -> "    return jsi::String::createFromUtf8(r, jret);\n"
                    method.returnType == "kotlin.Int" -> "    return jsi::Value((double)jret);\n"
                    method.returnType == "kotlin.Boolean" -> "    return jsi::Value(jret);\n"
                    method.returnType == "kotlin.Double" || method.returnType == "kotlin.Float" -> "    return jsi::Value(jret);\n"
                    method.returnType == "kotlin.Long" -> "    return rdmaLongToJs(r, (long long)jret);\n"
                    else -> {
                        val rdma = rdmaClassByName(method.returnType, allClasses)
                        if (rdma != null) "    return create${rdma.proxyName}Wrapper(r, jret);\n"
                        else "    return wrapAnyCAbi(r, nullptr, jret);\n"
                    }
                }
                out.write(returnExpr)
            }
            out.write("}\n\n")
        }

        // register bridge
        out.write("""// The shared prototype of every ${info.proxyName} proxy (docs/design/runtime_rework.md §3.7):
// built once at bridge install; a proxy is `Object.create(proto)` + its NativeState.
// Intentionally leaked — it lives as long as the runtime.
static jsi::Object* g_${info.proxyName}Proto = nullptr;

void register${info.proxyName}Bridge(jsi::Runtime& rt) {
    jsi::Object proto(rt);
""")
        for (method in info.methods.filter { !it.isSuspend }) {
            out.write("""    {
        auto fn = jsi::Function::createFromHostFunction(
            rt, jsi::PropNameID::forAscii(rt, "${RdmaBridgeNames.function(method.name)}"), ${method.parameters.size},
            [](jsi::Runtime& r, const jsi::Value& thisVal, const jsi::Value* args, size_t count) -> jsi::Value {
                return ${info.proxyName}_${RdmaBridgeNames.function(method.name)}(r, thisVal, args, count);
            });
        proto.setProperty(rt, "${RdmaBridgeNames.function(method.name)}", std::move(fn));
    }
""")
        }
        for (prop in info.properties) {
            val getterName = RdmaBridgeNames.getter(prop.name)
            out.write("""    {
        auto fn = jsi::Function::createFromHostFunction(
            rt, jsi::PropNameID::forAscii(rt, "$getterName"), 0,
            [](jsi::Runtime& r, const jsi::Value& thisVal, const jsi::Value* args, size_t count) -> jsi::Value {
                return ${info.proxyName}_$getterName(r, thisVal);
            });
        proto.setProperty(rt, "$getterName", std::move(fn));
    }
""")
            if (prop.isMutable) {
                val setterName = RdmaBridgeNames.setter(prop.name)
                out.write("""    {
        auto fn = jsi::Function::createFromHostFunction(
            rt, jsi::PropNameID::forAscii(rt, "$setterName"), 1,
            [](jsi::Runtime& r, const jsi::Value& thisVal, const jsi::Value* args, size_t count) -> jsi::Value {
                return ${info.proxyName}_$setterName(r, thisVal, args, count);
            });
        proto.setProperty(rt, "$setterName", std::move(fn));
    }
""")
            }
        }
        out.write("    g_${info.proxyName}Proto = new jsi::Object(std::move(proto));\n}\n\n")

        if (info.constructors.isNotEmpty()) writeInstanceFactory(out, info)

        // wrapper
        val unwrap = if (info.nativeReplacement) """
    const auto block = ${names.symbol("classBlock", info.qualifiedName)}(handle);
    if (block) {
        auto instance = rdmaUnwrapClass(rt, block);
        rdma_disposeStableRef(handle);
        return instance;
    }
""" else ""
        out.write("""jsi::Object create${info.proxyName}Wrapper(jsi::Runtime& rt, void* handle) {
$unwrap
    auto jsObj = jsi::Object::create(rt, jsi::Value(rt, *g_${info.proxyName}Proto));
    jsObj.setNativeState(rt, std::make_shared<${info.proxyName}NativeState>(handle));
    return jsObj;
}

""")

        out.write("$nsClose} // namespace rdma\n} // namespace facebook\n")
        out.close()
    }

    // ------------------------------------------------------------------ bridge

    private fun writeInstanceFactory(out: BufferedWriter, info: RdmaClassInfo) {
        out.write("""jsi::Object create${info.proxyName}Instance(jsi::Runtime& rt, const jsi::Value* argv, size_t count) {
    const RdmaHostArgs args(rt, argv, count, ${(info.constructors.firstOrNull()?.parameters?.indexOfLast { !it.hasDefault } ?: -1) + 1});
    void* handle = nullptr;
""")
        if (info.constructors.any { it.parameters.any { p -> p.hasDefault } }) {
            out.write("    int32_t mask = 0;\n")
        }
        for (ctor in info.constructors) {
            val hasDefaults = ctor.parameters.any { it.hasDefault }
            val argNames = mutableListOf<String>()
            for ((idx, param) in ctor.parameters.withIndex()) {
                val guarded = param.hasDefault
                val expr: String
                if (param.type == "kotlin.String") {
                    out.write("    std::string cpp_${param.name};\n")
                    out.write("    if (count > $idx && !args[$idx].isUndefined()) { cpp_${param.name} = rdmaUtf8Arg(rt, args[$idx]); }\n")
                    if (guarded) out.write("    if (count <= $idx || args[$idx].isUndefined()) mask |= (1 << $idx);\n")
                    expr = cStrArg("cpp_${param.name}", idx, param.nullable)
                } else if (param.functionType != null) {
                    // A lambda crosses as its block id (wrapped into a Kotlin lambda on the C side).
                    out.write("    int64_t cpp_${param.name} = 0;\n")
                    out.write("    if (count > $idx && args[$idx].isNumber()) cpp_${param.name} = (int64_t)args[$idx].getNumber();\n")
                    if (guarded) out.write("    if (count <= $idx || args[$idx].isUndefined()) mask |= (1 << $idx);\n")
                    expr = "cpp_${param.name}"
                } else if (isEnumType(param.type)) {
                    out.write("    std::string cpp_${param.name};\n")
                    out.write("    if (count > $idx && !args[$idx].isUndefined()) { cpp_${param.name} = args[$idx].isNull() ? \"\" : args[$idx].getString(rt).utf8(rt); }\n")
                    if (guarded) out.write("    if (count <= $idx || args[$idx].isUndefined()) mask |= (1 << $idx);\n")
                    expr = "cpp_${param.name}.c_str()"
                } else if (param.isList || isObjectRef(param.type)) {
                    if (!param.isList && !param.isMap) out.write("    RdmaClassArgumentCAbi classArg_${param.name}(rt, args[$idx], \"${param.type}\");\n")
                    out.write("    void* arg_${param.name} = nullptr;\n")
                    out.write("    if (count > $idx && !args[$idx].isUndefined() && !args[$idx].isNull() && args[$idx].isObject()) {\n")
                    out.write("        auto argObj = args[$idx].asObject(rt);\n")
                    if (param.isList) {
                        out.write("        arg_${param.name} = materializeList(rt, argObj, \"${param.listElementType ?: ""}\");\n")
                    } else if (param.isMap) {
                        out.write("        arg_${param.name} = materializeMap(rt, argObj, \"${param.mapKeyType ?: ""}\", \"${param.mapValueType ?: ""}\");\n")
                    } else {
                        out.write("        arg_${param.name} = classArg_${param.name}.handle();\n")
                    }
                    out.write("    }\n")
                    if (guarded) out.write("    if (count <= $idx || args[$idx].isUndefined()) mask |= (1 << $idx);\n")
                    expr = "arg_${param.name}"
                } else {
                    val cType = when (param.type) {
                        "kotlin.Int" -> "int32_t"
                        "kotlin.Boolean" -> "bool"
                        "kotlin.Long" -> "int64_t"
                        "kotlin.Double", "kotlin.Float" -> "double"
                        else -> "void*"
                    }
                    val zero = when (param.type) {
                        "kotlin.Int" -> "0"
                        "kotlin.Boolean" -> "false"
                        "kotlin.Long" -> "0"
                        else -> "0.0"
                    }
                    out.write("    $cType cpp_${param.name} = $zero;\n")
                    out.write("    if (count > $idx && !args[$idx].isUndefined()) { cpp_${param.name} = " +
                        when (param.type) {
                            "kotlin.Int" -> "(int32_t)args[$idx].getNumber();"
                            "kotlin.Boolean" -> "args[$idx].getBool();"
                            "kotlin.Long" -> "rdmaCheckedJLong(rt, args[$idx]);"
                            "kotlin.Double", "kotlin.Float" -> "args[$idx].getNumber();"
                            else -> "nullptr;"
                        } + " }\n")
                    if (guarded) out.write("    if (count <= $idx || args[$idx].isUndefined()) mask |= (1 << $idx);\n")
                    expr = "cpp_${param.name}"
                }
                argNames.add(expr)
            }
            val callArgs = buildList {
                addAll(argNames)
                if (hasDefaults) add("mask")
            }.joinToString(", ")
            out.write("    handle = ${names.symbol("ctor", info.qualifiedName)}($callArgs);\n")
        }
        out.write("    return create${info.proxyName}Wrapper(rt, handle);\n}\n\n")
    }

    private fun generateBridge(infos: List<RdmaClassInfo>, functions: List<RdmaFunctionInfo>, enums: List<RdmaEnumInfo> = emptyList()) {
        val out = output("RdmaBridge$fileSuffix.h", "RdmaBridge$fileSuffix.h").bufferedWriter()
        out.write("""#pragma once
#include <jsi/jsi.h>

namespace facebook {
namespace rdma {
$nsOpen
void installUserBridge(jsi::Runtime& rt, jsi::Object& rdma);
jsi::Value wrapUserObject(jsi::Runtime& rt, void* handle);
jsi::Value createWithOverrides(jsi::Runtime& rt, const std::string& className, const jsi::Array& ctorArgs, const jsi::Object& overrides);
jsi::Object createListHandle(jsi::Runtime& rt, void* listHandle, const std::string& elementType);
void* materializeList(jsi::Runtime& rt, jsi::Object& jsObj, const std::string& elementType);
jsi::Object createMapHandle(jsi::Runtime& rt, void* mapHandle, const std::string& keyType, const std::string& valueType);
void* materializeMap(jsi::Runtime& rt, jsi::Object& jsObj, const std::string& keyType, const std::string& valueType);

$nsClose} // namespace rdma
} // namespace facebook
""")
        out.close()

        val cpp = output("RdmaBridge$fileSuffix.cpp", "RdmaBridge$fileSuffix.cpp").bufferedWriter()
        cpp.write("""#include "RdmaBridge$fileSuffix.h"
#include "RdmaCAbi$fileSuffix.h"
#include <RdmaPackageObject.h>
#include <RdmaHostArgs.h>
#include <RdmaClassObjects.h>
#include "RdmaWidgetBridge$fileSuffix.h"
#include "RdmaVtable.h"
#include "RdmaNativeStateCAbi.h"
#include "RdmaLog.h"

#define LOG_TAG "RdmaBridge"

""")
        for (info in infos) {
            cpp.write("#include \"${info.proxyName}Proxy.h\"\n")
        }
        cpp.write("""
namespace facebook {
namespace rdma {
$nsOpen
""")
        for (fn in functions.filter { !it.suspend }) {
            cpp.write(functionImpl(fn, infos))
        }
        for (fn in functions.filter { it.suspend }) {
            cpp.write(suspendFunctionImpl(fn, infos))
        }
        for (info in infos) {
            for (m in info.methods.filter { it.isSuspend }) {
                cpp.write(suspendMethodImpl(info, m, infos))
            }
        }
        for (info in infos) {
            for (static in info.statics) {
                cpp.write(staticImpl(info, static, infos))
            }
            for (method in info.staticMethods) {
                cpp.write(staticImpl(info, StaticInfo(method.name, method.returnType, method.nullableReturn), infos))
            }
        }
        // Enum member bridges: validate through the Kotlin/Native `valueOf`, so an
        // invalid name surfaces as a kernel-side error via checkKotlinError.
        for (e in enums) {
            cpp.write("""
static jsi::Value js_${names.symbol("ordinal", e.qualifiedName)}(jsi::Runtime& r, const jsi::Value* args, size_t count) {
    if (count < 1) return jsi::Value::undefined();
    std::string name = args[0].isNull() ? "" : args[0].getString(r).utf8(r);
    auto result = ${names.symbol("ordinal", e.qualifiedName)}(name.c_str());
    checkKotlinError(r);
    return jsi::Value((double)result);
}

static jsi::Value js_${names.symbol("valueOf", e.qualifiedName)}(jsi::Runtime& r, const jsi::Value* args, size_t count) {
    if (count < 1) return jsi::Value::undefined();
    std::string name = args[0].isNull() ? "" : args[0].getString(r).utf8(r);
    auto result = ${names.symbol("valueOf", e.qualifiedName)}(name.c_str());
    checkKotlinError(r);
    return jsi::String::createFromUtf8(r, result);
}

""")
        }
        cpp.write("""void installUserBridge(jsi::Runtime& rt, jsi::Object& rdma) {
    LOGI("Initializing RDMA user bridge (C ABI)...");
""")
        val packages = (infos.map { it.packageName } + functions.map { it.packageName } + enums.map { it.packageName }).distinct()
        val targets = packages.withIndex().associate { (index, pkg) ->
            val target = "pkg$index"
            cpp.write("    auto $target = rdmaPackageObject(rt, \"${RdmaBridgeNames.packageObject(pkg)}\");\n")
            pkg to target
        }
        for (info in infos) {
            cpp.write("    register${info.proxyName}Bridge(rt);\n")
        }
        for (info in infos.filter { it.nativeReplacement }) {
            cpp.write("""
    rdmaRegisterClassShell("${info.qualifiedName}", [](jsi::Runtime& r, int64_t block) -> void* {
        auto shell = ${names.symbol("shell", info.qualifiedName)}(block);
        checkKotlinError(r);
        return shell;
    });
""")
        }

        for (info in infos.filter { it.constructors.isNotEmpty() }) {
            val target = targets.getValue(info.packageName)
            val createFnName = RdmaBridgeNames.factory(info.className)
            val paramCount = info.constructors.firstOrNull()?.parameters?.size ?: 0
            cpp.write("""
    {
        auto createFn = jsi::Function::createFromHostFunction(
            rt, jsi::PropNameID::forAscii(rt, "$createFnName"), $paramCount,
            [](jsi::Runtime& r, const jsi::Value&, const jsi::Value* args, size_t count) -> jsi::Value {
                return create${info.proxyName}Instance(r, args, count);
            });
        $target.setProperty(rt, "$createFnName", std::move(createFn));
    }
""")
        }
        for (fn in functions.filter { !it.suspend }) {
            cpp.write(functionRegistration(fn, targets.getValue(fn.packageName)))
        }
        for (fn in functions.filter { it.suspend }) {
            cpp.write(suspendFunctionRegistration(fn, targets.getValue(fn.packageName)))
        }
        for (info in infos) {
            for (m in info.methods.filter { it.isSuspend }) {
                cpp.write(suspendMethodRegistration(info, m, targets.getValue(info.packageName)))
            }
        }
        for (info in infos) {
            for (static in info.statics) {
                cpp.write(staticRegistration(info, static, targets.getValue(info.packageName)))
            }
            for (method in info.staticMethods) {
                cpp.write(staticRegistration(info, StaticInfo(method.name, method.returnType, method.nullableReturn), targets.getValue(info.packageName)))
            }
        }
        for (e in enums) {
            val target = targets.getValue(e.packageName)
            for ((operation, key) in listOf("ordinal" to RdmaBridgeNames.enumOrdinal(e.enumName), "valueOf" to RdmaBridgeNames.enumValueOf(e.enumName))) {
                cpp.write("""
    {
        auto fn = jsi::Function::createFromHostFunction(
            rt, jsi::PropNameID::forAscii(rt, "$key"), 1,
            [](jsi::Runtime& r, const jsi::Value&, const jsi::Value* args, size_t count) -> jsi::Value {
                return js_${names.symbol(operation, e.qualifiedName)}(r, args, count);
            });
        $target.setProperty(rt, "$key", std::move(fn));
    }
""")
            }
        }
        cpp.write("    installRdmaWidgetBridge(rt, rdma);\n")
        cpp.write("    LOGI(\"RDMA user bridge installed successfully\");\n}\n\n")

        // createWithOverrides
        cpp.write("""jsi::Value createWithOverrides(jsi::Runtime& rt, const std::string& className, const jsi::Array& ctorArgs, const jsi::Object& overrides) {
    size_t argCount = ctorArgs.size(rt);
    std::vector<jsi::Value> argsVec;
    argsVec.reserve(argCount);
    for (size_t i = 0; i < argCount; i++) argsVec.push_back(ctorArgs.getValueAtIndex(rt, i));
""")
        for (info in infos.filter { it.constructors.isNotEmpty() }) {
            val openMethodCount = info.methods.count { it.isOpen }
            cpp.write("""
    if (className == "${info.qualifiedName}") {
        const jsi::Value* argsPtr = argsVec.empty() ? nullptr : argsVec.data();
        auto jsObj = create${info.proxyName}Instance(rt, argsPtr, argCount);
        auto* vt = new RdmaVtable(&rt, ${openMethodCount});
        auto objNames = overrides.getPropertyNames(rt);
        for (size_t i = 0; i < objNames.size(rt); i++) {
            auto name = objNames.getValueAtIndex(rt, i).getString(rt).utf8(rt);
            auto func = overrides.getProperty(rt, name.c_str()).asObject(rt).asFunction(rt);
""")
            for (method in info.methods.filter { it.isOpen }) {
                cpp.write("            if (name == \"${method.name}\") vt->entries[${method.vtableId}] = std::make_shared<jsi::Function>(std::move(func));\n")
            }
            cpp.write("""        }
        auto state = std::static_pointer_cast<${info.proxyName}NativeState>(jsObj.getNativeState(rt));
        ${names.symbol("vt", info.qualifiedName)}(state->handle(), (void*)vt);
        state->vtable_ = vt;
        return jsObj;
    }
""")
        }
        cpp.write("""    return jsi::Value::undefined();
}

jsi::Value wrapUserObject(jsi::Runtime& rt, void* handle) {
    if (!handle) return jsi::Value::null();
    int32_t typeId = ${CAbi.typeIdOf(moduleId)}(handle);
    switch (typeId) {
""")
        infos.forEachIndexed { i, info ->
            cpp.write("        case $i: return create${info.proxyName}Wrapper(rt, handle);\n")
        }
        cpp.write("""        default: return jsi::Value::undefined();
    }
}

// Collection proxies live in the runtime (RdmaCollectionsCAbi.cpp,
// docs/design/runtime_rework.md §3); these module-level entry points delegate.
jsi::Object createListHandle(jsi::Runtime& rt, void* listHandle, const std::string& elementType) {
    return rdmaCreateListHandleCAbi(rt, listHandle, elementType);
}

void* materializeList(jsi::Runtime& rt, jsi::Object& jsObj, const std::string& elementType) {
    return rdmaMaterializeListCAbi(rt, jsObj, elementType);
}

jsi::Object createMapHandle(jsi::Runtime& rt, void* mapHandle, const std::string& keyType, const std::string& valueType) {
    return rdmaCreateMapHandleCAbi(rt, mapHandle, keyType, valueType);
}

void* materializeMap(jsi::Runtime& rt, jsi::Object& jsObj, const std::string& keyType, const std::string& valueType) {
    return rdmaMaterializeMapCAbi(rt, jsObj, keyType, valueType);
}

$nsClose} // namespace rdma
} // namespace facebook
""")
        cpp.close()
    }

    private fun functionImpl(fn: RdmaFunctionInfo, allClasses: List<RdmaClassInfo>): String {
        val sb = StringBuilder()
        sb.append("""static jsi::Value js_${names.symbol("fn", fn.qualifiedName)}(jsi::Runtime& r, const jsi::Value* argv, size_t count) {
    const RdmaHostArgs args(r, argv, count, ${fn.parameters.indexOfLast { !it.hasDefault } + 1});
""")
        val hasDefaults = fn.parameters.any { it.hasDefault }
        if (hasDefaults) sb.append("    int32_t mask = 0;\n")
        val argNames = mutableListOf<String>()
        for ((idx, p) in fn.parameters.withIndex()) {
            val guarded = p.hasDefault
            when (val ty = p.type.type) {
                is RdmaType.Primitive -> {
                    if (ty.fqn == "kotlin.String") {
                        val decl = "std::string cpp_${p.name}"
                        val extract = "cpp_${p.name} = rdmaUtf8Arg(r, args[$idx]);"
                        emitParam(sb, idx, "$decl;", extract, guarded, "std::string cpp_${p.name};")
                        argNames.add(cStrArg("cpp_${p.name}", idx, p.type.nullable))
                    } else {
                        val cType = CAbi.forMemberType(ty.fqn).cppType
                        val zero = when (ty.fqn) {
                            "kotlin.Int" -> "0"
                            "kotlin.Long" -> "0"
                            "kotlin.Boolean" -> "false"
                            else -> "0.0"
                        }
                        val expr = when (ty.fqn) {
                            "kotlin.Int" -> "(int32_t)args[$idx].getNumber()"
                            "kotlin.Boolean" -> "args[$idx].getBool()"
                            "kotlin.Long" -> "rdmaCheckedJLong(r, args[$idx])"
                            else -> "args[$idx].getNumber()"
                        }
                        val decl = "$cType cpp_${p.name}"
                        val extract = "cpp_${p.name} = $expr;"
                        emitParam(sb, idx, "$decl = $zero;", extract, guarded, "$decl = $zero;")
                        argNames.add("cpp_${p.name}")
                    }
                }
                is RdmaType.Ref -> {
                    if (isEnumType(ty.fqn)) {
                        val decl = "std::string cpp_${p.name}"
                        val extract = "cpp_${p.name} = args[$idx].isNull() ? \"\" : args[$idx].getString(r).utf8(r);"
                        emitParam(sb, idx, "$decl;", extract, guarded, "$decl;")
                        argNames.add("cpp_${p.name}.c_str()")
                    } else {
                        sb.append("    RdmaClassArgumentCAbi rdmaClassArg_${p.name}(r, args[$idx], \"${ty.fqn}\");\n")
                        sb.append("    void* arg_${p.name} = nullptr;\n")
                        sb.append("    if (!args[$idx].isUndefined() && !args[$idx].isNull() && args[$idx].isObject()) {\n")
                        sb.append("        arg_${p.name} = rdmaClassArg_${p.name}.handle();\n")
                        sb.append("    }\n")
                        if (guarded) sb.append("    if (args[$idx].isUndefined()) mask |= (1 << $idx);\n")
                        argNames.add("arg_${p.name}")
                    }
                }
                is RdmaType.ListType -> {
                    sb.append("    void* arg_${p.name} = nullptr;\n")
                    sb.append("    if (!args[$idx].isUndefined() && !args[$idx].isNull() && args[$idx].isObject()) {\n")
                    sb.append("        auto argObj_${p.name} = args[$idx].asObject(r);\n")
                    sb.append("        arg_${p.name} = materializeList(r, argObj_${p.name}, \"${typeName(ty.element)}\");\n")
                    sb.append("    }\n")
                    if (guarded) sb.append("    if (args[$idx].isUndefined()) mask |= (1 << $idx);\n")
                    argNames.add("arg_${p.name}")
                }
                is RdmaType.MapType -> {
                    sb.append("    void* arg_${p.name} = nullptr;\n")
                    sb.append("    if (!args[$idx].isUndefined() && !args[$idx].isNull() && args[$idx].isObject()) {\n")
                    sb.append("        auto argObj_${p.name} = args[$idx].asObject(r);\n")
                    sb.append("        arg_${p.name} = materializeMap(r, argObj_${p.name}, \"${typeName(ty.key)}\", \"${typeName(ty.value)}\");\n")
                    sb.append("    }\n")
                    if (guarded) sb.append("    if (args[$idx].isUndefined()) mask |= (1 << $idx);\n")
                    argNames.add("arg_${p.name}")
                }
                is RdmaType.FunctionType -> {
                    val decl = "int64_t cpp_${p.name}"
                    val extract = "cpp_${p.name} = args[$idx].isNumber() ? (int64_t)args[$idx].getNumber() : 0;"
                    emitParam(sb, idx, "$decl = 0;", extract, guarded, "$decl = 0;")
                    argNames.add("cpp_${p.name}")
                }
                is RdmaType.UnitType -> {}
            }
        }
        val callArgs = buildList {
            addAll(argNames)
            if (hasDefaults) add("mask")
        }.joinToString(", ")
        val call = "${names.symbol("fn", fn.qualifiedName)}($callArgs)"
        when (val ty = fn.returnType.type) {
            is RdmaType.UnitType -> sb.append("    $call;\n    checkKotlinError(r);\n    return jsi::Value::undefined();\n")
            is RdmaType.Primitive -> {
                sb.append("    auto jret = $call;\n    checkKotlinError(r);\n")
                sb.append("    return ${primitiveReturn(ty.fqn, "jret")}\n")
            }
            is RdmaType.Ref -> {
                if (isEnumType(ty.fqn)) {
                    sb.append("    const char* jret = $call;\n    checkKotlinError(r);\n")
                    sb.append("    return rdmaCStrToJs(r, jret);\n")
                } else {
                    val rdma = rdmaClassByName(ty.fqn, allClasses)
                    sb.append("    void* jret = $call;\n    checkKotlinError(r);\n")
                    if (rdma != null) sb.append("    return create${rdma.proxyName}Wrapper(r, jret);\n")
                    else sb.append("    return wrapAnyCAbi(r, nullptr, jret);\n")
                }
            }
            is RdmaType.ListType -> {
                sb.append("    void* jret = $call;\n    checkKotlinError(r);\n")
                sb.append("    return createListHandle(r, jret, \"${typeName(ty.element)}\");\n")
            }
            is RdmaType.MapType -> {
                sb.append("    void* jret = $call;\n    checkKotlinError(r);\n")
                sb.append("    return createMapHandle(r, jret, \"${typeName(ty.key)}\", \"${typeName(ty.value)}\");\n")
            }
            is RdmaType.FunctionType -> {
                sb.append("    void* jret = $call;\n    checkKotlinError(r);\n")
                sb.append("    return rdmaWrapNativeFunctionCAbi(r, jret, \"${RdmaCallbackDescs.joined(ty.parameters)}\", \"${RdmaCallbackDescs.of(ty.returnType)}\");\n")
            }
        }
        sb.append("}\n\n")
        return sb.toString()
    }

    /**
     * Emits a scalar parameter extraction, guarded by `isUndefined()` when [guarded]. For a
     * guarded parameter the declaration is emitted with a zero placeholder and the extraction
     * only runs when the argument is present; otherwise the mask bit is set.
     */
    private fun emitParam(sb: StringBuilder, idx: Int, decl: String, extract: String, guarded: Boolean, guardedDecl: String) {
        if (guarded) {
            sb.append("    $guardedDecl\n")
            sb.append("    if (!args[$idx].isUndefined()) {\n")
            sb.append("        $extract\n")
            sb.append("    } else {\n")
            sb.append("        mask |= (1 << $idx);\n")
            sb.append("    }\n")
        } else {
            // A required parameter must still be extracted: `decl` is the zero-init placeholder
            // and `extract` is the full `cpp_x = args[idx]…;` assignment.
            sb.append("    $decl\n")
            sb.append("    $extract\n")
        }
    }

    private fun primitiveReturn(fqn: String, expr: String): String = when (fqn) {
        "kotlin.String" -> "rdmaCStrToJs(r, $expr);"
        "kotlin.Int" -> "jsi::Value((double)$expr);"
        "kotlin.Boolean" -> "jsi::Value($expr);"
        "kotlin.Long" -> "rdmaLongToJs(r, (long long)$expr);"
        else -> "jsi::Value($expr);"
    }

    // Renders a `RdmaTypeRef` as a type descriptor (docs/design/type_descriptors.md):
    // leaves carry the `?`/`!` marks, nesting goes through the shared grammar builder.
    // Keep in lockstep with `CppGenerator.typeName` — same grammar on both backends.
    private fun typeName(t: RdmaTypeRef): String = when (val ty = t.type) {
        is RdmaType.Primitive -> RdmaTypeDescFormat.leaf(ty.fqn, t.nullable)
        is RdmaType.Ref -> RdmaTypeDescFormat.leaf(ty.fqn, t.nullable, isEnumType(ty.fqn))
        is RdmaType.ListType -> RdmaTypeDescFormat.list(typeName(ty.element))
        is RdmaType.MapType -> RdmaTypeDescFormat.map(typeName(ty.key), typeName(ty.value))
        is RdmaType.UnitType -> "kotlin.Unit"
        is RdmaType.FunctionType -> "kotlin.Any"
    }

    private fun functionRegistration(fn: RdmaFunctionInfo, target: String): String = """
    {
        auto fn = jsi::Function::createFromHostFunction(
            rt, jsi::PropNameID::forAscii(rt, "${RdmaBridgeNames.function(fn.name)}"), ${fn.parameters.size},
            [](jsi::Runtime& r, const jsi::Value&, const jsi::Value* args, size_t count) -> jsi::Value {
                return js_${names.symbol("fn", fn.qualifiedName)}(r, args, count);
            });
        $target.setProperty(rt, "${RdmaBridgeNames.function(fn.name)}", std::move(fn));
    }
"""

    // ---------------------------------------------------------------- suspend

    private fun suspendFunctionImpl(fn: RdmaFunctionInfo, allClasses: List<RdmaClassInfo>): String {
        val sb = StringBuilder()
        val hasDefaults = fn.parameters.any { it.hasDefault }
        sb.append("""static jsi::Value js_${names.symbol("async", fn.qualifiedName)}(jsi::Runtime& r, const jsi::Value* argv, size_t count) {
    const RdmaHostArgs args(r, argv, count, ${fn.parameters.indexOfLast { !it.hasDefault } + 2});
    int64_t completionId = (int64_t)args[0].getNumber();
    if (!rdmaRegisterSuspendResultType(completionId, "${typeName(fn.returnType)}")) return jsi::Value::undefined();
""")
        if (hasDefaults) sb.append("    int32_t mask = 0;\n")
        val argNames = mutableListOf<String>()
        fn.parameters.forEachIndexed { i, p ->
            suspendFunctionParamExtraction(sb, p, i + 1, i, allClasses, argNames)
        }
        val callArgs = buildList {
            addAll(argNames)
            if (hasDefaults) add("mask")
        }
        val suffix = if (callArgs.isEmpty()) "completionId" else "completionId, ${callArgs.joinToString(", ")}"
        sb.append("    ${names.symbol("async", fn.qualifiedName)}($suffix);\n")
        sb.append("    return jsi::Value::undefined();\n}\n\n")
        return sb.toString()
    }

    private fun suspendMethodImpl(cls: RdmaClassInfo, m: MethodInfo, allClasses: List<RdmaClassInfo>): String {
        val sb = StringBuilder()
        val hasDefaults = m.parameters.any { it.hasDefault }
        sb.append("""static jsi::Value js_${names.symbol("asyncMethod", cls.qualifiedName, m.name)}(jsi::Runtime& r, const jsi::Value* argv, size_t count) {
    const RdmaHostArgs args(r, argv, count, ${m.parameters.indexOfLast { !it.hasDefault } + 3});
    int64_t completionId = (int64_t)args[0].getNumber();
    if (!rdmaRegisterSuspendResultType(completionId, "${methodTypeDesc(m)}")) return jsi::Value::undefined();
    void* receiver = nullptr;
    if (!args[1].isNull() && args[1].isObject()) {
        auto recvState = std::static_pointer_cast<RdmaObjectNativeStateCAbi>(args[1].asObject(r).getNativeState(r));
        if (recvState) receiver = recvState->handle();
    }
""")
        if (hasDefaults) sb.append("    int32_t mask = 0;\n")
        val argNames = mutableListOf<String>()
        m.parameters.forEachIndexed { i, p ->
            suspendMethodParamExtraction(sb, p, i + 2, i, allClasses, argNames)
        }
        val callArgs = buildList {
            addAll(argNames)
            if (hasDefaults) add("mask")
        }
        val suffix = if (callArgs.isEmpty()) "completionId, receiver" else "completionId, receiver, ${callArgs.joinToString(", ")}"
        sb.append("    ${names.symbol("asyncMethod", cls.qualifiedName, m.name)}($suffix);\n")
        sb.append("    return jsi::Value::undefined();\n}\n\n")
        return sb.toString()
    }

    private fun suspendFunctionParamExtraction(sb: StringBuilder, p: RdmaParameterInfo, argIdx: Int, maskBit: Int, allClasses: List<RdmaClassInfo>, argNames: MutableList<String>) {
        val guarded = p.hasDefault
        fun guard() { if (guarded) sb.append("    if (args[$argIdx].isUndefined()) mask |= (1 << $maskBit);\n") }
        when (val ty = p.type.type) {
            is RdmaType.Primitive -> {
                if (ty.fqn == "kotlin.String") {
                    sb.append("    std::string cpp_${p.name};\n")
                    sb.append("    if (!args[$argIdx].isUndefined()) cpp_${p.name} = rdmaUtf8Arg(r, args[$argIdx]);\n")
                    guard()
                    argNames.add(cStrArg("cpp_${p.name}", argIdx, p.type.nullable))
                } else {
                    val cType = CAbi.forMemberType(ty.fqn).cppType
                    val zero = when (ty.fqn) {
                        "kotlin.Int" -> "0"
                        "kotlin.Long" -> "0"
                        "kotlin.Boolean" -> "false"
                        else -> "0.0"
                    }
                    val expr = when (ty.fqn) {
                        "kotlin.Int" -> "(int32_t)args[$argIdx].getNumber()"
                        "kotlin.Boolean" -> "args[$argIdx].getBool()"
                        "kotlin.Long" -> "rdmaCheckedJLong(r, args[$argIdx])"
                        else -> "args[$argIdx].getNumber()"
                    }
                    sb.append("    $cType cpp_${p.name} = $zero;\n")
                    sb.append("    if (!args[$argIdx].isUndefined()) cpp_${p.name} = $expr;\n")
                    guard()
                    argNames.add("cpp_${p.name}")
                }
            }
            is RdmaType.Ref -> {
                if (isEnumType(ty.fqn)) {
                    sb.append("    std::string cpp_${p.name};\n")
                    sb.append("    if (!args[$argIdx].isUndefined()) cpp_${p.name} = args[$argIdx].isNull() ? \"\" : args[$argIdx].getString(r).utf8(r);\n")
                    guard()
                    argNames.add("cpp_${p.name}.c_str()")
                } else {
                    sb.append("    RdmaClassArgumentCAbi classArg_${p.name}(r, args[$argIdx], \"${ty.fqn}\");\n")
                    sb.append("    void* arg_${p.name} = classArg_${p.name}.handle();\n")
                    guard()
                    argNames.add("arg_${p.name}")
                }
            }
            is RdmaType.ListType -> {
                sb.append("    void* arg_${p.name} = nullptr;\n")
                sb.append("    if (!args[$argIdx].isUndefined() && !args[$argIdx].isNull() && args[$argIdx].isObject()) {\n")
                sb.append("        auto argObj_${p.name} = args[$argIdx].asObject(r);\n")
                sb.append("        arg_${p.name} = materializeList(r, argObj_${p.name}, \"${typeName(ty.element)}\");\n")
                sb.append("    }\n")
                guard()
                argNames.add("arg_${p.name}")
            }
            is RdmaType.MapType -> {
                sb.append("    void* arg_${p.name} = nullptr;\n")
                sb.append("    if (!args[$argIdx].isUndefined() && !args[$argIdx].isNull() && args[$argIdx].isObject()) {\n")
                sb.append("        auto argObj_${p.name} = args[$argIdx].asObject(r);\n")
                sb.append("        arg_${p.name} = materializeMap(r, argObj_${p.name}, \"${typeName(ty.key)}\", \"${typeName(ty.value)}\");\n")
                sb.append("    }\n")
                guard()
                argNames.add("arg_${p.name}")
            }
            is RdmaType.FunctionType -> {
                sb.append("    int64_t cpp_${p.name} = 0;\n")
                sb.append("    if (args[$argIdx].isNumber()) cpp_${p.name} = (int64_t)args[$argIdx].getNumber();\n")
                guard()
                argNames.add("cpp_${p.name}")
            }
            is RdmaType.UnitType -> {}
        }
    }

    private fun suspendMethodParamExtraction(sb: StringBuilder, p: ParameterInfo, argIdx: Int, maskBit: Int, allClasses: List<RdmaClassInfo>, argNames: MutableList<String>) {
        val guarded = p.hasDefault
        fun guard() { if (guarded) sb.append("    if (args[$argIdx].isUndefined()) mask |= (1 << $maskBit);\n") }
        if (p.type == "kotlin.String") {
            sb.append("    std::string cpp_${p.name};\n")
            sb.append("    if (!args[$argIdx].isUndefined()) cpp_${p.name} = rdmaUtf8Arg(r, args[$argIdx]);\n")
            guard()
            argNames.add(cStrArg("cpp_${p.name}", argIdx, p.nullable))
        } else if (isEnumType(p.type)) {
            sb.append("    std::string cpp_${p.name};\n")
            sb.append("    if (!args[$argIdx].isUndefined()) cpp_${p.name} = args[$argIdx].isNull() ? \"\" : args[$argIdx].getString(r).utf8(r);\n")
            guard()
            argNames.add("cpp_${p.name}.c_str()")
        } else if (CAbi.isPrimitive(p.type)) {
            val cType = CAbi.forMemberType(p.type).cppType
            val zero = when (p.type) {
                "kotlin.Int" -> "0"
                "kotlin.Long" -> "0"
                "kotlin.Boolean" -> "false"
                else -> "0.0"
            }
            val expr = when (p.type) {
                "kotlin.Int" -> "(int32_t)args[$argIdx].getNumber()"
                "kotlin.Boolean" -> "args[$argIdx].getBool()"
                "kotlin.Long" -> "rdmaCheckedJLong(r, args[$argIdx])"
                else -> "args[$argIdx].getNumber()"
            }
            sb.append("    $cType cpp_${p.name} = $zero;\n")
            sb.append("    if (!args[$argIdx].isUndefined()) cpp_${p.name} = $expr;\n")
            guard()
            argNames.add("cpp_${p.name}")
        } else if (p.isList) {
            sb.append("    void* arg_${p.name} = nullptr;\n")
            sb.append("    if (!args[$argIdx].isUndefined() && !args[$argIdx].isNull() && args[$argIdx].isObject()) {\n")
            sb.append("        auto argObj_${p.name} = args[$argIdx].asObject(r);\n")
            sb.append("        arg_${p.name} = materializeList(r, argObj_${p.name}, \"${p.listElementType ?: "kotlin.Any"}\");\n")
            sb.append("    }\n")
            guard()
            argNames.add("arg_${p.name}")
        } else if (p.isMap) {
            sb.append("    void* arg_${p.name} = nullptr;\n")
            sb.append("    if (!args[$argIdx].isUndefined() && !args[$argIdx].isNull() && args[$argIdx].isObject()) {\n")
            sb.append("        auto argObj_${p.name} = args[$argIdx].asObject(r);\n")
            sb.append("        arg_${p.name} = materializeMap(r, argObj_${p.name}, \"${p.mapKeyType ?: "kotlin.Any"}\", \"${p.mapValueType ?: "kotlin.Any"}\");\n")
            sb.append("    }\n")
            guard()
            argNames.add("arg_${p.name}")
        } else {
            sb.append("    RdmaClassArgumentCAbi classArg_${p.name}(r, args[$argIdx], \"${p.type}\");\n")
            sb.append("    void* arg_${p.name} = classArg_${p.name}.handle();\n")
            guard()
            argNames.add("arg_${p.name}")
        }
    }

    private fun suspendFunctionRegistration(fn: RdmaFunctionInfo, target: String): String = """
    {
        auto fn = jsi::Function::createFromHostFunction(
            rt, jsi::PropNameID::forAscii(rt, "${RdmaBridgeNames.async(fn.name)}"), ${fn.parameters.size + 1},
            [](jsi::Runtime& r, const jsi::Value&, const jsi::Value* args, size_t count) -> jsi::Value {
                return js_${names.symbol("async", fn.qualifiedName)}(r, args, count);
            });
        $target.setProperty(rt, "${RdmaBridgeNames.async(fn.name)}", std::move(fn));
    }
"""

    private fun suspendMethodRegistration(cls: RdmaClassInfo, m: MethodInfo, target: String): String = """
    {
        auto fn = jsi::Function::createFromHostFunction(
            rt, jsi::PropNameID::forAscii(rt, "${RdmaBridgeNames.asyncMethod(cls.className, m.name)}"), ${m.parameters.size + 2},
            [](jsi::Runtime& r, const jsi::Value&, const jsi::Value* args, size_t count) -> jsi::Value {
                return js_${names.symbol("asyncMethod", cls.qualifiedName, m.name)}(r, args, count);
            });
        $target.setProperty(rt, "${RdmaBridgeNames.asyncMethod(cls.className, m.name)}", std::move(fn));
    }
"""

    private fun methodTypeDesc(m: MethodInfo): String = when {
        m.isList -> RdmaTypeDescFormat.list(m.listElementType ?: "kotlin.Any")
        m.isMap -> RdmaTypeDescFormat.map(m.mapKeyType ?: "kotlin.Any", m.mapValueType ?: "kotlin.Any")
        else -> m.returnType
    }

    private fun staticJsName(info: RdmaClassInfo, static: StaticInfo): String =
        RdmaBridgeNames.staticMember(info.className, static.name)

    private fun staticImpl(info: RdmaClassInfo, static: StaticInfo, allClasses: List<RdmaClassInfo>): String {
        val call = "${names.symbol("static", info.qualifiedName, static.name)}()"
        val body = when {
            static.type == "kotlin.Unit" -> "    $call;\n    checkKotlinError(r);\n    return jsi::Value::undefined();\n"
            static.type == "kotlin.String" -> "    auto jret = $call;\n    checkKotlinError(r);\n    return rdmaCStrToJs(r, jret);\n"
            isEnumType(static.type) -> "    auto jret = $call;\n    checkKotlinError(r);\n    return jsi::String::createFromUtf8(r, jret);\n"
            static.type == "kotlin.Int" -> "    auto jret = $call;\n    checkKotlinError(r);\n    return jsi::Value((double)jret);\n"
            static.type == "kotlin.Boolean" -> "    auto jret = $call;\n    checkKotlinError(r);\n    return jsi::Value(jret);\n"
            static.type == "kotlin.Long" -> "    auto jret = $call;\n    checkKotlinError(r);\n    return rdmaLongToJs(r, (long long)jret);\n"
            isObjectRef(static.type) -> {
                val rdma = rdmaClassByName(static.type, allClasses)
                val wrap = if (rdma != null) "create${rdma.proxyName}Wrapper(r, jret)" else "wrapAnyCAbi(r, nullptr, jret)"
                val nullCheck = if (static.nullable) "    if (!jret) return jsi::Value::null();\n" else ""
                "    void* jret = $call;\n    checkKotlinError(r);\n$nullCheck    return $wrap;\n"
            }
            else -> "    auto jret = $call;\n    checkKotlinError(r);\n    return jsi::Value(jret);\n"
        }
        return """
static jsi::Value js_${names.symbol("static", info.qualifiedName, static.name)}(jsi::Runtime& r) {
$body}
"""
    }

    private fun staticRegistration(info: RdmaClassInfo, static: StaticInfo, target: String): String = """
    {
        auto fn = jsi::Function::createFromHostFunction(
            rt, jsi::PropNameID::forAscii(rt, "${staticJsName(info, static)}"), 0,
            [](jsi::Runtime& r, const jsi::Value&, const jsi::Value* args, size_t count) -> jsi::Value {
                return js_${names.symbol("static", info.qualifiedName, static.name)}(r);
            });
        $target.setProperty(rt, "${staticJsName(info, static)}", std::move(fn));
    }
"""
}
