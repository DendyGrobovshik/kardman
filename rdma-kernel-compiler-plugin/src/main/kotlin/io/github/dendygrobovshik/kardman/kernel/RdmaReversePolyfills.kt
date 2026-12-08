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

import io.github.dendygrobovshik.kardman.types.ChangelogChange
import io.github.dendygrobovshik.kardman.types.RdmaAnalysis
import io.github.dendygrobovshik.kardman.types.RdmaDeclaration
import io.github.dendygrobovshik.kardman.types.RdmaSymbolKind
import io.github.dendygrobovshik.kardman.types.RdmaSymbolSources
import java.io.File

/** Plans R from saved implementations, never from a file whose declaration was deleted. */
internal object RdmaReversePolyfills {
    data class Source(
        val declaration: RdmaDeclaration,
        val text: String,
        val file: String,
        val export: String? = null,
    )
    data class Plan(
        val sources: List<Source>,
        val symbols: Set<String>,
        val dependencies: Set<String>,
        val errors: List<String>,
    )

    fun plan(current: RdmaAnalysis, removed: List<ChangelogChange>, snapshot: RdmaSymbolSources): Plan {
        val old = snapshot.analysis
        val exports = linkedMapOf<String, Source>()
        val nodeOrigins = mutableMapOf<String, RdmaAnalysis>()
        val symbols = sortedSetOf<String>()
        val dependencies = sortedSetOf<String>()
        val errors = mutableListOf<String>()
        val removedNames = removed.map { it.fqn }.toSet()
        for (boundary in removed) {
            val target = boundary.fqn
            val liveManual = current.polyfills.firstOrNull { it.target == target }
            val savedManual = old?.polyfills?.firstOrNull { it.target == target }
            val origin = if (liveManual != null) current else old
            if (origin == null) {
                errors += "$target: cannot verify R emulatability without the saved release analysis"
                continue
            }
            val implementation = liveManual?.fqn ?: savedManual?.fqn ?: target
            val declarations = origin.declarations + origin.polyfills.mapNotNull { it.implementation }
            val byNode = declarations.groupBy(RdmaSubgraph::nodeOf)
            val root = declarations.firstOrNull { it.fqn == implementation }
            if (root == null) {
                errors += "$target: missing saved implementation metadata"
                continue
            }
            val rootProblem = when {
                boundary.symbolKind == RdmaSymbolKind.TOP_LEVEL_PROPERTY -> "top-level property R bridges are unavailable"
                boundary.symbolKind == RdmaSymbolKind.CLASS && (liveManual != null || savedManual != null) -> "manual class polyfills are unavailable"
                boundary.symbolKind == RdmaSymbolKind.CLASS -> root.classPolyfill?.blocker
                    ?: if (root.classPolyfill == null) "class ABI is unavailable" else null
                else -> null
            }
            val nodes = linkedSetOf<String>()
            val deps = sortedSetOf<String>()
            val boundaries = origin.declarations.filter { it.isRdma }.map(RdmaSubgraph::nodeOf).toSet() +
                origin.bridgeFunctions.map { it.fqn }
            val edges = origin.uses.groupBy({ it.from }, { it.to })
            val queue = ArrayDeque(listOf(implementation))
            while (queue.isNotEmpty()) {
                val node = queue.removeFirst()
                if (node != implementation && node in boundaries) {
                    deps += node
                    continue
                }
                if (!nodes.add(node)) continue
                queue.addAll(edges[node].orEmpty())
            }
            val implementationProblem = nodes.asSequence().flatMap { byNode[it].orEmpty().asSequence() }
                .firstOrNull { !it.emulatable }?.let { declaration ->
                    "${declaration.fqn} cannot execute in Hermes" +
                        declaration.emulationBlocker?.let { " ($it)" }.orEmpty() +
                        declaration.nativeRefs.takeIf { it.isNotEmpty() }?.joinToString(prefix = " (", postfix = ")").orEmpty()
                }
            val problem = rootProblem ?: implementationProblem
            if (problem != null) {
                if (!boundary.deprecated) errors += "$target cannot be restored by R: $problem; keep the API and deprecate it before removal"
                continue
            }
            val captured = mutableListOf<Source>()
            for (node in nodes) {
                val declaration = byNode[node]?.firstOrNull { it.fqn == node }
                if (declaration == null) {
                    errors += "$target: missing dependency metadata for $node"
                    continue
                }
                val text = if (liveManual == null) snapshot.sources[node] else declaration.sourceRange?.let { range ->
                    val source = File(range.file).takeIf { it.isFile }?.readText() ?: return@let null
                    if (range.start < 0 || range.end > source.length) return@let null
                    val header = source.lineSequence().filter {
                        it.trimStart().startsWith("package ") || it.trimStart().startsWith("import ") && !it.trim().endsWith(".RDMA")
                    }.joinToString("\n")
                    header + "\n\n" + source.substring(range.start, range.end)
                }
                if (text == null) {
                    errors += "$target: missing source snapshot for $node"
                    continue
                }
                captured += Source(declaration, text, declaration.sourceRange?.file ?: node,
                    target.takeIf { node == implementation })
            }
            for (source in captured) {
                val previous = exports[source.declaration.fqn]
                if (previous != null && (previous.text != source.text || previous.export != null && source.export != null && previous.export != source.export)) {
                    errors += "$target: incompatible R implementations for ${source.declaration.fqn}"
                } else {
                    exports[source.declaration.fqn] = source.copy(export = source.export ?: previous?.export)
                    nodeOrigins[source.declaration.fqn] = origin.copy(declarations = declarations)
                }
            }
            symbols += target
            dependencies += deps - target
        }
        // A restored entry cannot call another removed API for which no implementation exists.
        for (dependency in dependencies.intersect(removedNames) - symbols) {
            errors += "$dependency is required by an R polyfill but cannot itself be restored"
        }
        // Apply the existing runtime-local state rule to the retained closure as well.
        if (old != null && symbols.isNotEmpty()) {
            val nodes = exports.keys
            val combined = old.copy(
                declarations = nodeOrigins.flatMap { (node, origin) -> origin.declarations.filter { RdmaSubgraph.nodeOf(it) == node } } +
                    current.declarations.filter { RdmaSubgraph.nodeOf(it) !in nodes },
                uses = nodeOrigins.flatMap { (node, origin) -> origin.uses.filter { it.from == node } } +
                    current.uses.filter { it.from !in nodes },
            )
            val oldHashes = old.declarations.associate { it.fqn to it.hash }
            val changed = current.declarations.filter { declaration ->
                oldHashes[declaration.fqn]?.let { it != declaration.hash } == true
            }.map { it.fqn }.toSet()
            errors += RdmaStateSplit.detect(combined, RdmaDirtySet(changed = changed), PolyfillResult(symbols, nodes)).map { it.message() }
        }
        return Plan(exports.values.toList(), symbols, dependencies, errors.distinct())
    }
}
