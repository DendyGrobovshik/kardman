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
import io.github.dendygrobovshik.kardman.types.RdmaParameterInfo
import io.github.dendygrobovshik.kardman.types.RdmaType
import io.github.dendygrobovshik.kardman.types.RdmaTypeRef
import org.jetbrains.kotlin.ir.PsiIrFileEntry
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.typeOrNull
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.name.FqName
import java.io.File

object RdmaFunctionExtractor {
    private val RDMA_ANNOTATION = FqName("io.github.dendygrobovshik.kardman.RDMA")
    private val COMPOSABLE_ANNOTATION = FqName("androidx.compose.runtime.Composable")
    private const val COMPOSER_FQN = "androidx.compose.runtime.Composer"

    fun extract(moduleFragment: IrModuleFragment): List<RdmaFunctionInfo> {
        val result = mutableListOf<RdmaFunctionInfo>()
        for (file in moduleFragment.files) {
            val sourceText = readSource(file)
            for (declaration in file.declarations) {
                val fn = declaration as? IrSimpleFunction ?: continue
                if (!fn.hasAnnotation(RDMA_ANNOTATION) || fn.isHostOnly()) continue
                val qualifiedName = fn.fqNameWhenAvailable?.asString() ?: fn.name.asString()
                val packageName = fn.fqNameWhenAvailable?.parent()?.asString() ?: ""
                val fileBase = File(file.fileEntry.name).nameWithoutExtension
                val facadeClass = if (packageName.isEmpty()) "${fileBase}Kt" else "$packageName.${fileBase}Kt"
                val composable = fn.hasAnnotation(COMPOSABLE_ANNOTATION)
                // Fail fast if the compose compiler did not run before us: a lowered
                // @Composable function must have the injected `$composer` param.
                if (composable && fn.parameters.none { it.name.asString() == "\$composer" }) {
                    error(
                        "@Composable @RDMA function ${fn.name.asString()} was not lowered by the compose compiler " +
                            "(missing \$composer parameter). The rdma-kernel-compiler-plugin must run after " +
                            "the compose compiler plugin.",
                    )
                }
                // The compose compiler injects synthetic `$composer`/`$changed` params and
                // rewrites `@Composable () -> Unit` types to `Function2<Composer, Int, Unit>`;
                // strip both so the manifest records the logical widget signature. The compose
                // compiler also nulls `IrValueParameter.defaultValue`, and offset-based default text
                // drops receiver/qualifier prefixes, so default text is re-parsed from the source.
                val defaultsByIndex = RdmaDefaultSupport.defaultValuesFromFunctionSource(sourceText ?: "", fn.startOffset, fn.endOffset)
                val nullableByIndex = RdmaDefaultSupport.declaredNullableFromFunctionSource(sourceText ?: "", fn.startOffset, fn.endOffset)
                val parameters = fn.parameters
                    .filter { it.kind == IrParameterKind.Regular }
                    .filter { !it.name.asString().startsWith("$") }
                    .mapIndexed { i, p -> toParameterInfo(p, sourceText, defaultsByIndex[i], nullableByIndex[i]) }
                val returnType = RdmaTypeParser.toRdmaTypeRef(fn.returnType)
                result += RdmaFunctionInfo(fn.name.asString(), qualifiedName, facadeClass, composable, parameters, returnType, suspend = fn.isSuspend)
            }
        }
        return result
    }

    fun describe(fn: IrSimpleFunction, sourceText: String? = null): RdmaFunctionInfo {
        val fqn = requireNotNull(fn.fqNameWhenAvailable).asString()
        val defaults = RdmaDefaultSupport.defaultValuesFromFunctionSource(sourceText.orEmpty(), fn.startOffset, fn.endOffset)
        val nullable = RdmaDefaultSupport.declaredNullableFromFunctionSource(sourceText.orEmpty(), fn.startOffset, fn.endOffset)
        val params = fn.parameters.filter { it.kind == IrParameterKind.Regular && !it.name.asString().startsWith("$") }
            .mapIndexed { i, p -> toParameterInfo(p, sourceText, defaults[i], nullable[i]) }
        return RdmaFunctionInfo(fn.name.asString(), fqn, "", fn.hasAnnotation(COMPOSABLE_ANNOTATION), params,
            RdmaTypeParser.toRdmaTypeRef(fn.returnType), suspend = fn.isSuspend)
    }

    private fun readSource(file: IrFile): String? {
        val psiText = (file.fileEntry as? PsiIrFileEntry)?.psiFile?.text
        if (psiText != null) return psiText
        return try {
            File(file.fileEntry.name).takeIf { it.isFile }?.readText()
        } catch (e: Exception) {
            null
        }
    }

    /** Overrides the IR-derived nullability with the source-declared one (the compose
     *  lowering widens defaulted parameter types to nullable in the IR). */
    private fun RdmaTypeRef.declaredNullable(declared: Boolean?): RdmaTypeRef =
        if (declared == null) this else copy(nullable = declared)

    private fun defaultValueText(p: IrValueParameter, sourceText: String?): String? {
        val d = p.defaultValue ?: return null
        if (sourceText == null || d.startOffset < 0 || d.endOffset < d.startOffset || d.endOffset > sourceText.length) return null
        return sourceText.substring(d.startOffset, d.endOffset).trim()
    }

    /**
     * Classifies a single parameter into VALUE / CONTENT / CALLBACK.
     *
     * The compose compiler lowers `@Composable (P..) -> R` to `Function<N+2><P.., Composer, Int, R>`,
     * so a function type that contains a `Composer` parameter is a content lambda; a function type
     * without one is a plain callback. We record the logical (un-lowered) function type.
     */
    private fun toParameterInfo(p: IrValueParameter, sourceText: String?, defaultOverride: String? = null, nullableOverride: Boolean? = null): RdmaParameterInfo {
        val hasDefault = p.defaultValue != null || defaultOverride != null
        val defaultText = defaultOverride ?: defaultValueText(p, sourceText)
        val declared = RdmaTypeParser.toRdmaTypeRef(p.type).declaredNullable(nullableOverride)
        val simple = p.type as? IrSimpleType ?: return RdmaParameterInfo(p.name.asString(), declared, hasDefault = hasDefault, defaultValue = defaultText)
        val fqn = p.type.classFqName?.asString()
        if (fqn == null || !fqn.startsWith("kotlin.Function")) {
            return RdmaParameterInfo(p.name.asString(), declared, hasDefault = hasDefault, defaultValue = defaultText)
        }
        val args = simple.arguments.mapNotNull { it.typeOrNull }
        if (args.isEmpty()) return RdmaParameterInfo(p.name.asString(), declared, hasDefault = hasDefault, defaultValue = defaultText)
        val composerIdx = args.dropLast(1).indexOfFirst { it.classFqName?.asString() == COMPOSER_FQN }
        return if (composerIdx >= 0) {
            val userParams = args.subList(0, composerIdx).map { RdmaTypeParser.toRdmaTypeRef(it) }
            RdmaParameterInfo(
                name = p.name.asString(),
                type = RdmaTypeRef(RdmaType.FunctionType(userParams, RdmaTypeRef(RdmaType.UnitType))),
                composable = true,
                hasDefault = hasDefault,
                defaultValue = defaultText,
            )
        } else {
            val userParams = args.dropLast(1).map { RdmaTypeParser.toRdmaTypeRef(it) }
            val returnType = args.lastOrNull()?.let { RdmaTypeParser.toRdmaTypeRef(it) } ?: RdmaTypeRef(RdmaType.UnitType)
            RdmaParameterInfo(
                name = p.name.asString(),
                type = RdmaTypeRef(RdmaType.FunctionType(userParams, returnType)),
                composable = false,
                hasDefault = hasDefault,
                defaultValue = defaultText,
            )
        }
    }
}
