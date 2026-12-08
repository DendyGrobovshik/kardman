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

import io.github.dendygrobovshik.kardman.types.RdmaClassAbi
import io.github.dendygrobovshik.kardman.types.RdmaClassInfo
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.ir.builders.*
import org.jetbrains.kotlin.ir.builders.declarations.*
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrDelegatingConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrInstanceInitializerCall
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.name.*

/** A native instance becomes a shell at construction when its class has a replacement. */
internal class RdmaClassTransformer(private val context: IrPluginContext, kernelPackage: String) {
    private val pkg = FqName(kernelPackage)
    private fun helper(name: String) = context.referenceFunctions(CallableId(pkg, Name.identifier(name))).firstOrNull { !it.owner.isExpect }

    fun transform(cls: IrClass, info: RdmaClassInfo) {
        if (!RdmaClassPolyfills.canReplace(info)) return
        val cellClass = context.referenceClass(ClassId(pkg, Name.identifier("RdmaSlotCell"))) ?: return
        val stateClass = context.referenceClass(ClassId(pkg, Name.identifier("RdmaClassState"))) ?: return
        val construct = helper("rdmaClassConstruct") ?: error("Missing class constructor bridge")
        val invoke = helper("rdmaClassCall") ?: error("Missing class member bridge")
        val cellConstructor = checkNotNull(cellClass.owner.primaryConstructor)
        val primary = checkNotNull(cls.primaryConstructor)
        val anyN = context.irBuiltIns.anyNType
        val unit = context.irBuiltIns.unitType
        val builder = DeclarationIrBuilder(context, primary.symbol)
        fun field(name: String, type: IrType) = cls.addField {
            this.name = Name.identifier(name)
            this.type = type
            visibility = DescriptorVisibilities.PRIVATE
            isFinal = false
        }
        val idField = field(RdmaClassAbi.BLOCK_FIELD, context.irBuiltIns.longType)
        val holderField = field(RdmaClassAbi.HOLDER_FIELD, anyN)
        val cell = context.irFactory.buildField {
            name = Name.identifier("rdmaClassSlot_" + cls.name.asString())
            type = cellClass.defaultType
            isStatic = true
            isFinal = true
            visibility = DescriptorVisibilities.PRIVATE
        }.also {
            it.parent = cls
            it.initializer = context.irFactory.createExpressionBody(builder.irCallConstructor(cellConstructor.symbol, emptyList()).apply {
                arguments[0] = builder.irString(RdmaClassAbi.constructorSlot(info.qualifiedName))
                arguments[1] = builder.irString(primary.parameters.filter { it.kind == IrParameterKind.Regular }.joinToString(",") { p -> descriptor(p.type) })
                arguments[2] = builder.irString("kotlin.Double")
            })
            cls.declarations.add(it)
        }
        fun DeclarationIrBuilder.readState(state: IrExpression, property: String): IrExpression =
            irCall(checkNotNull(stateClass.owner.properties.single { it.name.asString() == property }.getter)).apply { arguments[0] = state }
        val shellInterface = checkNotNull(context.referenceClass(ClassId(pkg, Name.identifier("RdmaNativeShell"))))
        cls.superTypes += shellInterface.defaultType
        val blockMethod = cls.addFunction {
            name = Name.identifier("rdmaClassBlockId")
            returnType = context.irBuiltIns.longType
            visibility = DescriptorVisibilities.PUBLIC
            modality = Modality.FINAL
        }.apply {
            parameters = listOf(cls.thisReceiver!!.copyTo(this))
            overriddenSymbols = listOf(shellInterface.owner.functions.single { it.name.asString() == "rdmaClassBlockId" }.symbol)
        }
        val methodBuilder = DeclarationIrBuilder(context, blockMethod.symbol)
        blockMethod.body = methodBuilder.irBlockBody {
            +irReturn(irGetField(irGet(checkNotNull(blockMethod.dispatchReceiverParameter)), idField))
        }

        val body = primary.body as? IrBlockBody ?: error("Missing constructor body for " + info.qualifiedName)
        val delegation = body.statements.firstOrNull() as? IrDelegatingConstructorCall
            ?: error("Unsupported constructor delegation for " + info.qualifiedName)
        // Native's initializer lowering only expands a top-level initializer call. Expand
        // it here before placing the original body inside the native-only branch.
        val initializers = buildList {
            for (declaration in cls.declarations.toList()) {
                val field = when (declaration) {
                    is IrProperty -> declaration.backingField
                    is IrField -> declaration.takeUnless { it.isStatic }
                    else -> null
                }
                field?.initializer?.let { initializer ->
                    add(builder.irSetField(builder.irGet(checkNotNull(cls.thisReceiver)), field, initializer.expression))
                    field.initializer = null
                }
                if (declaration is IrAnonymousInitializer) {
                    addAll(declaration.body.statements)
                    cls.declarations.remove(declaration)
                }
            }
        }
        initializers.forEach { it.patchDeclarationParents(primary) }
        primary.body = builder.irBlockBody {
            +delegation
            +irSetField(irGet(checkNotNull(cls.thisReceiver)), idField, irLong(0))
            +irSetField(irGet(checkNotNull(cls.thisReceiver)), holderField, irNull())
            val shellId = irTemporary(irCall(checkNotNull(helper("rdmaClassShellOverride"))))
            val cellId = irCall(checkNotNull(cellClass.owner.properties.single { it.name.asString() == "blockId" }.getter)).apply {
                arguments[0] = irGetField(null, cell)
            }
            +irIfThenElse(unit, irIfThenElse(context.irBuiltIns.booleanType, irNotEquals(irGet(shellId), irLong(0)), irTrue(), irNotEquals(cellId, irLong(0))),
                irBlock {
                    val state = irTemporary(irIfThenElse(stateClass.defaultType,
                        irNotEquals(irGet(shellId), irLong(0)),
                        irCallConstructor(checkNotNull(stateClass.owner.primaryConstructor).symbol, emptyList()).apply {
                            arguments[0] = irGet(shellId)
                        },
                        irCall(construct).apply {
                        arguments[0] = irGetField(null, cell)
                        arguments[1] = array(builder, primary.parameters.filter { it.kind == IrParameterKind.Regular })
                    }))
                    +irSetField(irGet(checkNotNull(cls.thisReceiver)), idField, builder.readState(irGet(state), "id"))
                    +irSetField(irGet(checkNotNull(cls.thisReceiver)), holderField, builder.readState(irGet(state), "holder"))
                },
                irBlock {
                    body.statements.drop(1).forEach { statement ->
                        if (statement is IrInstanceInitializerCall) initializers.forEach { +it }
                        else +statement
                    }
                },
            )
        }

        for (function in cls.declarations.filterIsInstance<IrSimpleFunction>()) {
            if (function == blockMethod) continue
            if (function.hasAnnotation(FqName("androidx.compose.runtime.Composable"))) continue
            if (function.visibility != DescriptorVisibilities.PUBLIC && function.visibility != DescriptorVisibilities.INTERNAL) continue
            val functionBody = function.body as? IrBlockBody ?: continue
            val receiver = function.dispatchReceiverParameter ?: continue
            val parameters = function.parameters.filter { it.kind == IrParameterKind.Regular }
            val property = function.correspondingPropertySymbol?.owner
            val member = if (property != null) {
                if (function == property.getter) io.github.dendygrobovshik.kardman.types.RdmaBridgeNames.getter(property.name.asString())
                else io.github.dendygrobovshik.kardman.types.RdmaBridgeNames.setter(property.name.asString())
            } else if (function.isSuspend) io.github.dendygrobovshik.kardman.types.RdmaBridgeNames.async(function.name.asString())
            else io.github.dendygrobovshik.kardman.types.RdmaBridgeNames.function(function.name.asString())
            forward(function, functionBody, receiver, parameters, member, idField, holderField, if (function.isSuspend) requireNotNull(helper("rdmaClassCallSuspend")) else invoke)
        }
        for (property in cls.properties) {
            if (property.visibility != DescriptorVisibilities.PUBLIC && property.visibility != DescriptorVisibilities.INTERNAL) continue
            for ((accessor, member) in listOf(
                property.getter to io.github.dendygrobovshik.kardman.types.RdmaBridgeNames.getter(property.name.asString()),
                property.setter to io.github.dendygrobovshik.kardman.types.RdmaBridgeNames.setter(property.name.asString()),
            )) {
                if (accessor == null) continue
                val accessorBody = accessor.body as? IrBlockBody ?: continue
                val receiver = accessor.dispatchReceiverParameter ?: continue
                forward(accessor, accessorBody, receiver, accessor.parameters.filter { it.kind == IrParameterKind.Regular },
                    member, idField, holderField, invoke)
            }
        }
    }

    private fun array(builder: DeclarationIrBuilder, params: List<IrValueParameter>): IrExpression =
        builder.irCall(context.irBuiltIns.arrayOf).apply {
            typeArguments[0] = context.irBuiltIns.anyNType
            arguments[0] = builder.irVararg(context.irBuiltIns.anyNType, params.map { builder.irGet(it) })
        }

    private fun descriptor(type: IrType) = RdmaCallbackDescs.of(RdmaTypeParser.toRdmaTypeRef(type))

    private fun forward(
        function: IrSimpleFunction, body: IrBlockBody, receiver: IrValueParameter,
        parameters: List<IrValueParameter>, member: String, id: IrField, holder: IrField, invoke: IrSimpleFunctionSymbol,
    ) {
        val builder = DeclarationIrBuilder(context, function.symbol)
        val prologue = builder.irIfThen(context.irBuiltIns.unitType,
            builder.irNotEquals(builder.irGetField(builder.irGet(receiver), id), builder.irLong(0)),
            builder.irBlock {
                val call = irCall(invoke).apply {
                    if (function.isSuspend) {
                        typeArguments[0] = function.returnType
                        type = function.returnType
                    }
                    arguments[0] = irGetField(irGet(receiver), id)
                    arguments[1] = irAs(irGetField(irGet(receiver), holder), context.irBuiltIns.anyType)
                    arguments[2] = irString(member)
                    arguments[3] = array(builder, parameters)
                    arguments[4] = irString(parameters.joinToString(",") { descriptor(it.type) })
                    arguments[5] = irString(descriptor(function.returnType))
                }
                if (function.isSuspend) +irReturn(call)
                else {
                    val result = irTemporary(call)
                    if (function.returnType == context.irBuiltIns.unitType) +irReturn(irUnit())
                    else +irReturn(irAs(irGet(result), function.returnType))
                }
            },
        )
        function.body = builder.irBlockBody {
            +prologue
            body.statements.forEach { +it }
        }
    }
}
