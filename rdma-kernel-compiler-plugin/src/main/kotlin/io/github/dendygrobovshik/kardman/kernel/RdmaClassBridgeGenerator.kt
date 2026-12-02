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

import io.github.dendygrobovshik.kardman.types.RdmaClassInfo
import java.io.OutputStream

internal class RdmaClassBridgeGenerator(
    private val kernelPackage: String,
    private val moduleId: String,
    private val output: (String, String) -> OutputStream,
) {
    fun generate(classes: List<RdmaClassInfo>) {
        val wrappers = classes.filter { it.nativeReplacement }.sortedBy { it.qualifiedName }.mapIndexed { index, info ->
            val args = info.constructors.single().parameters.joinToString { parameter ->
                when {
                    parameter.nullable -> "null"
                    parameter.type == "kotlin.String" -> "\"\""
                    parameter.type == "kotlin.Boolean" -> "false"
                    parameter.type == "kotlin.Float" -> "0f"
                    parameter.type == "kotlin.Double" -> "0.0"
                    else -> "0"
                }
            }
            info.packageName to "fun shell$index(id: Long): ${info.qualifiedName} = $kernelPackage.rdma_classShell(id) { ${info.qualifiedName}($args) }"

        }
        val facade = "RdmaClassShells" + if (moduleId.isEmpty()) "" else "_$moduleId"
        writeJniFacade(output, facade, jniWrapperPackage(kernelPackage, moduleId), wrappers)
    }
}
