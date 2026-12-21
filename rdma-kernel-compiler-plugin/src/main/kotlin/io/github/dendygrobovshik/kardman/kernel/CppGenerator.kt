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
import io.github.dendygrobovshik.kardman.types.RdmaClassAbi
import io.github.dendygrobovshik.kardman.types.RdmaClassInfo
import io.github.dendygrobovshik.kardman.types.RdmaFunctionInfo
import io.github.dendygrobovshik.kardman.types.RdmaParameterInfo
import io.github.dendygrobovshik.kardman.types.RdmaType
import io.github.dendygrobovshik.kardman.types.RdmaTypeDescFormat
import io.github.dendygrobovshik.kardman.types.RdmaTypeRef
import io.github.dendygrobovshik.kardman.types.MethodInfo
import io.github.dendygrobovshik.kardman.types.ParameterInfo
import io.github.dendygrobovshik.kardman.types.StaticInfo
import io.github.dendygrobovshik.kardman.types.RdmaEnumInfo
import java.io.BufferedWriter
import java.io.OutputStream

class CppGenerator(
    private val moduleId: String = "",
    private val kernelPackage: String = "",
    private val output: (String, String) -> OutputStream,
) {

    /** Suffix appended to module-level generated file names to avoid collisions across kernel modules. */
    private val fileSuffix: String = if (moduleId.isEmpty()) "" else "_$moduleId"

    /** Inner C++ namespace wrapping this module's generated glue (empty = unnamespaced). */
    private val nsOpen: String = if (moduleId.isEmpty()) "" else "namespace $moduleId {\n"
    private val nsClose: String = if (moduleId.isEmpty()) "" else "} // namespace $moduleId\n"

    fun generate(classInfos: List<RdmaClassInfo>, functions: List<RdmaFunctionInfo> = emptyList(), enums: List<RdmaEnumInfo> = emptyList()) {
        val ids = JniEntryIds(classInfos, functions)
        val plainFunctions = functions.filter { !it.composable }
        // A module with only widgets (or nothing) still gets its bridge: the app aggregates every module.
        enumFqns = enums.map { it.qualifiedName }.toSet()
        generateJniCacheHeader(classInfos, plainFunctions, enums)
        generateJniCacheCpp(classInfos, plainFunctions, enums, ids)
        for (info in classInfos) {
            generateProxyHeader(info, ids.proxyFile(info, fileSuffix))
            generateProxyCpp(info, classInfos, ids)
        }
        generateBridge(classInfos, plainFunctions, enums, ids)
    }

    private var enumFqns: Set<String> = emptySet()

    private fun isEnumType(fqn: String): Boolean = fqn in enumFqns

    private fun isRdmaClass(typeName: String, allClasses: List<RdmaClassInfo>): Boolean {
        return allClasses.any { it.qualifiedName == typeName }
    }

    private fun rdmaClassByName(typeName: String, allClasses: List<RdmaClassInfo>): RdmaClassInfo? {
        return allClasses.find { it.qualifiedName == typeName }
    }

    /**
     * Structural classification: a type that crosses the boundary as an @RDMA object
     * handle (as opposed to a primitive/Unit, a List, or a function type). Used instead
     * of `isRdmaClass` so that a module can marshal @RDMA types declared in *other*
     * kernel modules without knowing their concrete class.
     */
    /**
     * A lambda parameter of a method or constructor: the plugin passes a block id; the kernel
     * receives an `RdmaFunctionN` holding the block, with the callback's parameter
     * descriptors registered (runtime_rework §4.5). Null/undefined → null (or the default).
     */
    private fun lambdaArg(param: ParameterInfo, idx: Int, guarded: Boolean): String {
        val fn = param.functionType!!.type as RdmaType.FunctionType
        val descs = RdmaCallbackDescs.joined(fn.parameters)
        val present = (if (guarded) "count > $idx && !args[$idx].isUndefined() && " else "") + "args[$idx].isNumber()"
        return buildString {
            append("    jobject arg_${param.name} = nullptr;\n")
            append("    if ($present) {\n")
            append("        jlong id_${param.name} = (jlong)args[$idx].getNumber();\n")
            append("        arg_${param.name} = createRdmaFunction(env, ${fn.parameters.size}, id_${param.name});\n")
            if (descs.isNotEmpty()) append("        rdmaBlockSetParamDescs(id_${param.name}, \"$descs\");\n")
            append(resultDescLine("id_${param.name}", fn, "        "))
            append("    }\n")
            if (guarded) append("    if (count <= $idx || args[$idx].isUndefined()) mask |= (1 << $idx);\n")
        }
    }

    /** Registers a lambda's result descriptor: a block with a result is invoked synchronously. */
    private fun resultDescLine(idExpr: String, fn: RdmaType.FunctionType, indent: String): String {
        val rd = RdmaCallbackDescs.of(fn.returnType)
        return if (rd == "kotlin.Unit") "" else "${indent}rdmaBlockSetResultDesc($idExpr, \"$rd\");\n"
    }

    private fun isObjectRef(typeName: String): Boolean =
        JniTypeMapper.forType(typeName) == null && !typeName.startsWith("kotlin.Function")

    private fun jniSignature(type: RdmaTypeRef): String = when (val t = type.type) {
        is RdmaType.UnitType -> "V"
        is RdmaType.Primitive -> JniTypeMapper.jniSignature(t.fqn)
        is RdmaType.Ref -> "L${t.fqn.replace('.', '/')};"
        is RdmaType.ListType -> "Ljava/util/List;"
        is RdmaType.MapType -> "Ljava/util/Map;"
        is RdmaType.FunctionType -> "Lkotlin/jvm/functions/Function${t.parameters.size};"
    }

    private fun jniReturnSignature(type: RdmaTypeRef): String = jniSignature(type)

    /** [JniTypeMapper.JniType.fromJsi] with the argument index (`%d`) and the
     *  enclosing host function's runtime parameter name (`%r`) substituted. */
    private fun JniTypeMapper.JniType.jsExtract(idx: Int, rtName: String): String =
        fromJsi.replace("%d", idx.toString()).replace("%r", rtName)

    /** JVM facade holding this module's generated suspend wrappers. */
    private fun suspendFacade(infos: List<RdmaClassInfo>, functions: List<RdmaFunctionInfo>): String? {
        val pkg = kernelPackage.ifEmpty {
            infos.firstOrNull()?.packageName
                ?: functions.firstOrNull { it.suspend }?.facadeClass?.substringBeforeLast('.')
                ?: functions.firstOrNull()?.facadeClass?.substringBeforeLast('.')
        }
        return pkg?.let { "${jniWrapperPackage(it, moduleId)}.RdmaSuspendBridge${fileSuffix}Kt" }
    }

    private fun generateJniCacheHeader(infos: List<RdmaClassInfo>, functions: List<RdmaFunctionInfo>, enums: List<RdmaEnumInfo>) {
        val out = output("RdmaJniCache$fileSuffix.h", "RdmaJniCache$fileSuffix.h").bufferedWriter()
        out.write("""#pragma once
#include <jni.h>
#include <string>
#include <vector>

namespace facebook {
namespace rdma {
$nsOpen
struct RdmaJniCache {
    JavaVM* jvm = nullptr;
    // Shared java.lang.Enum cache: `name()`/`ordinal()` on any enum entry.
    jclass enumClazz = nullptr;
    jmethodID enumName = nullptr;
    jmethodID enumOrdinal = nullptr;
""")
        if (infos.any { it.nativeReplacement }) out.write("    jclass classShellsClazz = nullptr;\n")
        for (info in infos) {
            out.write("""
    struct ${info.jniId}Cache {
        jclass clazz = nullptr;
        jmethodID constructor = nullptr;
""")
            if (info.nativeReplacement) {
                out.write("        jfieldID classBlock = nullptr;\n")
                out.write("        jmethodID shellFactory = nullptr;\n")
            }
            if (info.statics.isNotEmpty() || info.staticMethods.isNotEmpty()) {
                out.write("        jclass companionClazz = nullptr;\n")
                out.write("        jfieldID companionField = nullptr;\n")
            }
            for (method in info.methods.filter { !it.isSuspend }) {
                out.write("        jmethodID method_${method.name} = nullptr;\n")
            }
            for (prop in info.properties) {
                out.write("        jmethodID getter_${prop.name} = nullptr;\n")
                if (prop.isMutable) {
                    out.write("        jmethodID setter_${prop.name} = nullptr;\n")
                }
            }
            for (static in info.statics) {
                out.write("        jmethodID static_get_${static.name} = nullptr;\n")
            }
            for (method in info.staticMethods) {
                out.write("        jmethodID static_method_${method.name} = nullptr;\n")
            }
            out.write("    };\n")
            out.write("    ${info.jniId}Cache ${info.jniId}_cache;\n")
        }
        for (fn in functions) {
            if (fn.suspend) continue
            out.write("    jclass fn_${fn.jniId}_clazz = nullptr;\n")
            out.write("    jmethodID fn_${fn.jniId}_method = nullptr;\n")
        }
        val hasDefaulted = functions.any { !it.suspend && it.parameters.any { p -> p.hasDefault } } ||
            infos.any { c -> c.constructors.any { it.parameters.any { p -> p.hasDefault } } || c.methods.any { m -> !m.isSuspend && m.parameters.any { p -> p.hasDefault } } }
        if (hasDefaulted) {
            out.write("    jclass wrappersClazz = nullptr;\n")
            for (fn in functions.filter { !it.suspend && it.parameters.any { p -> p.hasDefault } }) {
                out.write("    jmethodID fn_${fn.jniId}_rdma = nullptr;\n")
            }
            for (info in infos) {
                if (info.constructors.any { it.parameters.any { p -> p.hasDefault } }) {
                    out.write("    jmethodID ctor_${info.jniId}_rdma = nullptr;\n")
                }
                for (method in info.methods.filter { !it.isSuspend && it.parameters.any { p -> p.hasDefault } }) {
                    out.write("    jmethodID method_${info.jniId}_${method.name}_rdma = nullptr;\n")
                }
            }
        }
        for (e in enums) {
            out.write("    jclass enum_${e.jniId}_clazz = nullptr;\n")
            out.write("    jmethodID enum_${e.jniId}_valueOf = nullptr;\n")
        }
        val suspendFns = functions.filter { it.suspend }
        val suspendMethods = infos.flatMap { cls -> cls.methods.filter { it.isSuspend }.map { cls to it } }
        if (suspendFns.isNotEmpty() || suspendMethods.isNotEmpty()) {
            out.write("    jclass suspendClazz = nullptr;\n")
            for (fn in suspendFns) {
                out.write("    jmethodID suspend_fn_${fn.jniId}Async = nullptr;\n")
            }
            for ((cls, m) in suspendMethods) {
                out.write("    jmethodID suspend_${cls.jniId}_${m.name}Async = nullptr;\n")
            }
        }
        out.write("};\n\nextern RdmaJniCache g_rdmaCache;\n\nvoid initJniCache(JNIEnv* env);\n")
        out.write("$nsClose} // namespace rdma\n} // namespace facebook\n")
        out.close()
    }

    private fun generateJniCacheCpp(infos: List<RdmaClassInfo>, functions: List<RdmaFunctionInfo>, enums: List<RdmaEnumInfo>, ids: JniEntryIds) {
        val out = output("RdmaJniCache$fileSuffix.cpp", "RdmaJniCache$fileSuffix.cpp").bufferedWriter()
        out.write("""#include "RdmaJniCache$fileSuffix.h"

namespace facebook {
namespace rdma {
$nsOpen
RdmaJniCache g_rdmaCache;

void initJniCache(JNIEnv* env) {
    {
        jclass localEnum = env->FindClass("java/lang/Enum");
        if (localEnum) {
            g_rdmaCache.enumClazz = (jclass)env->NewGlobalRef(localEnum);
            g_rdmaCache.enumName = env->GetMethodID(g_rdmaCache.enumClazz, "name", "()Ljava/lang/String;");
            g_rdmaCache.enumOrdinal = env->GetMethodID(g_rdmaCache.enumClazz, "ordinal", "()I");
            env->DeleteLocalRef(localEnum);
        }
    }
""")
        for (e in enums) {
            val jniEnumName = e.qualifiedName.replace('.', '/')
            val valueOfSig = "(Ljava/lang/String;)L$jniEnumName;"
            out.write("""
    {
        jclass localEnumCls = env->FindClass("$jniEnumName");
        if (localEnumCls) {
            g_rdmaCache.enum_${e.jniId}_clazz = (jclass)env->NewGlobalRef(localEnumCls);
            g_rdmaCache.enum_${e.jniId}_valueOf = env->GetStaticMethodID(g_rdmaCache.enum_${e.jniId}_clazz, "valueOf", "$valueOfSig");
            env->DeleteLocalRef(localEnumCls);
        }
    }
""")
        }
        val shells = infos.filter { it.nativeReplacement }.sortedBy { it.qualifiedName }
        if (shells.isNotEmpty()) {
            val facade = (jniWrapperPackage(kernelPackage, moduleId) + ".RdmaClassShells" + fileSuffix + "Kt").replace('.', '/')
            out.write("    g_rdmaCache.classShellsClazz = (jclass)env->NewGlobalRef(env->FindClass(\"$facade\"));\n")
        }
        for (info in infos) {
            val jniClassName = info.qualifiedName.replace('.', '/')
            val cacheVar = "${info.jniId}_cache"
            out.write("""
    {
        jclass localCls = env->FindClass("$jniClassName");
        g_rdmaCache.$cacheVar.clazz = (jclass)env->NewGlobalRef(localCls);
        env->DeleteLocalRef(localCls);
""")
            if (info.statics.isNotEmpty() || info.staticMethods.isNotEmpty()) {
                val companionJni = "$jniClassName\$Companion"
                out.write("""
        jclass companionLocal = env->FindClass("$companionJni");
        g_rdmaCache.$cacheVar.companionClazz = (jclass)env->NewGlobalRef(companionLocal);
        env->DeleteLocalRef(companionLocal);
        g_rdmaCache.$cacheVar.companionField = env->GetStaticFieldID(g_rdmaCache.$cacheVar.clazz, "Companion", "L$companionJni;");
""")
            }
            if (info.nativeReplacement) {
                out.write("        g_rdmaCache.$cacheVar.classBlock = env->GetFieldID(g_rdmaCache.$cacheVar.clazz, \"${RdmaClassAbi.BLOCK_FIELD}\", \"J\");\n")
                out.write("        g_rdmaCache.$cacheVar.shellFactory = env->GetStaticMethodID(g_rdmaCache.classShellsClazz, \"shell${shells.indexOf(info)}\", \"(J)L$jniClassName;\");\n")
            }
            for (ctor in info.constructors) {
                val paramSig = ctor.parameters.joinToString("") {
                    JniTypeMapper.jniSignature(it.type)
                }
                out.write("        g_rdmaCache.$cacheVar.constructor = env->GetMethodID(g_rdmaCache.$cacheVar.clazz, \"<init>\", \"($paramSig)V\");\n")
            }
            for (method in info.methods.filter { !it.isSuspend }) {
                val paramSig = method.parameters.joinToString("") {
                    JniTypeMapper.jniSignature(it.type)
                }
                val retSig = JniTypeMapper.jniSignature(method.returnType)
                out.write("        g_rdmaCache.$cacheVar.method_${method.name} = env->GetMethodID(g_rdmaCache.$cacheVar.clazz, \"${method.name}\", \"($paramSig)$retSig\");\n")
            }
            for (prop in info.properties) {
                val retSig = JniTypeMapper.jniSignature(prop.type)
                val getterName = JniTypeMapper.jvmGetterName(prop.name)
                out.write("        g_rdmaCache.$cacheVar.getter_${prop.name} = env->GetMethodID(g_rdmaCache.$cacheVar.clazz, \"$getterName\", \"()$retSig\");\n")
                if (prop.isMutable) {
                    val setterName = JniTypeMapper.jvmSetterName(prop.name)
                    val setSig = JniTypeMapper.jniSignature(prop.type)
                    out.write("        g_rdmaCache.$cacheVar.setter_${prop.name} = env->GetMethodID(g_rdmaCache.$cacheVar.clazz, \"$setterName\", \"($setSig)V\");\n")
                }
            }
            for (static in info.statics) {
                val retSig = JniTypeMapper.jniSignature(static.type)
                val getterName = JniTypeMapper.jvmGetterName(static.name)
                out.write("        g_rdmaCache.$cacheVar.static_get_${static.name} = env->GetMethodID(g_rdmaCache.$cacheVar.companionClazz, \"$getterName\", \"()$retSig\");\n")
            }
            for (method in info.staticMethods) {
                val retSig = JniTypeMapper.jniSignature(method.returnType)
                out.write("        g_rdmaCache.$cacheVar.static_method_${method.name} = env->GetMethodID(g_rdmaCache.$cacheVar.companionClazz, \"${method.name}\", \"()$retSig\");\n")
            }
            out.write("    }\n")
        }
        for (fn in functions) {
            if (fn.suspend) continue
            val facade = fn.facadeClass.replace('.', '/')
            val paramSig = fn.parameters.joinToString("") { jniSignature(it.type) }
            val retSig = jniReturnSignature(fn.returnType)
            out.write("""
    {
        jclass localCls = env->FindClass("$facade");
        g_rdmaCache.fn_${fn.jniId}_clazz = (jclass)env->NewGlobalRef(localCls);
        env->DeleteLocalRef(localCls);
        g_rdmaCache.fn_${fn.jniId}_method = env->GetStaticMethodID(g_rdmaCache.fn_${fn.jniId}_clazz, "${fn.name}", "($paramSig)$retSig");
    }
""")
        }
        val suspendFns = functions.filter { it.suspend }
        val suspendMethods = infos.flatMap { cls -> cls.methods.filter { it.isSuspend }.map { cls to it } }
        val defaultedFns = functions.filter { !it.suspend && it.parameters.any { p -> p.hasDefault } }
        val defaultedCtorInfos = infos.filter { it.constructors.any { c -> c.parameters.any { p -> p.hasDefault } } }
        val defaultedMethods = infos.flatMap { cls -> cls.methods.filter { !it.isSuspend && it.parameters.any { p -> p.hasDefault } }.map { cls to it } }
        if (defaultedFns.isNotEmpty() || defaultedCtorInfos.isNotEmpty() || defaultedMethods.isNotEmpty()) {
            val wrappersFacade = "${jniWrapperPackage(kernelPackage, moduleId)}.RdmaDefaultWrappers${fileSuffix}Kt".replace('.', '/')
            out.write("""
    {
        jclass localWrappers = env->FindClass("$wrappersFacade");
        g_rdmaCache.wrappersClazz = (jclass)env->NewGlobalRef(localWrappers);
        env->DeleteLocalRef(localWrappers);
    }
""")
            for (fn in defaultedFns) {
                val paramSig = fn.parameters.joinToString("") { jniSignature(it.type) } + "I"
                val retSig = jniReturnSignature(fn.returnType)
                out.write("    g_rdmaCache.fn_${fn.jniId}_rdma = env->GetStaticMethodID(g_rdmaCache.wrappersClazz, \"${ids.function(fn)}\", \"($paramSig)$retSig\");\n")
            }
            for (info in defaultedCtorInfos) {
                val ctor = info.constructors.first { it.parameters.any { p -> p.hasDefault } }
                val paramSig = ctor.parameters.joinToString("") { JniTypeMapper.jniSignature(it.type) } + "I"
                val retSig = "L${info.qualifiedName.replace('.', '/')};"
                out.write("    g_rdmaCache.ctor_${info.jniId}_rdma = env->GetStaticMethodID(g_rdmaCache.wrappersClazz, \"${ids.constructor(info)}\", \"($paramSig)$retSig\");\n")
            }
            for ((cls, m) in defaultedMethods) {
                val receiverSig = "L${cls.qualifiedName.replace('.', '/')};"
                val paramSig = receiverSig + m.parameters.joinToString("") { JniTypeMapper.jniSignature(it.type) } + "I"
                val retSig = JniTypeMapper.jniSignature(m.returnType)
                out.write("    g_rdmaCache.method_${cls.jniId}_${m.name}_rdma = env->GetStaticMethodID(g_rdmaCache.wrappersClazz, \"${ids.method(cls, m)}\", \"($paramSig)$retSig\");\n")
            }
        }
        if (suspendFns.isNotEmpty() || suspendMethods.isNotEmpty()) {
            suspendFacade(infos, functions)?.let { facade ->
                val facadePath = facade.replace('.', '/')
                out.write("""
    {
        jclass localCls = env->FindClass("$facadePath");
        g_rdmaCache.suspendClazz = (jclass)env->NewGlobalRef(localCls);
        env->DeleteLocalRef(localCls);
    }
""")
                for (fn in suspendFns) {
                    val paramSig = fn.parameters.joinToString("") { jniSignature(it.type) }
                    val maskSig = if (fn.parameters.any { it.hasDefault }) "I" else ""
                    out.write("    g_rdmaCache.suspend_fn_${fn.jniId}Async = env->GetStaticMethodID(g_rdmaCache.suspendClazz, \"${ids.function(fn)}\", \"(J$paramSig$maskSig)V\");\n")
                }
                for ((cls, m) in suspendMethods) {
                    val receiverSig = "L${cls.qualifiedName.replace('.', '/')};"
                    val paramSig = m.parameters.joinToString("") { JniTypeMapper.jniSignature(it.type) }
                    val maskSig = if (m.parameters.any { it.hasDefault }) "I" else ""
                    out.write("    g_rdmaCache.suspend_${cls.jniId}_${m.name}Async = env->GetStaticMethodID(g_rdmaCache.suspendClazz, \"${ids.method(cls, m)}\", \"(J$receiverSig$paramSig$maskSig)V\");\n")
                }
            }
        }
        out.write("}\n")
        out.write("$nsClose} // namespace rdma\n} // namespace facebook\n")
        out.close()
    }

    private fun generateProxyHeader(info: RdmaClassInfo, file: String) {
        val constructorDeclaration = if (info.constructors.isEmpty()) "" else {
            "jsi::Object create${info.jniId}Instance(jsi::Runtime& rt, JavaVM* jvm, const jsi::Value* args, size_t count);\n"
        }
        val out = output("$file.h", "$file.h").bufferedWriter()
        out.write("""#pragma once
#include <jsi/jsi.h>
#include <jni.h>
#include <memory>
#include <string>
#include "RdmaVtable.h"
#include "RdmaNativeState.h"

namespace facebook {
namespace rdma {
$nsOpen
class ${info.jniId}NativeState : public RdmaObjectNativeState {
public:
    ${info.jniId}NativeState(JavaVM* jvm, jobject globalRef);
    ~${info.jniId}NativeState() override;
    RdmaVtable* vtable_ = nullptr;
};

void register${info.jniId}Bridge(jsi::Runtime& rt, JavaVM* jvm);
${constructorDeclaration}jsi::Object create${info.jniId}Wrapper(jsi::Runtime& rt, JavaVM* jvm, jobject globalObj);

$nsClose} // namespace rdma
} // namespace facebook
""")
        out.close()
    }

    private fun generateProxyCpp(info: RdmaClassInfo, allClasses: List<RdmaClassInfo>, ids: JniEntryIds) {
        val file = ids.proxyFile(info, fileSuffix)
        val out = output("$file.cpp", "$file.cpp").bufferedWriter()
        val cacheVar = "${info.jniId}_cache"

        out.write("""#include "$file.h"
#include "RdmaJniCache$fileSuffix.h"
#include "ListHandle.h"
#include "MapHandle.h"
#include "RdmaCompose.h"
#include <RdmaHostArgs.h>
#include <RdmaClassObjects.h>
""")
        // Include headers for @RDMA types used as parameters or return values
        val referencedRdmaTypes = mutableSetOf<RdmaClassInfo>()
        for (ctor in info.constructors) {
            for (param in ctor.parameters) {
                if (isRdmaClass(param.type, allClasses) && param.type != info.qualifiedName) {
                    referencedRdmaTypes.add(rdmaClassByName(param.type, allClasses)!!)
                }
            }
        }
        for (method in info.methods) {
            for (param in method.parameters) {
                if (isRdmaClass(param.type, allClasses) && param.type != info.qualifiedName) {
                    referencedRdmaTypes.add(rdmaClassByName(param.type, allClasses)!!)
                }
            }
            if (isRdmaClass(method.returnType, allClasses) && method.returnType != info.qualifiedName) {
                referencedRdmaTypes.add(rdmaClassByName(method.returnType, allClasses)!!)
            }
        }
        for (rdmaClass in referencedRdmaTypes) {
            out.write("#include \"${ids.proxyFile(rdmaClass, fileSuffix)}.h\"\n")
        }

        out.write("""
#include <android/log.h>

#define LOG_TAG "Rdma${info.jniId}"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

namespace facebook {
namespace rdma {
$nsOpen""")
        // Forward-declare wrapper functions for @RDMA return types
        for (method in info.methods) {
            if (isRdmaClass(method.returnType, allClasses)) {
                val rdma = rdmaClassByName(method.returnType, allClasses)!!
                out.write("jsi::Object create${rdma.jniId}Wrapper(jsi::Runtime& rt, JavaVM* jvm, jobject globalObj);\n")
            }
        }

        out.write("""
${info.jniId}NativeState::${info.jniId}NativeState(JavaVM* jvm, jobject globalRef)
    : RdmaObjectNativeState(jvm, globalRef) {}

${info.jniId}NativeState::~${info.jniId}NativeState() {
    delete vtable_;
}
""")

        for (prop in info.properties) {
            val retType = JniTypeMapper.forType(prop.type)
            val getterName = RdmaBridgeNames.getter(prop.name)
            val returnExpr = when {
                prop.functionType != null -> {
                    val ft = prop.functionType!!.type as RdmaType.FunctionType
                    "auto jret = env->CallObjectMethod(state->getObject(), g_rdmaCache.${cacheVar}.getter_${prop.name}); checkAndThrowJs(env, r); " +
                        "auto ret = rdmaWrapNativeFunction(r, jvm, jret, \"${RdmaCallbackDescs.joined(ft.parameters)}\", \"${RdmaCallbackDescs.of(ft.returnType)}\"); " +
                        "if (jret) env->DeleteLocalRef(jret); return ret;"
                }
                prop.isList -> {
                    val nullCheck = if (prop.nullable) "if (jret == nullptr) return jsi::Value::null(); " else ""
                    val elemType = prop.listElementType ?: "kotlin.Any"
                    "auto jret = env->CallObjectMethod(state->getObject(), g_rdmaCache.${cacheVar}.getter_${prop.name}); $nullCheck" +
                        "jobject globalRet = env->NewGlobalRef(jret); env->DeleteLocalRef(jret); " +
                        "return createListHandle(r, jvm, globalRet, \"$elemType\");"
                }
                prop.isMap -> {
                    val nullCheck = if (prop.nullable) "if (jret == nullptr) return jsi::Value::null(); " else ""
                    val keyType = prop.mapKeyType ?: "kotlin.Any"
                    val valueType = prop.mapValueType ?: "kotlin.Any"
                    "auto jret = env->CallObjectMethod(state->getObject(), g_rdmaCache.${cacheVar}.getter_${prop.name}); $nullCheck" +
                        "jobject globalRet = env->NewGlobalRef(jret); env->DeleteLocalRef(jret); " +
                        "return createMapHandle(r, jvm, globalRet, \"$keyType\", \"$valueType\");"
                }
                prop.type == "kotlin.String" -> {
                    "auto jstr = (jstring)env->CallObjectMethod(state->getObject(), g_rdmaCache.${cacheVar}.getter_${prop.name}); checkAndThrowJs(env, r); auto result = rdmaJStringToJs(env, r, jstr); if (jstr) env->DeleteLocalRef(jstr); return result;"
                }
                isEnumType(prop.type) -> {
                    val nullCheck = if (prop.nullable) "if (jret == nullptr) return jsi::Value::null(); " else ""
                    "auto jret = env->CallObjectMethod(state->getObject(), g_rdmaCache.${cacheVar}.getter_${prop.name}); $nullCheck" +
                        "auto jname = (jstring)env->CallObjectMethod(jret, g_rdmaCache.enumName); auto cstr = env->GetStringUTFChars(jname, nullptr); auto result = jsi::String::createFromUtf8(r, cstr); env->ReleaseStringUTFChars(jname, cstr); env->DeleteLocalRef(jname); env->DeleteLocalRef(jret); return result;"
                }
                prop.type == "kotlin.Int" -> "return jsi::Value((double)env->CallIntMethod(state->getObject(), g_rdmaCache.${cacheVar}.getter_${prop.name}));"
                prop.type == "kotlin.Boolean" -> "return jsi::Value(env->CallBooleanMethod(state->getObject(), g_rdmaCache.${cacheVar}.getter_${prop.name}) == JNI_TRUE);"
                prop.type == "kotlin.Double" || prop.type == "kotlin.Float" -> "return jsi::Value(env->CallDoubleMethod(state->getObject(), g_rdmaCache.${cacheVar}.getter_${prop.name}));"
                prop.type == "kotlin.Long" -> "return rdmaLongToJs(r, (long long)env->CallLongMethod(state->getObject(), g_rdmaCache.${cacheVar}.getter_${prop.name})); // guarded crossing"
                else -> "return jsi::Value::undefined();"
            }
            out.write("""
static jsi::Value ${info.jniId}_${getterName}(jsi::Runtime& r, JavaVM* jvm, const jsi::Value& thisVal) {
    JNIEnv* env = nullptr;
    jvm->GetEnv((void**)&env, JNI_VERSION_1_6);
    JniLocalFrame localFrame_(env);
    if (!env) return jsi::Value::undefined();
    auto thisObj = thisVal.asObject(r);
    auto state = std::static_pointer_cast<${info.jniId}NativeState>(thisObj.getNativeState(r));
    $returnExpr
}
""")
            if (prop.isMutable) {
                val setterName = RdmaBridgeNames.setter(prop.name)
                val callExpr = when {
                    prop.functionType != null -> {
                        // A plugin lambda assigned to the property: the kernel holds it as an RdmaFunctionN.
                        val ft = prop.functionType!!.type as RdmaType.FunctionType
                        val pd = RdmaCallbackDescs.joined(ft.parameters)
                        val rd = RdmaCallbackDescs.of(ft.returnType)
                        "jobject arg = nullptr; if (args[0].isNumber()) { jlong id = (jlong)args[0].getNumber(); arg = createRdmaFunction(env, ${ft.parameters.size}, id); " +
                            (if (pd.isNotEmpty()) "rdmaBlockSetParamDescs(id, \"$pd\"); " else "") +
                            (if (rd != "kotlin.Unit") "rdmaBlockSetResultDesc(id, \"$rd\"); " else "") +
                            "} env->CallVoidMethod(state->getObject(), g_rdmaCache.${cacheVar}.setter_${prop.name}, arg); if (arg) env->DeleteLocalRef(arg);"
                    }
                    prop.isList -> {
                        val elemType = prop.listElementType ?: "kotlin.Any"
                        "auto listObj = args[0].asObject(r); jobject argList = materializeArray(env, r, jvm, listObj, \"$elemType\"); env->CallVoidMethod(state->getObject(), g_rdmaCache.${cacheVar}.setter_${prop.name}, argList);"
                    }
                    prop.isMap -> {
                        val keyType = prop.mapKeyType ?: "kotlin.Any"
                        val valueType = prop.mapValueType ?: "kotlin.Any"
                        "auto mapObj = args[0].asObject(r); jobject argMap = materializeMap(env, r, jvm, mapObj, \"$keyType\", \"$valueType\"); env->CallVoidMethod(state->getObject(), g_rdmaCache.${cacheVar}.setter_${prop.name}, argMap);"
                    }
                    prop.type == "kotlin.Int" -> "env->CallVoidMethod(state->getObject(), g_rdmaCache.${cacheVar}.setter_${prop.name}, (jint)args[0].getNumber());"
                    prop.type == "kotlin.Boolean" -> "env->CallVoidMethod(state->getObject(), g_rdmaCache.${cacheVar}.setter_${prop.name}, args[0].getBool());"
                    prop.type == "kotlin.Double" || prop.type == "kotlin.Float" -> "env->CallVoidMethod(state->getObject(), g_rdmaCache.${cacheVar}.setter_${prop.name}, args[0].getNumber());"
                    prop.type == "kotlin.Long" -> "env->CallVoidMethod(state->getObject(), g_rdmaCache.${cacheVar}.setter_${prop.name}, (jlong)rdmaCheckedJLong(r, args[0])); // guarded crossing"
                    prop.type == "kotlin.String" -> "auto jstr = ${if (prop.nullable) "rdmaJsToJString" else "rdmaJsToJStringNonNull"}(env, r, args[0]); env->CallVoidMethod(state->getObject(), g_rdmaCache.${cacheVar}.setter_${prop.name}, jstr); if (jstr) env->DeleteLocalRef(jstr);"
                    isEnumType(prop.type) -> {
                        val enumName = jniId(prop.type)
                        "std::string cpp_val = args[0].isNull() ? \"\" : args[0].getString(r).utf8(r); jstring jstr = env->NewStringUTF(cpp_val.c_str()); jobject entry = env->CallStaticObjectMethod(g_rdmaCache.enum_${enumName}_clazz, g_rdmaCache.enum_${enumName}_valueOf, jstr); env->DeleteLocalRef(jstr); checkAndThrowJs(env, r); env->CallVoidMethod(state->getObject(), g_rdmaCache.${cacheVar}.setter_${prop.name}, entry);"
                    }
                    else -> "jobject arg = rdmaJsToJniTyped(env, r, jvm, args[0], \"${prop.type}\"); env->CallVoidMethod(state->getObject(), g_rdmaCache.${cacheVar}.setter_${prop.name}, arg);"
                }
                out.write("""
static jsi::Value ${info.jniId}_${setterName}(jsi::Runtime& r, JavaVM* jvm, const jsi::Value& thisVal, const jsi::Value* argv, size_t count) {
    const RdmaHostArgs args(r, argv, count, 1);
    JNIEnv* env = nullptr;
    jvm->GetEnv((void**)&env, JNI_VERSION_1_6);
    JniLocalFrame localFrame_(env);
    if (!env) return jsi::Value::undefined();
    auto thisObj = thisVal.asObject(r);
    auto state = std::static_pointer_cast<${info.jniId}NativeState>(thisObj.getNativeState(r));
    $callExpr
    return jsi::Value::undefined();
}
""")
            }
        }

        for (method in info.methods.filter { !it.isSuspend }) {
            val paramCount = method.parameters.size
            val returnType = JniTypeMapper.forType(method.returnType)
            val isVoid = JniTypeMapper.isVoid(method.returnType)
            val hasDefaults = method.parameters.any { it.hasDefault }

            out.write("""
static jsi::Value ${info.jniId}_method_${RdmaBridgeNames.function(method.name)}(jsi::Runtime& r, JavaVM* jvm, const jsi::Value& thisVal, const jsi::Value* argv, size_t count) {
    const RdmaHostArgs args(r, argv, count, ${method.parameters.indexOfLast { !it.hasDefault } + 1});
    JNIEnv* env = nullptr;
    jvm->GetEnv((void**)&env, JNI_VERSION_1_6);
    JniLocalFrame localFrame_(env);
    if (!env) return jsi::Value::undefined();
    auto thisObj = thisVal.asObject(r);
    auto state = std::static_pointer_cast<${info.jniId}NativeState>(thisObj.getNativeState(r));
""")
            if (method.isOpen && method.vtableId >= 0) {
                out.write("""    if (state->vtable_ && (size_t)${method.vtableId} < state->vtable_->entries.size() && state->vtable_->entries[${method.vtableId}]) {
        auto& irt = *(jsi::IRuntime*)&r;
        return state->vtable_->entries[${method.vtableId}]->call(irt, argv, count);
    }
""")
            }
            out.write("""
""")
            if (hasDefaults) {
                out.write("    int mask = 0;\n")
            }
            for (param in method.parameters) {
                val type = JniTypeMapper.forType(param.type)
                val idx = method.parameters.indexOf(param)
                val guarded = param.hasDefault
                if (type != null) {
                    if (param.type == "kotlin.String") {
                        // String crosses as std::string; the method body uses `r` (not `rt`).
                        if (guarded) {
                            out.write("    std::string cpp_${param.name};\n")
                            out.write("    if (count > $idx && !args[$idx].isUndefined()) { cpp_${param.name} = args[$idx].isNull() ? \"\" : args[$idx].getString(r).utf8(r); } else { mask |= (1 << $idx); }\n")
                        } else if (param.nullable) {
                            out.write("    std::string cpp_${param.name} = args[$idx].isNull() ? \"\" : args[$idx].getString(r).utf8(r);\n")
                        } else {
                            out.write("    std::string cpp_${param.name} = args[$idx].getString(r).utf8(r);\n")
                        }
                    } else if (guarded) {
                        val zero = when (param.type) {
                            "kotlin.Int" -> "0"
                            "kotlin.Long" -> "0"
                            "kotlin.Boolean" -> "false"
                            else -> "0.0"
                        }
                        out.write("    ${type.cppType} cpp_${param.name} = $zero;\n")
                        out.write("    if (count > $idx && !args[$idx].isUndefined()) { cpp_${param.name} = ${type.jsExtract(idx, "r")}; } else { mask |= (1 << $idx); }\n")
                    } else if (param.nullable) {
                        out.write("    ${type.cppType} cpp_${param.name} = args[$idx].isNull() ? ${type.cppType}() : (${type.jsExtract(idx, "r")});\n")
                    } else {
                        val extractExpr = type.jsExtract(idx, "r")
                        out.write("    ${type.cppType} cpp_${param.name} = $extractExpr;\n")
                    }
                } else if (param.isList) {
                    out.write("    jobject arg_${param.name} = nullptr;\n")
                    out.write("    if (${if (guarded) "count > $idx && !args[$idx].isUndefined() && " else ""}!args[$idx].isNull()) {\n")
                    out.write("        auto listObj = args[$idx].asObject(r);\n")
                    out.write("            arg_${param.name} = materializeArray(env, r, jvm, listObj, \"${param.listElementType ?: ""}\");\n")
                    out.write("    }\n")
                    if (guarded) out.write("    if (count <= $idx || args[$idx].isUndefined()) mask |= (1 << $idx);\n")
                } else if (param.isMap) {
                    out.write("    jobject arg_${param.name} = nullptr;\n")
                    out.write("    if (${if (guarded) "count > $idx && !args[$idx].isUndefined() && " else ""}!args[$idx].isNull()) {\n")
                    out.write("        auto mapObj = args[$idx].asObject(r);\n")
                    out.write("            arg_${param.name} = materializeMap(env, r, jvm, mapObj, \"${param.mapKeyType ?: ""}\", \"${param.mapValueType ?: ""}\");\n")
                    out.write("    }\n")
                    if (guarded) out.write("    if (count <= $idx || args[$idx].isUndefined()) mask |= (1 << $idx);\n")
                } else if (param.functionType != null) {
                    out.write(lambdaArg(param, idx, guarded))
                } else if (isEnumType(param.type)) {
                    val enumName = jniId(param.type)
                    out.write("    jobject arg_${param.name} = nullptr;\n")
                    out.write("    if (${if (guarded) "count > $idx && !args[$idx].isUndefined() && " else ""}!args[$idx].isNull()) {\n")
                    out.write("        std::string cpp_${param.name} = args[$idx].getString(r).utf8(r);\n")
                    out.write("        jstring j_${param.name} = env->NewStringUTF(cpp_${param.name}.c_str());\n")
                    out.write("        arg_${param.name} = env->CallStaticObjectMethod(g_rdmaCache.enum_${enumName}_clazz, g_rdmaCache.enum_${enumName}_valueOf, j_${param.name});\n")
                    out.write("        env->DeleteLocalRef(j_${param.name});\n")
                    out.write("        checkAndThrowJs(env, r);\n")
                    out.write("    }\n")
                    if (guarded) out.write("    if (count <= $idx || args[$idx].isUndefined()) mask |= (1 << $idx);\n")
                } else if (isObjectRef(param.type)) {
                    out.write("    jobject arg_${param.name} = nullptr;\n")
                    out.write("    if (${if (guarded) "count > $idx && !args[$idx].isUndefined() && " else ""}!args[$idx].isNull()) {\n")
                    out.write("        arg_${param.name} = rdmaJsToJniTyped(env, r, jvm, args[$idx], \"${param.type}\");\n")
                    out.write("    }\n")
                    if (guarded) out.write("    if (count <= $idx || args[$idx].isUndefined()) mask |= (1 << $idx);\n")
                }
            }
            for (param in method.parameters) {
                if (param.type == "kotlin.String") {
                    if (param.nullable) {
                        out.write(jstringFromArg("j_${param.name}", method.parameters.indexOf(param), "r", param.nullable))
                    } else {
                        out.write(jstringFromArg("j_${param.name}", method.parameters.indexOf(param), "r", param.nullable))
                    }
                }
            }

            val paramsStr = method.parameters.joinToString(", ") { param ->
                when (param.type) {
                    "kotlin.String" -> "j_${param.name}"
                    "kotlin.Int" -> "(jint)cpp_${param.name}"
                    "kotlin.Boolean" -> "(jboolean)cpp_${param.name}"
                    "kotlin.Double", "kotlin.Float" -> "(jdouble)cpp_${param.name}"
                    "kotlin.Long" -> "(jlong)cpp_${param.name}"
                    else -> when {
                        param.isList -> "arg_${param.name}"
                        param.isMap -> "arg_${param.name}"
                        param.functionType != null -> "arg_${param.name}"
                        isObjectRef(param.type) -> "arg_${param.name}"
                        else -> "nullptr"
                    }
                }
            }
            // For a defaulted method the C++ calls the generated static wrapper
            // `<Class>_<method>_rdma_default(self, params..., mask)` instead of the instance method.
            val paramsCall = if (hasDefaults) {
                val base = if (paramsStr.isNotEmpty()) "$paramsStr, " else ""
                ", ${base}mask"
            } else if (paramsStr.isNotEmpty()) ", $paramsStr" else ""
            val methodField = if (hasDefaults) "method_${info.jniId}_${method.name}_rdma" else "method_${method.name}"

            if (isVoid) {
                val call = if (hasDefaults) {
                    "env->CallStaticVoidMethod(g_rdmaCache.wrappersClazz, g_rdmaCache.$methodField, state->getObject()$paramsCall);"
                } else {
                    "env->CallVoidMethod(state->getObject(), g_rdmaCache.${cacheVar}.$methodField$paramsCall);"
                }
                out.write("    $call\n")
                out.write("    checkAndThrowJs(env, r);\n")
                for (param in method.parameters) {
                    if (param.type == "kotlin.String") {
                        out.write("    env->DeleteLocalRef(j_${param.name});\n")
                    }
                }
                out.write("    return jsi::Value::undefined();\n")
            } else {
                val callExpr = when (method.returnType) {
                    "kotlin.String" -> if (hasDefaults) "auto jret = (jstring)env->CallStaticObjectMethod(g_rdmaCache.wrappersClazz, g_rdmaCache.$methodField, state->getObject()$paramsCall);" else "auto jret = (jstring)env->CallObjectMethod(state->getObject(), g_rdmaCache.${cacheVar}.$methodField$paramsCall);"
                    "kotlin.Int" -> if (hasDefaults) "auto result = env->CallStaticIntMethod(g_rdmaCache.wrappersClazz, g_rdmaCache.$methodField, state->getObject()$paramsCall);" else "auto result = env->CallIntMethod(state->getObject(), g_rdmaCache.${cacheVar}.$methodField$paramsCall);"
                    "kotlin.Boolean" -> if (hasDefaults) "auto result = env->CallStaticBooleanMethod(g_rdmaCache.wrappersClazz, g_rdmaCache.$methodField, state->getObject()$paramsCall);" else "auto result = env->CallBooleanMethod(state->getObject(), g_rdmaCache.${cacheVar}.$methodField$paramsCall);"
                    "kotlin.Double", "kotlin.Float" -> if (hasDefaults) "auto result = env->CallStaticDoubleMethod(g_rdmaCache.wrappersClazz, g_rdmaCache.$methodField, state->getObject()$paramsCall);" else "auto result = env->CallDoubleMethod(state->getObject(), g_rdmaCache.${cacheVar}.$methodField$paramsCall);"
                    "kotlin.Long" -> if (hasDefaults) "auto result = env->CallStaticLongMethod(g_rdmaCache.wrappersClazz, g_rdmaCache.$methodField, state->getObject()$paramsCall);" else "auto result = env->CallLongMethod(state->getObject(), g_rdmaCache.${cacheVar}.$methodField$paramsCall);"
                    else -> if (isObjectRef(method.returnType) || method.isList || method.isMap || method.returnFunctionType != null) {
                        if (hasDefaults) "auto jret = env->CallStaticObjectMethod(g_rdmaCache.wrappersClazz, g_rdmaCache.$methodField, state->getObject()$paramsCall);" else "auto jret = env->CallObjectMethod(state->getObject(), g_rdmaCache.${cacheVar}.$methodField$paramsCall);"
                    } else ""
                }
                out.write("    $callExpr\n")
                out.write("    checkAndThrowJs(env, r);\n")
                if (method.nullableReturn) {
                    out.write("    if (jret == nullptr) return jsi::Value::null();\n")
                }
                for (param in method.parameters) {
                    if (param.type == "kotlin.String") {
                        out.write("    env->DeleteLocalRef(j_${param.name});\n")
                    }
                }
                when (method.returnType) {
                    "kotlin.String" -> out.write("    auto ret = rdmaJStringToJs(env, r, jret); if (jret) env->DeleteLocalRef(jret); return ret;\n")
                    "kotlin.Int" -> out.write("    return jsi::Value((double)result);\n")
                    "kotlin.Boolean" -> out.write("    return jsi::Value(result == JNI_TRUE); // jboolean would pick Value(int)\n")
                    "kotlin.Double", "kotlin.Float" -> out.write("    return jsi::Value(result);\n")
                    "kotlin.Long" -> out.write("    return rdmaLongToJs(r, (long long)result); // guarded crossing\n")
                    else -> {
                        if (method.returnFunctionType != null) {
                            val ft = method.returnFunctionType!!.type as RdmaType.FunctionType
                            out.write("    auto ret = rdmaWrapNativeFunction(r, jvm, jret, \"${RdmaCallbackDescs.joined(ft.parameters)}\", \"${RdmaCallbackDescs.of(ft.returnType)}\");\n")
                            out.write("    if (jret) env->DeleteLocalRef(jret);\n")
                            out.write("    return ret;\n")
                        } else if (method.isList) {
                            out.write("    if (jret != nullptr) {\n")
                            out.write("        jobject globalRet = env->NewGlobalRef(jret);\n")
                            out.write("        env->DeleteLocalRef(jret);\n")
                            out.write("        return createListHandle(r, jvm, globalRet, \"${method.listElementType ?: ""}\");\n")
                            out.write("    }\n")
                            out.write("    return jsi::Value::null();\n")
                        } else if (method.isMap) {
                            out.write("    if (jret != nullptr) {\n")
                            out.write("        jobject globalRet = env->NewGlobalRef(jret);\n")
                            out.write("        env->DeleteLocalRef(jret);\n")
                            out.write("        return createMapHandle(r, jvm, globalRet, \"${method.mapKeyType ?: ""}\", \"${method.mapValueType ?: ""}\");\n")
                            out.write("    }\n")
                            out.write("    return jsi::Value::null();\n")
                        } else if (isEnumType(method.returnType)) {
                            out.write("    auto jname = (jstring)env->CallObjectMethod(jret, g_rdmaCache.enumName);\n")
                            out.write("    auto cstr = env->GetStringUTFChars(jname, nullptr); auto ret = jsi::String::createFromUtf8(r, cstr); env->ReleaseStringUTFChars(jname, cstr); env->DeleteLocalRef(jname);\n")
                            out.write("    env->DeleteLocalRef(jret);\n")
                            out.write("    return ret;\n")
                        } else {
                            val rdma = rdmaClassByName(method.returnType, allClasses)
                            if (rdma != null) {
                                out.write("    jobject globalRet = env->NewGlobalRef(jret);\n")
                                out.write("    env->DeleteLocalRef(jret);\n")
                                out.write("    return create${rdma.jniId}Wrapper(r, jvm, globalRet);\n")
                            } else {
                                out.write("    auto ret = wrapAny(r, jvm, jret);\n")
                                out.write("    env->DeleteLocalRef(jret);\n")
                                out.write("    return ret;\n")
                            }
                        }
                    }
                }
            }
            out.write("}\n")
        }

        out.write("""
// The shared prototype of every ${info.jniId} proxy (docs/design/runtime_rework.md §3.7):
// built once at bridge install; a proxy is `Object.create(proto)` + its NativeState.
// Intentionally leaked — it lives as long as the runtime.
static jsi::Object* g_${info.jniId}Proto = nullptr;

void register${info.jniId}Bridge(jsi::Runtime& rt, JavaVM* jvm) {
    jsi::Object proto(rt);
""")
        for (method in info.methods.filter { !it.isSuspend }) {
            val paramCount = method.parameters.size
            out.write("""
    {
        auto fn = jsi::Function::createFromHostFunction(
            rt, jsi::PropNameID::forAscii(rt, "${RdmaBridgeNames.function(method.name)}"), $paramCount,
            [jvm](jsi::Runtime& r, const jsi::Value& thisVal, const jsi::Value* args, size_t count) -> jsi::Value {
                return ${info.jniId}_method_${RdmaBridgeNames.function(method.name)}(r, jvm, thisVal, args, count);
            }
        );
        proto.setProperty(rt, "${RdmaBridgeNames.function(method.name)}", std::move(fn));
    }
""")
        }
        for (prop in info.properties) {
            val getterName = RdmaBridgeNames.getter(prop.name)
            out.write("""
    {
        auto fn = jsi::Function::createFromHostFunction(
            rt, jsi::PropNameID::forAscii(rt, "$getterName"), 0,
            [jvm](jsi::Runtime& r, const jsi::Value& thisVal, const jsi::Value* args, size_t count) -> jsi::Value {
                return ${info.jniId}_${getterName}(r, jvm, thisVal);
            }
        );
        proto.setProperty(rt, "$getterName", std::move(fn));
    }
""")
            if (prop.isMutable) {
                val setterName = RdmaBridgeNames.setter(prop.name)
                out.write("""
    {
        auto fn = jsi::Function::createFromHostFunction(
            rt, jsi::PropNameID::forAscii(rt, "$setterName"), 1,
            [jvm](jsi::Runtime& r, const jsi::Value& thisVal, const jsi::Value* args, size_t count) -> jsi::Value {
                return ${info.jniId}_${setterName}(r, jvm, thisVal, args, count);
            }
        );
        proto.setProperty(rt, "$setterName", std::move(fn));
    }
""")
            }
        }
        out.write("    g_${info.jniId}Proto = new jsi::Object(std::move(proto));\n}\n\n")

        if (info.constructors.isNotEmpty()) writeInstanceFactory(out, info)

        // Wrapper: creates JSI object around existing jobject (for @RDMA return values)
        val unwrap = if (info.nativeReplacement) """
    JNIEnv* env = nullptr;
    jvm->GetEnv((void**)&env, JNI_VERSION_1_6);
    const auto block = env->GetLongField(globalObj, g_rdmaCache.${info.jniId}_cache.classBlock);
    if (block) {
        auto instance = rdmaUnwrapClass(rt, block);
        env->DeleteGlobalRef(globalObj);
        return instance;
    }
""" else ""
        out.write("""jsi::Object create${info.jniId}Wrapper(jsi::Runtime& rt, JavaVM* jvm, jobject globalObj) {
$unwrap
    auto jsObj = jsi::Object::create(rt, jsi::Value(rt, *g_${info.jniId}Proto));
    jsObj.setNativeState(rt, std::make_shared<${info.jniId}NativeState>(jvm, globalObj));
    return jsObj;
}

""")

        out.write("$nsClose} // namespace rdma\n} // namespace facebook\n")
        out.close()
    }

    private fun writeInstanceFactory(out: BufferedWriter, info: RdmaClassInfo) {
        val cacheVar = "${info.jniId}_cache"
        out.write("""jsi::Object create${info.jniId}Instance(jsi::Runtime& rt, JavaVM* jvm, const jsi::Value* argv, size_t count) {
    const RdmaHostArgs args(rt, argv, count, ${(info.constructors.firstOrNull()?.parameters?.indexOfLast { !it.hasDefault } ?: -1) + 1});
    JNIEnv* env = nullptr;
    jvm->GetEnv((void**)&env, JNI_VERSION_1_6);
    JniLocalFrame localFrame_(env);
    if (!env) return jsi::Object(rt);

""")
        for (ctor in info.constructors) {
            val hasDefaults = ctor.parameters.any { it.hasDefault }
            if (hasDefaults) out.write("    int mask = 0;\n")
            var idx = 0
            for (param in ctor.parameters) {
                val type = JniTypeMapper.forType(param.type)
                val guarded = param.hasDefault
                if (type != null) {
                    if (guarded) {
                        val zero = when (param.type) {
                            "kotlin.Int" -> "0"
                            "kotlin.Long" -> "0"
                            "kotlin.Boolean" -> "false"
                            else -> "0.0"
                        }
                        val extract = ctorExtract(type, param, idx)
                        out.write("    ${type.cppType} cpp_${param.name} = $zero;\n")
                        out.write("    if (count > $idx && !args[$idx].isUndefined()) { cpp_${param.name} = $extract; } else { mask |= (1 << $idx); }\n")
                    } else {
                        val extract = ctorExtract(type, param, idx)
                        out.write("    ${type.cppType} cpp_${param.name} = $extract;\n")
                    }
                } else if (param.isList) {
                    val elemType = param.listElementType ?: "kotlin.Any"
                    out.write("    jobject arg_${param.name} = nullptr;\n")
                    out.write("    if (${if (guarded) "count > $idx && !args[$idx].isUndefined() && " else ""}!args[$idx].isNull()) {\n")
                    out.write("        auto listObj_${param.name} = args[$idx].asObject(rt);\n")
                    out.write("            arg_${param.name} = materializeArray(env, rt, jvm, listObj_${param.name}, \"$elemType\");\n")
                    out.write("    }\n")
                    if (guarded) out.write("    if (count <= $idx || args[$idx].isUndefined()) mask |= (1 << $idx);\n")
                } else if (param.isMap) {
                    val keyType = param.mapKeyType ?: "kotlin.Any"
                    val valueType = param.mapValueType ?: "kotlin.Any"
                    out.write("    jobject arg_${param.name} = nullptr;\n")
                    out.write("    if (${if (guarded) "count > $idx && !args[$idx].isUndefined() && " else ""}!args[$idx].isNull()) {\n")
                    out.write("        auto mapObj_${param.name} = args[$idx].asObject(rt);\n")
                    out.write("            arg_${param.name} = materializeMap(env, rt, jvm, mapObj_${param.name}, \"$keyType\", \"$valueType\");\n")
                    out.write("    }\n")
                    if (guarded) out.write("    if (count <= $idx || args[$idx].isUndefined()) mask |= (1 << $idx);\n")
                } else if (param.functionType != null) {
                    out.write(lambdaArg(param, idx, guarded))
                } else if (isEnumType(param.type)) {
                    val enumName = jniId(param.type)
                    out.write("    jobject arg_${param.name} = nullptr;\n")
                    out.write("    if (${if (guarded) "count > $idx && !args[$idx].isUndefined() && " else ""}!args[$idx].isNull() && args[$idx].isString()) {\n")
                    out.write("        std::string cpp_${param.name} = args[$idx].getString(rt).utf8(rt);\n")
                    out.write("        jstring j_${param.name} = env->NewStringUTF(cpp_${param.name}.c_str());\n")
                    out.write("        arg_${param.name} = env->CallStaticObjectMethod(g_rdmaCache.enum_${enumName}_clazz, g_rdmaCache.enum_${enumName}_valueOf, j_${param.name});\n")
                    out.write("        env->DeleteLocalRef(j_${param.name});\n")
                    out.write("        checkAndThrowJs(env, rt);\n")
                    out.write("    }\n")
                    if (guarded) out.write("    if (count <= $idx || args[$idx].isUndefined()) mask |= (1 << $idx);\n")
                } else if (isObjectRef(param.type)) {
                    out.write("    jobject arg_${param.name} = nullptr;\n")
                    out.write("    if (${if (guarded) "count > $idx && !args[$idx].isUndefined() && " else ""}!args[$idx].isNull()) {\n")
                    out.write("        arg_${param.name} = rdmaJsToJniTyped(env, rt, jvm, args[$idx], \"${param.type}\");\n")
                    out.write("    }\n")
                    if (guarded) out.write("    if (count <= $idx || args[$idx].isUndefined()) mask |= (1 << $idx);\n")
                }
                idx++
            }
            for (param in ctor.parameters) {
                if (param.type == "kotlin.String") {
                    out.write(jstringFromArg("j_${param.name}", ctor.parameters.indexOf(param), "rt", param.nullable))
                }
            }
            val params = ctor.parameters.joinToString(", ") { param ->
                when (param.type) {
                    "kotlin.String" -> "j_${param.name}"
                    "kotlin.Int" -> "(jint)cpp_${param.name}"
                    "kotlin.Boolean" -> "(jboolean)cpp_${param.name}"
                    "kotlin.Double", "kotlin.Float" -> "(jdouble)cpp_${param.name}"
                    "kotlin.Long" -> "(jlong)cpp_${param.name}"
                    else -> when {
                        param.isList -> "arg_${param.name}"
                        param.isMap -> "arg_${param.name}"
                        param.functionType != null -> "arg_${param.name}"
                        isObjectRef(param.type) -> "arg_${param.name}"
                        else -> "nullptr"
                    }
                }
            }
            if (hasDefaults) {
                val callArgs = if (params.isEmpty()) "mask" else "$params, mask"
                out.write("    jobject localObj = env->CallStaticObjectMethod(g_rdmaCache.wrappersClazz, g_rdmaCache.ctor_${info.jniId}_rdma, $callArgs);\n")
            } else {
                out.write("    jobject localObj = env->NewObject(g_rdmaCache.${cacheVar}.clazz, g_rdmaCache.${cacheVar}.constructor${if (params.isNotEmpty()) ", $params" else ""});\n")
            }
            for (param in ctor.parameters) {
                if (param.type == "kotlin.String") {
                    out.write("    env->DeleteLocalRef(j_${param.name});\n")
                }
            }
            out.write("    jobject globalObj = env->NewGlobalRef(localObj);\n")
            out.write("    env->DeleteLocalRef(localObj);\n\n")
        }
        out.write("    return create${info.jniId}Wrapper(rt, jvm, globalObj);\n}\n\n")
    }

    private fun generateBridge(infos: List<RdmaClassInfo>, functions: List<RdmaFunctionInfo>, enums: List<RdmaEnumInfo>, ids: JniEntryIds) {
        val out = output("RdmaBridge$fileSuffix.h", "RdmaBridge$fileSuffix.h").bufferedWriter()
        out.write("""#pragma once
#include <jsi/jsi.h>
#include <jni.h>

namespace facebook {
namespace rdma {
$nsOpen
// Installed into the shared `RDMA` namespace by the generic runtime, via the
// user-bridge hook (see RdmaCompose.h / rdmaSetUserBridgeInstaller).
void installUserBridge(jsi::Runtime& rt, JavaVM* jvm, jsi::Object& rdma);

// Initializes all JNI caches (FindClass/GetMethodID) for the user bridge on the
// UI thread. Registered via rdmaSetUserBridgeJniInit and invoked from
// initRdmaComposeJniCache() before the Hermes thread starts.
void initUserBridgeJniCaches(JNIEnv* env);

// Wraps an existing JVM object into a JSI proxy by class name. Registered via
// rdmaSetObjectWrapper and invoked by the generic runtime to marshal @RDMA
// objects returned through service-lambda arguments and List elements. Takes
// ownership of the passed jobject (converts it to a global ref).
jsi::Value wrapUserObject(jsi::Runtime& rt, JavaVM* jvm, jobject obj);

// Creates a subclass instance for the given class name, dispatching to this
// module's `create<X>Instance`. Returns `undefined` if the class does not belong
// to this module (the aggregate bridge chains these across modules).
jsi::Value createWithOverrides(jsi::Runtime& rt, JavaVM* jvm, const std::string& className, const jsi::Array& ctorArgs, const jsi::Object& overrides);

$nsClose} // namespace rdma
} // namespace facebook
""")
        out.close()

        val cpp = output("RdmaBridge$fileSuffix.cpp", "RdmaBridge$fileSuffix.cpp").bufferedWriter()
        cpp.write("""#include "RdmaBridge$fileSuffix.h"
#include "RdmaJniCache$fileSuffix.h"
#include "RdmaVtable.h"
#include "RdmaPackageObject.h"
#include "ListHandle.h"
#include "MapHandle.h"
#include "RdmaCompose.h"
#include <RdmaHostArgs.h>
#include <RdmaClassObjects.h>
#include "RdmaWidgetBridge$fileSuffix.h"
""")
        for (info in infos) {
            cpp.write("#include \"${ids.proxyFile(info, fileSuffix)}.h\"\n")
        }
        cpp.write("""
#include <android/log.h>

#define LOG_TAG "RdmaBridge"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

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
                cpp.write(staticImpl(info, StaticInfo(method.name, method.returnType, method.nullableReturn), infos, "static_method_${method.name}"))
            }
        }
        cpp.write("""
void initUserBridgeJniCaches(JNIEnv* env) {
    JavaVM* jvm = nullptr;
    env->GetJavaVM(&jvm);
    g_rdmaCache.jvm = jvm;
    initJniCache(env);
    initWidgetJniCache(env);
}

${enumHostFunctions(enums)}

void installUserBridge(jsi::Runtime& rt, JavaVM* jvm, jsi::Object& rdma) {
    LOGI("Initializing RDMA user bridge...");

""")
        cpp.write(packageLocals(infos.map { it.packageName } + functions.map { it.kotlinPackage } + enums.map { it.packageName }))
        for (info in infos) {
            cpp.write("    register${info.jniId}Bridge(rt, jvm);\n")
        }
        for (info in infos.filter { it.nativeReplacement }) {
            cpp.write("""
    rdmaRegisterClassShell("${info.qualifiedName}", [jvm](jsi::Runtime& r, int64_t block) -> void* {
        JNIEnv* env = nullptr;
        jvm->GetEnv((void**)&env, JNI_VERSION_1_6);
        auto shell = env->CallStaticObjectMethod(g_rdmaCache.classShellsClazz, g_rdmaCache.${info.jniId}_cache.shellFactory, (jlong)block);
        checkAndThrowJs(env, r);
        return shell;
    });
""")
        }

        for (info in infos.filter { it.constructors.isNotEmpty() }) {
            val createFnName = RdmaBridgeNames.factory(info.className)
            val paramCount = info.constructors.firstOrNull()?.parameters?.size ?: 0
            cpp.write("""
    {
        auto createFn = jsi::Function::createFromHostFunction(
            rt, jsi::PropNameID::forAscii(rt, "$createFnName"), $paramCount,
            [jvm](jsi::Runtime& r, const jsi::Value& thisVal, const jsi::Value* args, size_t count) -> jsi::Value {
                return create${info.jniId}Instance(r, jvm, args, count);
            }
        );
        ${packageLocal(info.packageName)}.setProperty(rt, "$createFnName", std::move(createFn));
    }
""")
        }
        for (fn in functions.filter { !it.suspend }) {
            cpp.write(functionRegistration(fn))
        }
        for (fn in functions.filter { it.suspend }) {
            cpp.write(suspendFunctionRegistration(fn))
        }
        for (info in infos) {
            for (m in info.methods.filter { it.isSuspend }) {
                cpp.write(suspendMethodRegistration(info, m))
            }
        }
        for (info in infos) {
            for (static in info.statics) {
                cpp.write(staticRegistration(info, static))
            }
            for (method in info.staticMethods) {
                cpp.write(staticRegistration(info, StaticInfo(method.name, method.returnType, method.nullableReturn)))
            }
        }
        for (e in enums) {
            val operations = listOf(
                "ordinal" to RdmaBridgeNames.enumOrdinal(e.enumName),
                "valueof" to RdmaBridgeNames.enumValueOf(e.enumName),
            )
            for ((suffix, jsName) in operations) {
                cpp.write("""
    {
        auto fn = jsi::Function::createFromHostFunction(
            rt, jsi::PropNameID::forAscii(rt, "$jsName"), 1,
            [jvm](jsi::Runtime& r, const jsi::Value&, const jsi::Value* args, size_t count) -> jsi::Value {
                return rdma_enum_${e.jniId}_$suffix(r, jvm, args, count);
            }
        );
        ${packageLocal(e.packageName)}.setProperty(rt, "$jsName", std::move(fn));
    }
""")
            }
        }
        cpp.write("""
    installRdmaWidgetBridge(rt, jvm, rdma);
    LOGI("RDMA user bridge installed successfully");
}

jsi::Value createWithOverrides(jsi::Runtime& rt, JavaVM* jvm, const std::string& className, const jsi::Array& ctorArgs, const jsi::Object& overrides) {
    size_t argCount = ctorArgs.size(rt);
    std::vector<jsi::Value> argsVec;
    argsVec.reserve(argCount);
    for (size_t i = 0; i < argCount; i++) {
        argsVec.push_back(ctorArgs.getValueAtIndex(rt, i));
    }
""")
        for (info in infos.filter { it.constructors.isNotEmpty() }) {
            val openMethodCount = info.methods.count { it.isOpen }
            cpp.write("""
    if (className == "${info.qualifiedName}") {
        const jsi::Value* argsPtr = argsVec.empty() ? nullptr : argsVec.data();
        auto jsObj = create${info.jniId}Instance(rt, jvm, argsPtr, argCount);
        auto* vt = new RdmaVtable(&rt, ${openMethodCount});
        auto objNames = overrides.getPropertyNames(rt);
        for (size_t i = 0; i < objNames.size(rt); i++) {
            auto name = objNames.getValueAtIndex(rt, i).getString(rt).utf8(rt);
            auto func = overrides.getProperty(rt, name.c_str()).asObject(rt).asFunction(rt);
""")
            for (method in info.methods.filter { it.isOpen }) {
                cpp.write("""            if (name == "${method.name}") vt->entries[${method.vtableId}] = std::make_shared<jsi::Function>(std::move(func));
""")
            }
            cpp.write("""        }
        JNIEnv* env = nullptr;
        jvm->GetEnv((void**)&env, JNI_VERSION_1_6);
    JniLocalFrame localFrame_(env);
        auto state = std::static_pointer_cast<${info.jniId}NativeState>(jsObj.getNativeState(rt));
        jfieldID vtableField = env->GetFieldID(g_rdmaCache.${info.jniId}_cache.clazz, "__vtable", "J");
        env->SetLongField(state->getObject(), vtableField, (jlong)vt);
        state->vtable_ = vt;
        return jsObj;
    }
""")
        }
        cpp.write("""
    return jsi::Value::undefined();
}

jsi::Value wrapUserObject(jsi::Runtime& rt, JavaVM* jvm, jobject obj) {
    if (!obj) return jsi::Value::null();
    JNIEnv* env = getEnv(jvm);
    if (!env) return jsi::Value::undefined();
    // Exact-class dispatch against the cached class refs: one GetObjectClass and a
    // pointer compare per class — no FindClass / Class.getName / string compare
    // (docs/design/runtime_rework.md §3.7).
    jclass objClass = env->GetObjectClass(obj);
    jsi::Value result = jsi::Value::undefined();
""")
        for (info in infos) {
            val cv = "${info.jniId}_cache"
            cpp.write("""    if (result.isUndefined() && g_rdmaCache.$cv.clazz && env->IsSameObject(objClass, g_rdmaCache.$cv.clazz)) {
        result = create${info.jniId}Wrapper(rt, jvm, env->NewGlobalRef(obj));
    }
""")
        }
        cpp.write("""    env->DeleteLocalRef(objClass);
    return result;
}

$nsClose} // namespace rdma
} // namespace facebook
""")
        cpp.close()
    }

    private fun functionImpl(fn: RdmaFunctionInfo, allClasses: List<RdmaClassInfo>): String {
        val sb = StringBuilder()
        val hasDefaults = fn.parameters.any { it.hasDefault }
        sb.append("""
static jsi::Value rdma_fn_${fn.jniId}(jsi::Runtime& r, JavaVM* jvm, const jsi::Value* argv, size_t count) {
    const RdmaHostArgs args(r, argv, count, ${fn.parameters.indexOfLast { !it.hasDefault } + 1});
    JNIEnv* env = nullptr;
    jvm->GetEnv((void**)&env, JNI_VERSION_1_6);
    JniLocalFrame localFrame_(env);
    if (!env) return jsi::Value::undefined();
""")
        if (hasDefaults) sb.append("    int mask = 0;\n")
        fn.parameters.forEachIndexed { i, p ->
            sb.append(functionParamExtraction(p, i, allClasses, p.hasDefault))
        }
        val argsStr = fn.parameters.joinToString(", ") { callArg(it) }
        val parts = mutableListOf<String>()
        if (argsStr.isNotEmpty()) parts.add(argsStr)
        if (hasDefaults) parts.add("mask")
        val callSuffix = if (parts.isEmpty()) "" else ", " + parts.joinToString(", ")
        val marshaling = functionReturnMarshaling(fn, allClasses, callSuffix)
            .let {
                if (hasDefaults) {
                    it.replace("fn_${fn.jniId}_method", "fn_${fn.jniId}_rdma")
                        .replace("fn_${fn.jniId}_clazz", "wrappersClazz")
                } else {
                    it
                }
            }
        sb.append(marshaling)
        sb.append("}\n\n")
        return sb.toString()
    }

    private fun functionRegistration(fn: RdmaFunctionInfo): String = """
    {
        auto fn = jsi::Function::createFromHostFunction(
            rt, jsi::PropNameID::forAscii(rt, "${RdmaBridgeNames.function(fn.name)}"), ${fn.parameters.size},
            [jvm](jsi::Runtime& r, const jsi::Value&, const jsi::Value* args, size_t count) -> jsi::Value {
                return rdma_fn_${fn.jniId}(r, jvm, args, count);
            }
        );
        ${packageLocal(fn.kotlinPackage)}.setProperty(rt, "${RdmaBridgeNames.function(fn.name)}", std::move(fn));
    }
"""

    private fun staticJsName(info: RdmaClassInfo, static: StaticInfo): String =
        RdmaBridgeNames.staticMember(info.className, static.name)

    // ---------------------------------------------------------------- suspend

    private fun suspendFunctionImpl(fn: RdmaFunctionInfo, allClasses: List<RdmaClassInfo>): String {
        val sb = StringBuilder()
        val typeDesc = typeName(fn.returnType)
        val hasDefaults = fn.parameters.any { it.hasDefault }
        sb.append("""
static jsi::Value rdma_suspend_fn_${fn.jniId}(jsi::Runtime& r, JavaVM* jvm, const jsi::Value* argv, size_t count) {
    const RdmaHostArgs args(r, argv, count, ${fn.parameters.indexOfLast { !it.hasDefault } + 2});
    JNIEnv* env = nullptr;
    jvm->GetEnv((void**)&env, JNI_VERSION_1_6);
    JniLocalFrame localFrame_(env);
    if (!env) return jsi::Value::undefined();
    jlong completionId = (jlong)args[0].getNumber();
    if (!rdmaRegisterSuspendResultType(completionId, "$typeDesc")) return jsi::Value::undefined();
""")
        if (hasDefaults) sb.append("    int mask = 0;\n")
        fn.parameters.forEachIndexed { i, p ->
            sb.append(functionParamExtraction(p, i + 1, allClasses, guarded = p.hasDefault, maskBit = i))
        }
        val argsStr = fn.parameters.joinToString(", ") { callArg(it) }
        val parts = mutableListOf<String>()
        if (argsStr.isNotEmpty()) parts.add(argsStr)
        if (hasDefaults) parts.add("mask")
        val callSuffix = if (parts.isEmpty()) "" else ", " + parts.joinToString(", ")
        sb.append("    env->CallStaticVoidMethod(g_rdmaCache.suspendClazz, g_rdmaCache.suspend_fn_${fn.jniId}Async, completionId$callSuffix);\n")
        sb.append("    checkAndThrowJs(env, r);\n")
        fn.parameters.filter { (it.type.type as? RdmaType.Primitive)?.fqn == "kotlin.String" }
            .forEach { sb.append("    env->DeleteLocalRef(j_${it.name});\n") }
        sb.append("    return jsi::Value::undefined();\n}\n\n")
        return sb.toString()
    }

    private fun suspendMethodImpl(cls: RdmaClassInfo, m: MethodInfo, allClasses: List<RdmaClassInfo>): String {
        val sb = StringBuilder()
        val typeDesc = methodTypeDesc(m)
        val hasDefaults = m.parameters.any { it.hasDefault }
        sb.append("""
static jsi::Value rdma_suspend_method_${cls.jniId}_${m.name}(jsi::Runtime& r, JavaVM* jvm, const jsi::Value* argv, size_t count) {
    const RdmaHostArgs args(r, argv, count, ${m.parameters.indexOfLast { !it.hasDefault } + 3});
    JNIEnv* env = nullptr;
    jvm->GetEnv((void**)&env, JNI_VERSION_1_6);
    JniLocalFrame localFrame_(env);
    if (!env) return jsi::Value::undefined();
    jlong completionId = (jlong)args[0].getNumber();
    if (!rdmaRegisterSuspendResultType(completionId, "$typeDesc")) return jsi::Value::undefined();
    auto recvObj = args[1].asObject(r);
    auto recvState = std::static_pointer_cast<RdmaObjectNativeState>(recvObj.getNativeState(r));
    jobject receiver = recvState->getObject();
""")
        if (hasDefaults) sb.append("    int mask = 0;\n")
        m.parameters.forEachIndexed { i, p ->
            sb.append(suspendMethodParamExtraction(p, i + 2, p.hasDefault, i))
        }
        m.parameters.filter { it.type == "kotlin.String" }.forEachIndexed { i, p ->
            sb.append(jstringFromArg("j_${p.name}", i + 2, "r", p.nullable))
        }
        val paramsCall = m.parameters.joinToString(", ") { callArgMethodParam(it) }
        val parts = mutableListOf<String>()
        if (paramsCall.isNotEmpty()) parts.add(paramsCall)
        if (hasDefaults) parts.add("mask")
        val callSuffix = if (parts.isEmpty()) "" else ", " + parts.joinToString(", ")
        sb.append("    env->CallStaticVoidMethod(g_rdmaCache.suspendClazz, g_rdmaCache.suspend_${cls.jniId}_${m.name}Async, completionId, receiver$callSuffix);\n")
        sb.append("    checkAndThrowJs(env, r);\n")
        m.parameters.filter { it.type == "kotlin.String" }.forEach { sb.append("    env->DeleteLocalRef(j_${it.name});\n") }
        sb.append("    return jsi::Value::undefined();\n}\n\n")
        return sb.toString()
    }

    private fun suspendFunctionRegistration(fn: RdmaFunctionInfo): String = """
    {
        auto fn = jsi::Function::createFromHostFunction(
            rt, jsi::PropNameID::forAscii(rt, "${RdmaBridgeNames.async(fn.name)}"), ${fn.parameters.size + 1},
            [jvm](jsi::Runtime& r, const jsi::Value&, const jsi::Value* args, size_t count) -> jsi::Value {
                return rdma_suspend_fn_${fn.jniId}(r, jvm, args, count);
            }
        );
        ${packageLocal(fn.kotlinPackage)}.setProperty(rt, "${RdmaBridgeNames.async(fn.name)}", std::move(fn));
    }
"""

    private fun suspendMethodRegistration(cls: RdmaClassInfo, m: MethodInfo): String = """
    {
        auto fn = jsi::Function::createFromHostFunction(
            rt, jsi::PropNameID::forAscii(rt, "${RdmaBridgeNames.asyncMethod(cls.className, m.name)}"), ${m.parameters.size + 2},
            [jvm](jsi::Runtime& r, const jsi::Value&, const jsi::Value* args, size_t count) -> jsi::Value {
                return rdma_suspend_method_${cls.jniId}_${m.name}(r, jvm, args, count);
            }
        );
        ${packageLocal(cls.packageName)}.setProperty(rt, "${RdmaBridgeNames.asyncMethod(cls.className, m.name)}", std::move(fn));
    }
"""

    /**
     * A `jstring` for String argument [index], built from the JS value through UTF-16 so any text
     * crosses intact (JNI's modified UTF-8 mangles emoji and stops at U+0000). A missing,
     * `undefined` or `null` argument gives `nullptr` for a nullable String and `""` for an omitted
     * defaulted one (the mask replaces it); a non-null parameter was already checked.
     */
    /** A constructor argument; a nullable String may be `null` (its jstring is built later). */
    private fun ctorExtract(type: JniTypeMapper.JniType, param: ParameterInfo, idx: Int): String =
        if (param.type == "kotlin.String" && param.nullable) "(args[$idx].isString() ? args[$idx].getString(rt).utf8(rt) : std::string())"
        else type.jsExtract(idx, "rt")

    private fun jstringFromArg(name: String, index: Int, rt: String, nullable: Boolean): String {
        // An omitted defaulted non-null String still needs a value for the JVM wrapper's
        // non-null parameter (the mask makes it use the default).
        val missing = if (nullable) "nullptr" else "env->NewStringUTF(\"\")"
        return "    jstring $name = (count > $index && args[$index].isString()) ? rdmaNewJString(env, $rt, args[$index].getString($rt)) : $missing;\n"
    }

    private fun suspendMethodParamExtraction(p: ParameterInfo, idx: Int, guarded: Boolean = false, maskBit: Int = idx): String {
        fun maskLine(): String = if (guarded) "    if (args[$idx].isUndefined()) mask |= (1 << $maskBit);\n" else ""
        fun notUndef() = if (guarded) "!args[$idx].isUndefined() && " else ""
        val type = JniTypeMapper.forType(p.type)
        if (type != null) {
            if (p.type == "kotlin.String") {
                // String crosses as std::string; the suspend method body uses `r` (not `rt`).
                if (guarded) {
                    return "    std::string cpp_${p.name};\n" +
                        "    if (!args[$idx].isUndefined()) { cpp_${p.name} = args[$idx].isNull() ? \"\" : args[$idx].getString(r).utf8(r); } else { mask |= (1 << $maskBit); }\n"
                }
                if (p.nullable) {
                    return "    std::string cpp_${p.name} = args[$idx].isNull() ? \"\" : args[$idx].getString(r).utf8(r);\n"
                }
                return "    std::string cpp_${p.name} = args[$idx].getString(r).utf8(r);\n"
            }
            if (guarded) {
                val decl = when (type.cppType) {
                    "bool" -> "    bool cpp_${p.name} = false;\n"
                    "int" -> "    int cpp_${p.name} = 0;\n"
                    "long" -> "    long cpp_${p.name} = 0;\n"
                    "long long" -> "    long long cpp_${p.name} = 0;\n"
                    "double" -> "    double cpp_${p.name} = 0.0;\n"
                    "float" -> "    float cpp_${p.name} = 0.0f;\n"
                    else -> "    ${type.cppType} cpp_${p.name} = ${type.cppType}();\n"
                }
                return decl +
                    "    if (!args[$idx].isUndefined()) { cpp_${p.name} = ${type.jsExtract(idx, "r")}; } else { mask |= (1 << $maskBit); }\n"
            }
            if (p.nullable) {
                return "    ${type.cppType} cpp_${p.name} = args[$idx].isNull() ? ${type.cppType}() : (${type.jsExtract(idx, "r")});\n"
            }
            return "    ${type.cppType} cpp_${p.name} = ${type.jsExtract(idx, "r")};\n"
        }
        if (isEnumType(p.type)) {
            val enumName = jniId(p.type)
            return "    jobject arg_${p.name} = nullptr;\n" +
                "    if (${notUndef()}!args[$idx].isNull()) {\n" +
                "        std::string cpp_${p.name} = args[$idx].getString(r).utf8(r);\n" +
                "        jstring j_${p.name} = env->NewStringUTF(cpp_${p.name}.c_str());\n" +
                "        arg_${p.name} = env->CallStaticObjectMethod(g_rdmaCache.enum_${enumName}_clazz, g_rdmaCache.enum_${enumName}_valueOf, j_${p.name});\n" +
                "        env->DeleteLocalRef(j_${p.name});\n" +
                "        checkAndThrowJs(env, r);\n" +
                "    }\n" +
                maskLine()
        }
        if (p.isList) {
            return "    jobject arg_${p.name} = nullptr;\n" +
                "    if (${notUndef()}!args[$idx].isNull()) {\n" +
                "        auto listObj = args[$idx].asObject(r);\n" +
                "            arg_${p.name} = materializeArray(env, r, jvm, listObj, \"${p.listElementType ?: ""}\");\n" +
                "    }\n" +
                maskLine()
        }
        if (p.isMap) {
            return "    jobject arg_${p.name} = nullptr;\n" +
                "    if (${notUndef()}!args[$idx].isNull()) {\n" +
                "        auto mapObj = args[$idx].asObject(r);\n" +
                "            arg_${p.name} = materializeMap(env, r, jvm, mapObj, \"${p.mapKeyType ?: ""}\", \"${p.mapValueType ?: ""}\");\n" +
                "    }\n" +
                maskLine()
        }
        return "    jobject arg_${p.name} = nullptr;\n" +
            "    if (${notUndef()}!args[$idx].isNull()) {\n" +
            "        arg_${p.name} = rdmaJsToJniTyped(env, r, jvm, args[$idx], \"${p.type}\");\n" +
            "    }\n" + maskLine()
    }

    private fun callArgMethodParam(p: ParameterInfo): String = when (p.type) {
        "kotlin.String" -> "j_${p.name}"
        "kotlin.Int" -> "(jint)cpp_${p.name}"
        "kotlin.Boolean" -> "(jboolean)cpp_${p.name}"
        "kotlin.Double", "kotlin.Float" -> "(jdouble)cpp_${p.name}"
        "kotlin.Long" -> "(jlong)cpp_${p.name}"
        else -> when {
            p.isList || p.isMap -> "arg_${p.name}"
            isObjectRef(p.type) -> "arg_${p.name}"
            else -> "nullptr"
        }
    }

    private fun methodTypeDesc(m: MethodInfo): String = when {
        m.isList -> RdmaTypeDescFormat.list(m.listElementType ?: "kotlin.Any")
        m.isMap -> RdmaTypeDescFormat.map(m.mapKeyType ?: "kotlin.Any", m.mapValueType ?: "kotlin.Any")
        else -> m.returnType
    }

    /**
     * Host functions backing the plugin-side enum member bridges: `<enum>Ordinal(entry)`
     * and `<enum>ValueOf(name)`. Both validate through the kernel's `valueOf`, so an
     * invalid name surfaces as a JS error (the kernel throws IllegalArgumentException).
     */
    private fun enumHostFunctions(enums: List<RdmaEnumInfo>): String {
        if (enums.isEmpty()) return ""
        val sb = StringBuilder()
        for (e in enums) {
            val n = e.jniId
            sb.append("""
static jsi::Value rdma_enum_${n}_ordinal(jsi::Runtime& r, JavaVM* jvm, const jsi::Value* args, size_t count) {
    JNIEnv* env = nullptr;
    jvm->GetEnv((void**)&env, JNI_VERSION_1_6);
    JniLocalFrame localFrame_(env);
    if (!env || count < 1) return jsi::Value::undefined();
    std::string name = args[0].isNull() ? "" : args[0].getString(r).utf8(r);
    jstring jname = env->NewStringUTF(name.c_str());
    jobject entry = env->CallStaticObjectMethod(g_rdmaCache.enum_${n}_clazz, g_rdmaCache.enum_${n}_valueOf, jname);
    env->DeleteLocalRef(jname);
    checkAndThrowJs(env, r);
    auto result = env->CallIntMethod(entry, g_rdmaCache.enumOrdinal);
    return jsi::Value((double)result);
}

static jsi::Value rdma_enum_${n}_valueof(jsi::Runtime& r, JavaVM* jvm, const jsi::Value* args, size_t count) {
    JNIEnv* env = nullptr;
    jvm->GetEnv((void**)&env, JNI_VERSION_1_6);
    JniLocalFrame localFrame_(env);
    if (!env || count < 1) return jsi::Value::undefined();
    std::string name = args[0].isNull() ? "" : args[0].getString(r).utf8(r);
    jstring jname = env->NewStringUTF(name.c_str());
    jobject entry = env->CallStaticObjectMethod(g_rdmaCache.enum_${n}_clazz, g_rdmaCache.enum_${n}_valueOf, jname);
    env->DeleteLocalRef(jname);
    checkAndThrowJs(env, r);
    auto jret = (jstring)env->CallObjectMethod(entry, g_rdmaCache.enumName);
    auto cstr = env->GetStringUTFChars(jret, nullptr);
    auto ret = jsi::String::createFromUtf8(r, cstr);
    env->ReleaseStringUTFChars(jret, cstr);
    env->DeleteLocalRef(jret);
    return ret;
}

""")
        }
        return sb.toString()
    }

    private fun staticImpl(
        info: RdmaClassInfo,
        static: StaticInfo,
        allClasses: List<RdmaClassInfo>,
        jniMethod: String = "static_get_${static.name}",
    ): String {
        val cacheVar = "${info.jniId}_cache"
        val body = when {
            static.type == "kotlin.Unit" -> {
                """
    jobject companion = env->GetStaticObjectField(g_rdmaCache.$cacheVar.clazz, g_rdmaCache.$cacheVar.companionField);
    env->CallVoidMethod(companion, g_rdmaCache.$cacheVar.$jniMethod);
    env->DeleteLocalRef(companion);
    return jsi::Value::undefined();
"""
            }
            isEnumType(static.type) -> {
                val nullCheck = if (static.nullable) {
                    "    if (jret == nullptr) { env->DeleteLocalRef(companion); return jsi::Value::null(); }\n"
                } else ""
                """
    jobject companion = env->GetStaticObjectField(g_rdmaCache.$cacheVar.clazz, g_rdmaCache.$cacheVar.companionField);
    jobject jret = env->CallObjectMethod(companion, g_rdmaCache.$cacheVar.$jniMethod);
$nullCheck    auto jname = (jstring)env->CallObjectMethod(jret, g_rdmaCache.enumName);
    auto cstr = env->GetStringUTFChars(jname, nullptr);
    auto ret = jsi::String::createFromUtf8(r, cstr);
    env->ReleaseStringUTFChars(jname, cstr);
    env->DeleteLocalRef(jname);
    env->DeleteLocalRef(jret);
    env->DeleteLocalRef(companion);
    return ret;
"""
            }
            isObjectRef(static.type) -> {
                val rdma = rdmaClassByName(static.type, allClasses)
                val nullCheck = if (static.nullable) {
                    "    if (jret == nullptr) { env->DeleteLocalRef(companion); return jsi::Value::null(); }\n"
                } else ""
                val wrapExpr = if (rdma != null) {
                    "    jobject globalRet = env->NewGlobalRef(jret);\n" +
                        "    env->DeleteLocalRef(jret);\n" +
                        "    env->DeleteLocalRef(companion);\n" +
                        "    return create${rdma.jniId}Wrapper(r, jvm, globalRet);\n"
                } else {
                    "    auto ret = wrapAny(r, jvm, jret);\n" +
                        "    env->DeleteLocalRef(jret);\n" +
                        "    env->DeleteLocalRef(companion);\n" +
                        "    return ret;\n"
                }
                """
    jobject companion = env->GetStaticObjectField(g_rdmaCache.$cacheVar.clazz, g_rdmaCache.$cacheVar.companionField);
    jobject jret = env->CallObjectMethod(companion, g_rdmaCache.$cacheVar.$jniMethod);
$nullCheck$wrapExpr"""
            }
            static.type == "kotlin.String" -> {
                val nullCheck = if (static.nullable) {
                    "    if (jret == nullptr) { env->DeleteLocalRef(companion); return jsi::Value::null(); }\n"
                } else ""
                """
    jobject companion = env->GetStaticObjectField(g_rdmaCache.$cacheVar.clazz, g_rdmaCache.$cacheVar.companionField);
    auto jret = (jstring)env->CallObjectMethod(companion, g_rdmaCache.$cacheVar.$jniMethod);
$nullCheck    auto ret = rdmaJStringToJs(env, r, jret);
    if (jret) env->DeleteLocalRef(jret);
    env->DeleteLocalRef(companion);
    return ret;
"""
            }
            else -> {
                val call = when (static.type) {
                    "kotlin.Int" -> "env->CallIntMethod(companion, g_rdmaCache.$cacheVar.$jniMethod)"
                    "kotlin.Boolean" -> "env->CallBooleanMethod(companion, g_rdmaCache.$cacheVar.$jniMethod)"
                    "kotlin.Long" -> "env->CallLongMethod(companion, g_rdmaCache.$cacheVar.$jniMethod)"
                    else -> "env->CallDoubleMethod(companion, g_rdmaCache.$cacheVar.$jniMethod)"
                }
                val wrap = when (static.type) {
                    "kotlin.Boolean" -> "$call"
                    // Guarded Long crossing: the helper returns a jsi::Value already
                    // (moved into the outer Value; docs/design/type_descriptors.md).
                    "kotlin.Long" -> "rdmaLongToJs(r, (long long)($call))"
                    else -> "(double)$call"
                }
                """
    jobject companion = env->GetStaticObjectField(g_rdmaCache.$cacheVar.clazz, g_rdmaCache.$cacheVar.companionField);
    auto result = $call;
    env->DeleteLocalRef(companion);
    return jsi::Value($wrap);
"""
            }
        }
        return """
static jsi::Value rdma_static_${info.jniId}_${static.name}(jsi::Runtime& r, JavaVM* jvm) {
    JNIEnv* env = nullptr;
    jvm->GetEnv((void**)&env, JNI_VERSION_1_6);
    JniLocalFrame localFrame_(env);
    if (!env) return jsi::Value::undefined();
$body}
"""
    }

    private fun staticRegistration(info: RdmaClassInfo, static: StaticInfo): String = """
    {
        auto fn = jsi::Function::createFromHostFunction(
            rt, jsi::PropNameID::forAscii(rt, "${staticJsName(info, static)}"), 0,
            [jvm](jsi::Runtime& r, const jsi::Value&, const jsi::Value* args, size_t count) -> jsi::Value {
                return rdma_static_${info.jniId}_${static.name}(r, jvm);
            });
        ${packageLocal(info.packageName)}.setProperty(rt, "${staticJsName(info, static)}", std::move(fn));
    }
"""

    private fun functionParamExtraction(p: RdmaParameterInfo, i: Int, allClasses: List<RdmaClassInfo>, guarded: Boolean, maskBit: Int = i): String {
        fun maskLine(): String = if (guarded) "    if (args[$i].isUndefined()) mask |= (1 << $maskBit);\n" else ""
        fun notUndef() = if (guarded) "!args[$i].isUndefined() && " else ""
        return when (val t = p.type.type) {
            is RdmaType.Primitive -> {
                if (t.fqn == "kotlin.String") {
                    if (guarded) {
                        "    std::string cpp_${p.name};\n" +
                            "    if (!args[$i].isUndefined()) { cpp_${p.name} = args[$i].isNull() ? \"\" : args[$i].getString(r).utf8(r); } else { mask |= (1 << $maskBit); }\n" +
                            jstringFromArg("j_${p.name}", i, "r", p.type.nullable)
                    } else if (p.type.nullable) {
                        jstringFromArg("j_${p.name}", i, "r", p.type.nullable)
                    } else {
                        "    if (!args[$i].isString()) throw jsi::JSError(r, \"expected a String at the boundary\");\n" + jstringFromArg("j_${p.name}", i, "r", p.type.nullable)
                    }
                } else {
                    val jt = JniTypeMapper.forType(t.fqn) ?: return ""
                    if (guarded) {
                        val zero = when (t.fqn) {
                            "kotlin.Int" -> "0"
                            "kotlin.Long" -> "0"
                            "kotlin.Boolean" -> "false"
                            else -> "0.0"
                        }
                        "    ${jt.cppType} cpp_${p.name} = $zero;\n" +
                            "    if (!args[$i].isUndefined()) { cpp_${p.name} = ${jt.jsExtract(i, "r")}; } else { mask |= (1 << $maskBit); }\n"
                    } else {
                        "    ${jt.cppType} cpp_${p.name} = ${jt.jsExtract(i, "r")};\n"
                    }
                }
            }
            is RdmaType.Ref -> {
                if (isEnumType(t.fqn)) {
                    val enumName = jniId(t.fqn)
                    "    jobject arg_${p.name} = nullptr;\n" +
                        "    if (${notUndef()}!args[$i].isNull()) {\n" +
                        "        std::string cpp_${p.name} = args[$i].getString(r).utf8(r);\n" +
                        "        jstring j_${p.name} = env->NewStringUTF(cpp_${p.name}.c_str());\n" +
                        "        arg_${p.name} = env->CallStaticObjectMethod(g_rdmaCache.enum_${enumName}_clazz, g_rdmaCache.enum_${enumName}_valueOf, j_${p.name});\n" +
                        "        env->DeleteLocalRef(j_${p.name});\n" +
                        "        checkAndThrowJs(env, r);\n" +
                        "    }\n" +
                        maskLine()
                } else {
                    "    jobject arg_${p.name} = nullptr;\n" +
                        "    if (${notUndef()}!args[$i].isNull()) arg_${p.name} = rdmaJsToJniTyped(env, r, jvm, args[$i], \"${typeName(p.type)}\");\n" +
                        maskLine()
                }
            }
            is RdmaType.ListType -> {
                val elem = typeName(t.element)
                "    jobject arg_${p.name} = nullptr;\n" +
                    "    if (${notUndef()}!args[$i].isNull()) {\n" +
                    "        auto listObj_${p.name} = args[$i].asObject(r);\n" +
                    "            arg_${p.name} = materializeArray(env, r, jvm, listObj_${p.name}, \"$elem\");\n" +
                    "    }\n" +
                    maskLine()
            }
            is RdmaType.MapType -> {
                val key = typeName(t.key)
                val value = typeName(t.value)
                "    jobject arg_${p.name} = nullptr;\n" +
                    "    if (${notUndef()}!args[$i].isNull()) {\n" +
                    "        auto mapObj_${p.name} = args[$i].asObject(r);\n" +
                    "            arg_${p.name} = materializeMap(env, r, jvm, mapObj_${p.name}, \"$key\", \"$value\");\n" +
                    "    }\n" +
                    maskLine()
            }
            is RdmaType.FunctionType -> {
                val arity = t.parameters.size
                // Typed callback arguments (runtime_rework §4.5): the block marshals
                // kernel -> plugin arguments by these descriptors.
                val descs = RdmaCallbackDescs.joined(t.parameters)
                val setDescs = (if (descs.isEmpty()) "" else "    rdmaBlockSetParamDescs(id_${p.name}, \"$descs\");\n") +
                    resultDescLine("id_${p.name}", t, "    ")
                "    jlong id_${p.name} = args[$i].isNumber() ? (jlong)args[$i].getNumber() : 0;\n" +
                    "    jobject arg_${p.name} = id_${p.name} ? createRdmaFunction(env, $arity, id_${p.name}) : nullptr;\n" +
                    setDescs + maskLine()
            }
            is RdmaType.UnitType -> ""
        }
    }

    private fun callArg(p: RdmaParameterInfo): String = when (val t = p.type.type) {
        is RdmaType.Primitive -> when (t.fqn) {
            "kotlin.String" -> "j_${p.name}"
            "kotlin.Int" -> "(jint)cpp_${p.name}"
            "kotlin.Boolean" -> "(jboolean)cpp_${p.name}"
            "kotlin.Double", "kotlin.Float" -> "(jdouble)cpp_${p.name}"
            "kotlin.Long" -> "(jlong)cpp_${p.name}"
            else -> "nullptr"
        }
        is RdmaType.Ref, is RdmaType.ListType, is RdmaType.MapType, is RdmaType.FunctionType -> "arg_${p.name}"
        is RdmaType.UnitType -> ""
    }

    // Renders a `RdmaTypeRef` as a type descriptor (docs/design/type_descriptors.md):
    // leaves carry the `?`/`!` marks, nesting goes through the shared grammar builder.
    private fun typeName(type: RdmaTypeRef): String = when (val t = type.type) {
        is RdmaType.Primitive -> RdmaTypeDescFormat.leaf(t.fqn, type.nullable)
        is RdmaType.Ref -> RdmaTypeDescFormat.leaf(t.fqn, type.nullable, isEnumType(t.fqn))
        is RdmaType.ListType -> RdmaTypeDescFormat.list(typeName(t.element))
        is RdmaType.MapType -> RdmaTypeDescFormat.map(typeName(t.key), typeName(t.value))
        is RdmaType.UnitType -> "kotlin.Unit"
        is RdmaType.FunctionType -> "kotlin.Any"
    }

    private fun functionReturnMarshaling(fn: RdmaFunctionInfo, allClasses: List<RdmaClassInfo>, callSuffix: String): String {
        val ret = fn.returnType
        val deleteJStrings = fn.parameters
            .filter { (it.type.type as? RdmaType.Primitive)?.fqn == "kotlin.String" }
            .joinToString("") { "    env->DeleteLocalRef(j_${it.name});\n" }
        return when (val t = ret.type) {
            is RdmaType.UnitType ->
                "    env->CallStaticVoidMethod(g_rdmaCache.fn_${fn.jniId}_clazz, g_rdmaCache.fn_${fn.jniId}_method$callSuffix);\n" +
                    "    checkAndThrowJs(env, r);\n" +
                    "$deleteJStrings    return jsi::Value::undefined();\n"
            is RdmaType.Primitive -> when (t.fqn) {
                "kotlin.String" ->
                    "    auto jret = (jstring)env->CallStaticObjectMethod(g_rdmaCache.fn_${fn.jniId}_clazz, g_rdmaCache.fn_${fn.jniId}_method$callSuffix);\n" +
                        "    checkAndThrowJs(env, r);\n" +
                        (if (ret.nullable) "    if (jret == nullptr) return jsi::Value::null();\n" else "") +
                        "    auto ret = rdmaJStringToJs(env, r, jret); if (jret) env->DeleteLocalRef(jret);\n$deleteJStrings    return ret;\n"
                "kotlin.Int" -> "    auto result = env->CallStaticIntMethod(g_rdmaCache.fn_${fn.jniId}_clazz, g_rdmaCache.fn_${fn.jniId}_method$callSuffix);\n    checkAndThrowJs(env, r);\n$deleteJStrings    return jsi::Value((double)result);\n"
                "kotlin.Boolean" -> "    auto result = env->CallStaticBooleanMethod(g_rdmaCache.fn_${fn.jniId}_clazz, g_rdmaCache.fn_${fn.jniId}_method$callSuffix);\n    checkAndThrowJs(env, r);\n$deleteJStrings    return jsi::Value(result == JNI_TRUE);\n"
                "kotlin.Double", "kotlin.Float" -> "    auto result = env->CallStaticDoubleMethod(g_rdmaCache.fn_${fn.jniId}_clazz, g_rdmaCache.fn_${fn.jniId}_method$callSuffix);\n    checkAndThrowJs(env, r);\n$deleteJStrings    return jsi::Value(result);\n"
                "kotlin.Long" -> "    auto result = env->CallStaticLongMethod(g_rdmaCache.fn_${fn.jniId}_clazz, g_rdmaCache.fn_${fn.jniId}_method$callSuffix);\n    checkAndThrowJs(env, r);\n$deleteJStrings    return rdmaLongToJs(r, (long long)result); // guarded crossing\n"
                else -> "    return jsi::Value::undefined();\n"
            }
            is RdmaType.Ref -> {
                if (isEnumType(t.fqn)) {
                    // Enum returns cross as their name string.
                    "    auto jret = env->CallStaticObjectMethod(g_rdmaCache.fn_${fn.jniId}_clazz, g_rdmaCache.fn_${fn.jniId}_method$callSuffix);\n" +
                        "    checkAndThrowJs(env, r);\n" +
                        (if (ret.nullable) "    if (jret == nullptr) return jsi::Value::null();\n" else "") +
                        "    auto jname = (jstring)env->CallObjectMethod(jret, g_rdmaCache.enumName);\n" +
                        "    auto cstr = env->GetStringUTFChars(jname, nullptr); auto ret = jsi::String::createFromUtf8(r, cstr); env->ReleaseStringUTFChars(jname, cstr); env->DeleteLocalRef(jname);\n" +
                        "    env->DeleteLocalRef(jret);\n$deleteJStrings    return ret;\n"
                } else {
                    val cls = allClasses.find { it.qualifiedName == t.fqn }?.jniId
                    if (cls == null) {
                        "    auto jret = env->CallStaticObjectMethod(g_rdmaCache.fn_${fn.jniId}_clazz, g_rdmaCache.fn_${fn.jniId}_method$callSuffix);\n" +
                            "    checkAndThrowJs(env, r);\n" +
                            (if (ret.nullable) "    if (jret == nullptr) return jsi::Value::null();\n" else "") +
                            "    auto ret = wrapAny(r, jvm, jret);\n    env->DeleteLocalRef(jret);\n$deleteJStrings    return ret;\n"
                    } else {
                        "    auto jret = env->CallStaticObjectMethod(g_rdmaCache.fn_${fn.jniId}_clazz, g_rdmaCache.fn_${fn.jniId}_method$callSuffix);\n" +
                            "    checkAndThrowJs(env, r);\n" +
                            (if (ret.nullable) "    if (jret == nullptr) return jsi::Value::null();\n" else "") +
                            "    jobject globalRet = env->NewGlobalRef(jret);\n    env->DeleteLocalRef(jret);\n$deleteJStrings    return create${cls}Wrapper(r, jvm, globalRet);\n"
                    }
                }
            }
            is RdmaType.ListType -> {
                val elem = typeName(t.element)
                "    auto jret = env->CallStaticObjectMethod(g_rdmaCache.fn_${fn.jniId}_clazz, g_rdmaCache.fn_${fn.jniId}_method$callSuffix);\n" +
                    "    checkAndThrowJs(env, r);\n" +
                    "    if (jret != nullptr) {\n        jobject globalRet = env->NewGlobalRef(jret);\n        env->DeleteLocalRef(jret);\n        return createListHandle(r, jvm, globalRet, \"$elem\");\n    }\n$deleteJStrings    return jsi::Value::null();\n"
            }
            is RdmaType.MapType -> {
                val key = typeName(t.key)
                val value = typeName(t.value)
                "    auto jret = env->CallStaticObjectMethod(g_rdmaCache.fn_${fn.jniId}_clazz, g_rdmaCache.fn_${fn.jniId}_method$callSuffix);\n" +
                    "    checkAndThrowJs(env, r);\n" +
                    "    if (jret != nullptr) {\n        jobject globalRet = env->NewGlobalRef(jret);\n        env->DeleteLocalRef(jret);\n        return createMapHandle(r, jvm, globalRet, \"$key\", \"$value\");\n    }\n$deleteJStrings    return jsi::Value::null();\n"
            }
            is RdmaType.FunctionType ->
                "    auto jret = env->CallStaticObjectMethod(g_rdmaCache.fn_${fn.jniId}_clazz, g_rdmaCache.fn_${fn.jniId}_method$callSuffix);\n" +
                    "    checkAndThrowJs(env, r);\n" +
                    "    auto ret = rdmaWrapNativeFunction(r, jvm, jret, \"${RdmaCallbackDescs.joined(t.parameters)}\", \"${RdmaCallbackDescs.of(t.returnType)}\");\n" +
                    "    if (jret) env->DeleteLocalRef(jret);\n$deleteJStrings    return ret;\n"
        }
    }
}
