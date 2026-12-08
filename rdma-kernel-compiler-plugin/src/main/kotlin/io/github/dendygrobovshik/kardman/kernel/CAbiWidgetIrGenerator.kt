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
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.ir.builders.irAs
import org.jetbrains.kotlin.ir.builders.irBlockBody
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irGet
import org.jetbrains.kotlin.ir.builders.irInt
import org.jetbrains.kotlin.ir.builders.irReturn
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.util.defaultType
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

/**
 * Connects raw C-ABI entries to their lowered, non-restartable Compose trampolines.
 * Source trampolines resolve defaults and remember block wrappers inside the active
 * composition. This pass only forwards raw arguments, adds the native Composer and
 * unknown changed flags, and exports a non-Unit result as an owned handle.
 */
class CAbiWidgetIrGenerator(
    private val pluginContext: IrPluginContext,
    private val moduleFragment: IrModuleFragment,
    private val moduleId: String,
    private val kernelPackage: String,
) {
    fun generate(widgets: List<RdmaFunctionInfo>) {
        if (widgets.isEmpty()) return
        val getComposer = pluginContext.referenceFunctions(CallableId(
            FqName("io.github.dendygrobovshik.kardman.runtime"), Name.identifier("rdmaGetCurrentComposer"),
        )).single()
        val composerType = pluginContext.referenceClass(ClassId.topLevel(
            FqName("androidx.compose.runtime.Composer"),
        ))!!.owner.defaultType
        val wrapResult = pluginContext.referenceFunctions(CallableId(
            FqName("io.github.dendygrobovshik.kardman.runtime"), Name.identifier("rdmaWidgetResult"),
        )).single()
        val byName = moduleFragment.files.flatMap { it.declarations }
            .filterIsInstance<IrSimpleFunction>().associateBy { it.name.asString() }
        for (fn in widgets) {
            val name = CAbi.widget(moduleId, fn)
            // Kernel analysis emits glue for a later app compilation; its own IR
            // has no C entries. Only fill entries present in this compilation.
            val stub = byName[name] ?: continue
            val trampoline = requireNotNull(byName[name + "_widget"]) { "Missing Compose trampoline $kernelPackage.rdma.${name}_widget" }
            val builder = DeclarationIrBuilder(pluginContext, stub.symbol)
            val raw = stub.parameters.filter { it.kind == IrParameterKind.Regular }
            val lowered = trampoline.parameters.filter { it.kind == IrParameterKind.Regular }
            val call = builder.irCall(trampoline.symbol)
            raw.forEachIndexed { i, param -> call.arguments[i] = builder.irGet(param) }
            for (i in raw.size until lowered.size) {
                call.arguments[i] = if (i == raw.size) builder.irAs(builder.irCall(getComposer), composerType) else builder.irInt(0)
            }
            stub.body = builder.irBlockBody {
                if (stub.returnType == pluginContext.irBuiltIns.unitType) +call
                else +irReturn(builder.irCall(wrapResult).apply { arguments[0] = call })
            }
        }
    }
}
