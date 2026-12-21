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

import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrDeclaration
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.ir.util.primaryConstructor
import org.jetbrains.kotlin.name.FqName

private val HOST_ONLY_ANNOTATION = FqName("io.github.dendygrobovshik.kardman.HostOnly")

internal fun IrDeclaration.isHostOnly(): Boolean =
    hasAnnotation(HOST_ONLY_ANNOTATION) ||
        (this is IrSimpleFunction && overriddenSymbols.any { it.owner.isHostOnly() })

internal fun IrClass.rdmaPrimaryConstructor() =
    primaryConstructor?.takeUnless { it.isHostOnly() }
