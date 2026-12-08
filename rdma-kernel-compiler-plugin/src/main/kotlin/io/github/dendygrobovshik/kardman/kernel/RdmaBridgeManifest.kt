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
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName

/** Includes referenced kernel types so F/R uses the same typed stubs as a plugin. */
internal object RdmaBridgeManifest {
    fun collect(context: IrPluginContext, local: RdmaManifest, functions: List<RdmaFunctionInfo>): RdmaManifest {
        val classes = local.classes.associateBy { it.qualifiedName }.toMutableMap()
        val enums = local.enums.associateBy { it.qualifiedName }.toMutableMap()
        val queue = ArrayDeque<IrClass>()
        val visited = mutableSetOf<String>()
        fun add(type: RdmaTypeRef) {
            when (val t = type.type) {
                is RdmaType.Ref -> context.referenceClass(ClassId.topLevel(FqName(t.fqn)))?.owner?.let(queue::add)
                is RdmaType.ListType -> add(t.element)
                is RdmaType.MapType -> { add(t.key); add(t.value) }
                is RdmaType.FunctionType -> { t.parameters.forEach(::add); add(t.returnType) }
                else -> Unit
            }
        }
        functions.forEach { f -> f.parameters.forEach { add(it.type) }; add(f.returnType) }
        fun addIr(type: IrType) {
            type.classOrNull?.owner?.let(queue::add)
            (type as? IrSimpleType)?.arguments?.forEach { it.typeOrNull?.let(::addIr) }
        }
        while (queue.isNotEmpty()) {
            val cls = queue.removeFirst()
            val fqn = cls.fqNameWhenAvailable?.asString() ?: continue
            if (!visited.add(fqn) || !cls.hasAnnotation(FqName("io.github.dendygrobovshik.kardman.RDMA"))) continue
            if (cls.kind == org.jetbrains.kotlin.descriptors.ClassKind.ENUM_CLASS) {
                enums.putIfAbsent(fqn, RdmaEnumInfo(fqn.substringBeforeLast('.', ""), cls.name.asString(), fqn,
                    cls.declarations.filterIsInstance<IrEnumEntry>().map { it.name.asString() }))
            } else {
                classes.putIfAbsent(fqn, RdmaClassExtractor.extractClass(cls))
                cls.declarations.forEach { member -> when (member) {
                    is IrFunction -> { member.parameters.forEach { addIr(it.type) }; addIr(member.returnType) }
                    is IrProperty -> member.getter?.returnType?.let(::addIr)
                    else -> Unit
                } }
            }
        }
        return RdmaManifest(classes.values.toList(), functions.distinctBy { it.qualifiedName }, enums.values.toList())
    }
}
