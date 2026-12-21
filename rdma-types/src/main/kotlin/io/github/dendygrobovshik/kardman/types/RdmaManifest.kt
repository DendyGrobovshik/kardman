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
package io.github.dendygrobovshik.kardman.types

import kotlinx.serialization.Serializable

@Serializable
data class RdmaClassInfo(
    val packageName: String,
    val className: String,
    val qualifiedName: String,
    val constructors: List<ConstructorInfo>,
    val methods: List<MethodInfo>,
    val properties: List<PropertyInfo>,
    val statics: List<StaticInfo> = emptyList(),
    /** Public companion functions exposed to plugins, e.g. `LoggerBridge.takeOrNull()`. */
    val staticMethods: List<MethodInfo> = emptyList(),
    /** FQN of the `@RDMA` superclass, if this class extends one (the plugin stub mirrors it). */
    val superClass: String? = null,
    /** True for an `open`/`abstract` class (its plugin stub is open too). */
    val isOpen: Boolean = false,
    /** Native constructor/member forwarding is compiled into this class. */
    val nativeReplacement: Boolean = false,
    /** Members callable by other native classes in the same module. */
    val internalMethods: List<MethodInfo> = emptyList(),
    val internalProperties: List<PropertyInfo> = emptyList(),
)

/**
 * A `val` declared on a companion object (or object) of an `@RDMA` class, exposed as a
 * singleton getter on the host (e.g. `Alignment.Center`, `ContentScale.Crop`).
 */
@Serializable
data class StaticInfo(
    val name: String,
    val type: String,
    val nullable: Boolean = false,
)

@Serializable
data class ConstructorInfo(
    val parameters: List<ParameterInfo>,
)

@Serializable
data class MethodInfo(
    val name: String,
    val returnType: String,
    val parameters: List<ParameterInfo>,
    val nullableReturn: Boolean = false,
    val isOpen: Boolean = false,
    val isSuspend: Boolean = false,
    val isList: Boolean = false,
    val listElementType: String? = null,
    val isMap: Boolean = false,
    val mapKeyType: String? = null,
    val mapValueType: String? = null,
    val vtableId: Int = -1,
    /** The full return type when the method returns a lambda (`returnType` is then `kotlin.FunctionN`). */
    val returnFunctionType: RdmaTypeRef? = null,
    val composable: RdmaFunctionInfo? = null,
)

@Serializable
data class PropertyInfo(
    val name: String,
    val type: String,
    val isMutable: Boolean,
    val nullable: Boolean = false,
    val isList: Boolean = false,
    val listElementType: String? = null,
    val isMap: Boolean = false,
    val mapKeyType: String? = null,
    val mapValueType: String? = null,
    /** The full type when the property holds a lambda (`type` is then `kotlin.FunctionN`). */
    val functionType: RdmaTypeRef? = null,
)

@Serializable
data class ParameterInfo(
    val name: String,
    val type: String,
    val nullable: Boolean = false,
    val hasDefault: Boolean = false,
    /** Source text of the default expression (evaluated natively to fill a masked parameter). */
    val defaultValue: String? = null,
    val isList: Boolean = false,
    val listElementType: String? = null,
    val isMap: Boolean = false,
    val mapKeyType: String? = null,
    val mapValueType: String? = null,
    /**
     * The full type when the parameter is a lambda (`type` is then `kotlin.FunctionN`): a
     * callback a plugin passes to a method or constructor crosses as a block id.
     */
    val functionType: RdmaTypeRef? = null,
)

@Serializable
data class RdmaFunctionInfo(
    val name: String,
    val qualifiedName: String,
    val facadeClass: String,
    val composable: Boolean,
    val parameters: List<RdmaParameterInfo>,
    val returnType: RdmaTypeRef,
    val suspend: Boolean = false,
    val receiverClass: String? = null,
)

/** The normalized slot appends the receiver after value arguments, as in the changed masks. */
fun RdmaFunctionInfo.withWidgetReceiver(): RdmaFunctionInfo {
    val receiver = receiverClass ?: return this
    var name = "rdmaReceiver"
    while (parameters.any { it.name == name }) name += "_"
    return copy(parameters = parameters + RdmaParameterInfo(name, RdmaTypeRef(RdmaType.Ref(receiver))))
}

val RdmaFunctionInfo.widgetWireName: String
    get() = receiverClass?.let { RdmaBridgeNames.widgetMethod(it.substringAfterLast('.'), name) }
        ?: RdmaBridgeNames.widget(name)

/** Guest calls put the receiver first, so appending defaulted parameters preserves the wire ABI. */
fun RdmaFunctionInfo.widgetWireIndex(index: Int): Int =
    if (receiverClass == null) index else if (index == parameters.lastIndex) 0 else index + 1

/**
 * A public `@RDMA enum class` in the kernel. Entries cross the boundary as their
 * **name strings** (by copy): the plugin sees `"GET"` where the kernel sees
 * `HttpMethod.GET`, so `when` in the plugin compiles to plain JS string equality.
 */
@Serializable
data class RdmaEnumInfo(
    val packageName: String,
    val enumName: String,
    val qualifiedName: String,
    val entries: List<String> = emptyList(),
)

@Serializable
data class RdmaParameterInfo(
    val name: String,
    val type: RdmaTypeRef,
    val composable: Boolean = false,
    val hasDefault: Boolean = false,
    /** Source text of the default expression (evaluated natively to fill a masked parameter). */
    val defaultValue: String? = null,
)

@Serializable
data class RdmaManifest(
    val classes: List<RdmaClassInfo> = emptyList(),
    val functions: List<RdmaFunctionInfo> = emptyList(),
    val enums: List<RdmaEnumInfo> = emptyList(),
)
