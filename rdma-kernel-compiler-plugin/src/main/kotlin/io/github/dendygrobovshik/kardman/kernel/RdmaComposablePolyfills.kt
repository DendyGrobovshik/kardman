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

import io.github.dendygrobovshik.kardman.types.*

/** The source wrapper adapts Compose's hidden ABI to the existing callable slot. */
internal object RdmaComposablePolyfills {
    fun type(t: RdmaTypeRef, content: Boolean = false): String {
        val base = when (val v = t.type) {
            is RdmaType.Primitive -> v.fqn
            is RdmaType.Ref -> v.fqn
            is RdmaType.UnitType -> "kotlin.Unit"
            is RdmaType.ListType -> "kotlin.collections.List<${type(v.element)}>"
            is RdmaType.MapType -> "kotlin.collections.Map<${type(v.key)}, ${type(v.value)}>"
            is RdmaType.FunctionType -> "${if (content) "@androidx.compose.runtime.Composable " else ""}((${v.parameters.joinToString { type(it) }}) -> ${type(v.returnType)})"
        }
        return base + if (t.nullable) "?" else ""
    }

    fun reference(api: RdmaFunctionInfo, target: String): String {
        val types = api.parameters.joinToString { type(it.type, it.composable) }
        val args = api.parameters.indices.map { "rdmaP$it" }
        return ": @androidx.compose.runtime.Composable ($types) -> ${type(api.returnType)} = { " +
            (if (args.isEmpty()) "" else args.joinToString() + " -> ") + "$target(${args.joinToString()}) }"
    }

    fun methodReference(api: RdmaFunctionInfo): String {
        val arguments = api.parameters.dropLast(1)
        var prefix = "rdmaMethod"
        while (arguments.any { it.name.startsWith(prefix) }) prefix += "_"
        val receiver = prefix + "Self"
        val raw = arguments.indices.map { "$prefix$it" }
        val locals = arguments.mapIndexed { i, p ->
            val value = p.defaultValue?.let { default ->
                "if (jsTypeOf(${raw[i]}.asDynamic()) == \"undefined\") with($receiver) { $default } else ${raw[i]}"
            } ?: raw[i]
            "val `${p.name}`: ${type(p.type, p.composable)} = $value"
        }
        val invoke = "$receiver.`${api.name}`(${arguments.joinToString { "`${it.name}`" }})"
        return "{ ${(raw + receiver).joinToString()} -> ${(locals + invoke).joinToString("; ")} }"
    }

    fun registration(api: RdmaFunctionInfo, reference: String, slot: Boolean): String = buildString {
        val obj = RdmaBridgeNames.packageObject(api.kotlinPackage)
        val key = api.widgetWireName
        val args = api.parameters.indices.map { i ->
            when {
                api.receiverClass == null -> "values[$i]"
                i == api.parameters.lastIndex -> "values[receiverIndex]"
                else -> "(if ($i < receiverIndex) values[$i] else js(\"undefined\"))"
            }
        }
        val matchingLayout = if (api.receiverClass == null) "" else "receiverIndex != ${api.parameters.lastIndex} || "
        // A composable lambda carries its receiver bit as well as the value parameters.
        val dirty = List(maxOf(1, (api.parameters.size + 1 + 9) / 10)) { i ->
            "(if (${matchingLayout}jsTypeOf(changed) == \"undefined\" || changed == null || changed.length <= $i) 0 else changed[$i])"
        }
        val invocation = (args + "composer" + dirty).joinToString()
        val kinds = api.parameters.map { p -> when {
            p.type.type is RdmaType.FunctionType -> "1"
            (p.type.type as? RdmaType.ListType)?.element?.type is RdmaType.FunctionType -> "2"
            else -> "0"
        } }
        appendLine("    run {")
        appendLine("        io.github.kardman.polyfill.bridge.rdmaListKindInstalled")
        appendLine("        global.RDMA.setComposerEmpty(androidx.compose.runtime.Composer.Companion.Empty)")
        if (api.receiverClass == null) {
            appendLine("        val body = ($reference).asDynamic()")
        } else {
            val types = api.parameters.joinToString { type(it.type, it.composable) }
            appendLine("        val rdmaMethod: @androidx.compose.runtime.Composable ($types) -> ${type(api.returnType)} = $reference")
            appendLine("        val body = rdmaMethod.asDynamic()")
        }
        appendLine("        val implementation = fun(values: dynamic, composer: dynamic, changed: dynamic): dynamic {")
        if (api.receiverClass != null) appendLine("            val receiverIndex: Int = values.length - 1")
        appendLine("            return body($invocation)")
        appendLine("        }")
        if (api.receiverClass == null) {
            appendLine("        val exposed = global.RDMA.composableEntry(implementation, arrayOf<dynamic>(${kinds.joinToString()}))")
        } else {
            val guestValues = api.parameters.indices.map { "values[${api.widgetWireIndex(it)}]" }
            val guestArgs = (guestValues + "composer" + List(dirty.size) { "0" }).joinToString()
            val guestKinds = (listOf(kinds.last()) + kinds.dropLast(1)).joinToString()
            appendLine("        val packageCall = fun(values: dynamic, composer: dynamic): dynamic { return body($guestArgs) }")
            appendLine("        val exposed = global.RDMA.composableEntry(packageCall, arrayOf<dynamic>($guestKinds))")
        }
        appendLine("        exposed.__kardmanSlotImplementation = implementation")
        appendLine("        global.$obj[\"$key\"] = exposed")
        if (slot) appendLine("        global.RDMA.installSlot(\"${api.qualifiedName}\", implementation)")
        appendLine("    }")
    }

    fun descriptor(api: RdmaFunctionInfo): String = "@composable:" + api.parameters.joinToString(",") { p ->
        val fn = p.type.type as? RdmaType.FunctionType
        when {
            (p.type.type as? RdmaType.ListType)?.element?.type is RdmaType.FunctionType -> "@callbacks"
            fn == null -> RdmaCallbackDescs.of(p.type)
            p.composable -> "@content|" + fn.parameters.joinToString(";") { RdmaCallbackDescs.of(it) }
            else -> "@function|" + fn.parameters.joinToString(";") { RdmaCallbackDescs.of(it) } + "|" + RdmaCallbackDescs.of(fn.returnType)
        }
    }
}
