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

import io.github.dendygrobovshik.kardman.types.RdmaAnalysis
import io.github.dendygrobovshik.kardman.types.RdmaManifest

/**
 * Merges the kernel analyses of one module from several platforms (android, ios) into the
 * analysis a release works with: a declaration's hash covers every platform, so a change that
 * exists on one platform only (an `actual`) is still a change; it is emulatable only if it is on
 * every platform; uses and manual polyfills are united. Pass the same platforms on every release
 * — changing the set changes every hash.
 */
object RdmaAnalysisMerge {
    fun merge(analyses: List<RdmaAnalysis>): RdmaAnalysis {
        require(analyses.isNotEmpty()) { "no analysis given" }
        if (analyses.size == 1) return analyses.single()
        val module = analyses.first().moduleId
        require(analyses.all { it.moduleId == module }) { "analyses of different modules: ${analyses.map { it.moduleId }}" }
        val byFqn = LinkedHashMap<String, MutableList<io.github.dendygrobovshik.kardman.types.RdmaDeclaration>>()
        for (a in analyses) for (d in a.declarations) byFqn.getOrPut(d.fqn) { mutableListOf() } += d
        val declarations = byFqn.values.map { variants ->
            // A private property can share a Kotlin name with an exported function.
            // Keep the boundary declaration when folding both into the same FQN.
            val base = variants.firstOrNull { it.isRdma } ?: variants.first()
            val results = variants
                .filter { it.isRdma && it.kind == base.kind && it.signature != null }
                .map { it.returnType }
                .distinct()
            require(results.size <= 1) {
                "${base.fqn}: platform analyses disagree on the return type: ${results.joinToString { it ?: "<missing>" }}"
            }
            val apiVariants = variants.filter { it.isRdma && it.kind == base.kind && it.signature != null }
            require(apiVariants.map { it.signature!!.map { p -> p.toSignatureEntry() } }.distinct().size <= 1) {
                "${base.fqn}: platform analyses disagree on the parameter signature"
            }
            require(apiVariants.map { it.suspend to it.composable }.distinct().size <= 1) {
                "${base.fqn}: platform analyses disagree on suspend/composable ABI"
            }
            val portable = variants.filter { it.kind == base.kind && it.isRdma == base.isRdma }.map { it.hash }.distinct().size <= 1
            if (variants.size == 1) base
            else base.copy(
                hash = RdmaContentHasher.sha256(variants.joinToString("|") { it.hash }),
                emulatable = variants.all { it.emulatable } && portable,
                emulationBlocker = variants.firstNotNullOfOrNull { it.emulationBlocker }
                    ?: if (portable) null else "platform-specific source bodies require one portable manual polyfill",
                classPolyfill = (variants.firstOrNull { it.classPolyfill?.blocker != null }?.classPolyfill ?: base.classPolyfill)?.let { shape ->
                    shape.copy(api = shape.api?.copy(nativeReplacement = variants.all { it.classPolyfill?.api?.nativeReplacement == true }))
                },
                nativeRefs = variants.flatMap { it.nativeRefs }.distinct().sorted(),
            )
        }
        return RdmaAnalysis(
            moduleId = module,
            declarations = declarations,
            uses = analyses.flatMap { it.uses }.distinct(),
            polyfills = analyses.flatMap { it.polyfills }.groupBy { it.target }.values.map { variants ->
                val base = variants.first()
                base.copy(implementation = base.implementation?.copy(
                    emulatable = variants.all { it.implementation?.emulatable == true } && variants.map { it.implementation?.hash }.distinct().size <= 1,
                    emulationBlocker = if (variants.map { it.implementation?.hash }.distinct().size <= 1) null else "manual polyfill bodies differ between platforms",
                    nativeRefs = variants.flatMap { it.implementation?.nativeRefs.orEmpty() }.distinct().sorted(),
                ))
            },
            bridgeFunctions = analyses.flatMap { it.bridgeFunctions }.distinctBy { it.fqn },
            bridgeApi = analyses.mapNotNull { it.bridgeApi }.takeIf { it.isNotEmpty() }?.let { apis -> RdmaManifest(
                apis.flatMap { it.classes }.distinctBy { it.qualifiedName },
                apis.flatMap { it.functions }.distinctBy { it.qualifiedName },
                apis.flatMap { it.enums }.distinctBy { it.qualifiedName },
            ) },
        )
    }
}
