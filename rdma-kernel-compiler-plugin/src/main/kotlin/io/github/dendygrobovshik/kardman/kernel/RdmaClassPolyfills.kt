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
import io.github.dendygrobovshik.kardman.types.RdmaClassInfo
import io.github.dendygrobovshik.kardman.types.RdmaClassAbi
import io.github.dendygrobovshik.kardman.types.RdmaClassPolyfill
import io.github.dendygrobovshik.kardman.types.RdmaDeclaration
import io.github.dendygrobovshik.kardman.types.RdmaEnumInfo
import io.github.dendygrobovshik.kardman.types.RdmaSymbolKind
import io.github.dendygrobovshik.kardman.types.withWidgetReceiver

/** Maps the Kotlin/JS class stored in an F or R bundle onto the same ABI as a native proxy. */
internal object RdmaClassPolyfills {
    private val directTypes = setOf("kotlin.String", "kotlin.Int", "kotlin.Float", "kotlin.Double", "kotlin.Boolean", "kotlin.Unit")
    private val anyMethods = setOf("equals", "hashCode", "toString")

    fun describe(declarations: List<RdmaDeclaration>, classes: List<RdmaClassInfo>, enums: List<RdmaEnumInfo>): List<RdmaDeclaration> {
        val byClass = classes.associateBy { it.qualifiedName }
        val byEnum = enums.associateBy { it.qualifiedName }
        return declarations.map { decl ->
            if (!decl.isRdma || decl.kind != RdmaSymbolKind.CLASS) return@map decl
            val api = byClass[decl.fqn]
            val enumApi = byEnum[decl.fqn]
            val reason = when {
                enumApi != null -> null
                api == null -> "its nested class API is unavailable in a JS bundle"
                decl.isObject -> "singleton objects require a native instance"
                else -> blocker(api)
            }
            decl.copy(emulatable = decl.emulatable && reason == null, classPolyfill = RdmaClassPolyfill(api, enumApi, reason))
        }
    }

    fun canReplace(api: RdmaClassInfo): Boolean = blocker(api) == null

    private fun blocker(api: RdmaClassInfo): String? {
        if (api.isOpen || api.superClass != null) return "JS-backed subclass/vtable dispatch is unavailable"
        if (api.constructors.size != 1) return "a concrete class with one primary constructor is required"
        val methods = api.methods + api.internalMethods
        val properties = api.properties + api.internalProperties
        val parameters = api.constructors.single().parameters + methods.flatMap { it.parameters }
        if (parameters.any { it.hasDefault && it.defaultValue == null }) return "the source for a parameter default is unavailable"
        val wireTypes = parameters.map { it.type } + properties.map { it.type } +
            api.statics.map { it.type } + methods.map { it.returnType } + api.staticMethods.map { it.returnType }
        val indirect = wireTypes.firstOrNull { it !in directTypes }
        return indirect?.let { "JS-backed members cannot marshal $it yet" }
    }

    fun registration(shape: RdmaClassPolyfill, name: String, obj: String): String = buildString {
        require(shape.blocker == null) { "$name cannot run as a class polyfill: ${shape.blocker}" }
        val enumApi = shape.enumApi
        if (enumApi != null) {
            appendLine("    global.$obj[\"${RdmaBridgeNames.enumOrdinal(name)}\"] = { entry: String -> `$name`.valueOf(entry).ordinal }")
            appendLine("    global.$obj[\"${RdmaBridgeNames.enumValueOf(name)}\"] = { entry: String -> `$name`.valueOf(entry).name }")
            return@buildString
        }
        val api = requireNotNull(shape.api) { "Missing class API for $name" }
        appendLine("    global.$obj[\"${RdmaBridgeNames.factory(name)}\"] = ::`$name`")
        if (api.nativeReplacement) {
            appendLine("    run {")
            appendLine("        val factory = global.$obj[\"${RdmaBridgeNames.factory(name)}\"]")
            appendLine("        global.RDMA.installSlot(\"${RdmaClassAbi.constructorSlot(api.qualifiedName)}\", factory)")
            appendLine("    }")
        }
        for (property in api.statics) {
            val key = RdmaBridgeNames.staticMember(name, property.name)
            appendLine("    global.$obj[\"$key\"] = { `$name`.`${property.name}` }")
        }
        for (method in api.staticMethods) {
            val key = RdmaBridgeNames.staticMember(name, method.name)
            appendLine("    global.$obj[\"$key\"] = { `$name`.`${method.name}`() }")
        }
        for (widget in (api.methods + api.internalMethods).mapNotNull { it.composable?.withWidgetReceiver() }) {
            append(RdmaComposablePolyfills.registration(widget, RdmaComposablePolyfills.methodReference(widget), api.nativeReplacement))
        }
        appendLine("    run {")
        appendLine("        val proto = `$name`::class.js.asDynamic().prototype")
        appendLine("        proto[\"${RdmaClassAbi.TYPE_PROPERTY}\"] = \"${api.qualifiedName}\"")
        val self = "js(\"this\").unsafeCast<`$name`>()"
        for (property in api.properties + api.internalProperties) {
            val getter = RdmaBridgeNames.getter(property.name)
            appendLine("        proto[\"$getter\"] = fun(): dynamic = $self.`${property.name}`")
            if (property.isMutable) {
                val setter = RdmaBridgeNames.setter(property.name)
                appendLine("        proto[\"$setter\"] = fun(value: dynamic) { $self.`${property.name}` = value }")
            }
        }
        for (method in (api.methods + api.internalMethods).filterNot { it.name in anyMethods }) {
            if (method.composable != null) continue
            if (method.isSuspend) {
                append(RdmaSuspendPolyfills.methodRegistration(api, method, name, obj, self))
                continue
            }
            val key = RdmaBridgeNames.function(method.name)
            val names = method.parameters.map { it.name }
            var prefix = "_rdmaArg"
            while (names.any { it.startsWith(prefix) }) prefix += "_"
            val args = method.parameters.indices.map { "$prefix$it" }
            val params = args.joinToString { "$it: dynamic" }
            val callable = "`${method.name}`"
            if (method.parameters.none { it.hasDefault }) {
                appendLine("        proto[\"$key\"] = fun($params): dynamic = $self.$callable(${args.joinToString()})")
            } else {
                // Kotlin/JS skips its default dispatcher when a dynamic argument happens to be
                // undefined. Restore each Kotlin default in receiver scope, in parameter order.
                appendLine("        proto[\"$key\"] = fun($params): dynamic = with($self) {")
                method.parameters.forEachIndexed { i, param ->
                    val type = param.type + if (param.nullable) "?" else ""
                    val raw = args[i]
                    val value = if (param.hasDefault) "if (jsTypeOf($raw) == \"undefined\") (${param.defaultValue}) else $raw" else raw
                    appendLine("            val `${param.name}`: $type = $value")
                }
                appendLine("            this.$callable(${names.joinToString { "`$it`" }})")
                appendLine("        }")
            }
        }
        appendLine("    }")
    }
}
