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

import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.name.FqName

/** Validates `@Bridge` interfaces and the classes generated for them. */
object RdmaBridgeChecker {
    private val BRIDGE_ANNOTATION = FqName("io.github.dendygrobovshik.kardman.Bridge")
    private val RDMA_ANNOTATION = FqName("io.github.dendygrobovshik.kardman.RDMA")

    fun check(moduleFragment: IrModuleFragment): List<String> {
        val errors = mutableListOf<String>()
        val classes = mutableMapOf<String, IrClass>()
        val bridges = mutableListOf<IrClass>()
        for (file in moduleFragment.files) {
            for (declaration in file.declarations) {
                val cls = declaration as? IrClass ?: continue
                cls.fqNameWhenAvailable?.asString()?.let { classes[it] = cls }
                if (cls.hasAnnotation(BRIDGE_ANNOTATION)) bridges += cls
            }
        }
        for (iface in bridges) {
            val fqn = iface.fqNameWhenAvailable?.asString() ?: iface.name.asString()
            if (iface.kind != ClassKind.INTERFACE) {
                errors += "@Bridge can only annotate an interface: $fqn"
                continue
            }
            val bridgeName = "${fqn}Bridge"
            val generated = classes[bridgeName]
            if (generated == null) {
                errors += "@Bridge interface $fqn has no generated $bridgeName; apply the kardman kernel Gradle plugin"
            } else if (!generated.hasAnnotation(RDMA_ANNOTATION)) {
                errors += "generated $bridgeName must be @RDMA"
            }
        }
        return errors
    }
}
