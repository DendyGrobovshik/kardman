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
import io.github.dendygrobovshik.kardman.types.RdmaBridgeNames
import io.github.dendygrobovshik.kardman.types.RdmaClassInfo
import io.github.dendygrobovshik.kardman.types.RdmaEnumInfo
import io.github.dendygrobovshik.kardman.types.RdmaFunctionInfo
import java.io.OutputStream

internal val RdmaFunctionInfo.kotlinPackage: String get() =
    (receiverClass ?: qualifiedName).substringBeforeLast('.', "")

internal val RdmaFunctionInfo.widgetTarget: String get() =
    if (receiverClass == null) qualifiedName else "${parameters.last().name}.`$name`"

internal fun RdmaFunctionInfo.widgetDefault(source: String): String =
    if (receiverClass == null) RdmaDefaultSupport.rewriteThis(source)
    else "with(${parameters.last().name}) { $source }"

internal val RdmaFunctionInfo.requiredWidgetArguments: Int get() =
    if (receiverClass == null) parameters.indexOfLast { !it.hasDefault } + 1
    else parameters.dropLast(1).indexOfLast { !it.hasDefault } + 2
internal fun jniId(fqn: String): String =
    RdmaBridgeNames.nativeId(fqn.substringBeforeLast('.', ""), fqn.substringAfterLast('.'))

internal val RdmaFunctionInfo.jniId: String get() = jniId(qualifiedName)
internal val RdmaClassInfo.jniId: String get() = jniId(qualifiedName)
internal val RdmaEnumInfo.jniId: String get() = jniId(qualifiedName)

internal fun packageLocal(pkg: String): String = "pkg_" + RdmaBridgeNames.nativeId(pkg, "exports")

internal fun packageLocals(packages: List<String>): String =
    packages.distinct().sorted().joinToString("") { pkg ->
        "    auto ${packageLocal(pkg)} = rdmaPackageObject(rt, \"${RdmaBridgeNames.packageObject(pkg)}\");\n"
    }

// These indices only connect code compiled together in one native build.
// Sorting by FQN makes file names and entry points independent of discovery order.
internal class JniEntryIds(classes: List<RdmaClassInfo>, functions: List<RdmaFunctionInfo>) {
    private val classIds = indices(classes.map { it.qualifiedName })
    private val functionIds = indices(functions.map { it.qualifiedName })
    private val methodIds = indices(classes.flatMap { cls ->
        cls.methods.map { method -> "${cls.qualifiedName}.${method.name}" }
    })

    fun proxyFile(cls: RdmaClassInfo, moduleSuffix: String) =
        "RdmaProxy${moduleSuffix}_${classIds.getValue(cls.qualifiedName)}"
    fun constructor(cls: RdmaClassInfo) = "c${classIds.getValue(cls.qualifiedName)}"
    fun function(fn: RdmaFunctionInfo): String {
        val prefix = when {
            fn.composable -> "w"
            fn.suspend -> "s"
            else -> "f"
        }
        return prefix + functionIds.getValue(fn.qualifiedName)
    }

    fun method(cls: RdmaClassInfo, m: MethodInfo) =
        (if (m.isSuspend) "a" else "m") + methodIds.getValue("${cls.qualifiedName}.${m.name}")

    private fun indices(names: List<String>) = names.distinct().sorted().withIndex().associate { it.value to it.index }
}

// Distinct Kotlin packages allow two modules' facades to declare the same private build-time entry names.
internal fun jniWrapperPackage(kernelPackage: String, moduleId: String): String =
    "$kernelPackage.rdma" + if (moduleId.isEmpty()) "" else ".m$moduleId"

// JNI looks up these functions by name. Hide them from Kotlin resolution so an entry
// named f0 cannot shadow an imported kernel function used in a default argument.
internal const val JNI_ENTRY_ANNOTATION =
    "@kotlin.Deprecated(\"JNI entry\", level = kotlin.DeprecationLevel.HIDDEN)"

// The callable's package is the scope of its default expressions. Each source package gets
// its own imports and file, while JNI looks up every wrapper on the same multifile facade.
internal fun writeJniFacade(
    output: (String, String) -> OutputStream,
    facade: String,
    wrapperPackage: String,
    wrappers: List<Pair<String, String>>,
    imports: List<String> = emptyList(),
) {
    wrappers.groupBy({ it.first }, { it.second }).toSortedMap().entries.forEachIndexed { index, (pkg, entries) ->
        val file = "${facade}_$index.kt"
        output(file, file).bufferedWriter().use { out ->
            out.appendLine("@file:JvmName(\"${facade}Kt\")")
            out.appendLine("@file:JvmMultifileClass")
            out.appendLine("@file:Suppress(\"unused\", \"FunctionName\")")
            out.appendLine("package $wrapperPackage")
            out.appendLine()
            if (pkg.isNotEmpty()) out.appendLine("import $pkg.*")
            imports.forEach { out.appendLine("import $it") }
            out.appendLine()
            for (entry in entries) {
                out.appendLine(JNI_ENTRY_ANNOTATION)
                out.appendLine(entry)
            }
        }
    }
}
