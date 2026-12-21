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

import io.github.dendygrobovshik.kardman.types.Changelog
import io.github.dendygrobovshik.kardman.types.ChangelogChange
import io.github.dendygrobovshik.kardman.types.RdmaClassInfo
import io.github.dendygrobovshik.kardman.types.RdmaSymbolKind

/** One removal policy for every kernel module, independent of ownership. */
object RdmaRemovalPolicy {
    data class Report(val errors: List<String> = emptyList()) {
        val hasErrors: Boolean get() = errors.isNotEmpty()
    }

    fun validate(
        changelog: Changelog,
        module: String,
        removedFqns: Set<String>,
        restoredFqns: Set<String>,
    ): Report = Report(removedBoundaries(changelog, module, removedFqns)
        .filter { !it.deprecated && it.fqn !in restoredFqns }
        .map { "Cannot remove '@RDMA ${it.fqn}' without a prior @Deprecated period or a working R polyfill" })

    /**
     * A surviving class keeps its existing proxy. R currently restores a whole removed class,
     * so individual members need to remain available on the proxy for already built plugins.
     */
    fun removedClassMembers(previous: RdmaClassInfo, current: RdmaClassInfo): List<String> {
        val missing = previous.bridgeMembers() - current.bridgeMembers()
        return missing.sorted().map { member ->
            "${previous.qualifiedName}: removed $member from a retained @RDMA class. " +
                "Keep a compatible deprecated member for existing plugins and native callers."
        }
    }

    private fun RdmaClassInfo.bridgeMembers(): Set<String> = buildSet {
        (methods + internalMethods).forEach {
            val kind = if (it.isSuspend) "suspend method" else "method"
            add("$kind ${it.name}")
        }
        (properties + internalProperties).forEach {
            add("getter for ${it.name}")
            if (it.isMutable) add("setter for ${it.name}")
        }
        statics.forEach { add("companion getter for ${it.name}") }
        staticMethods.forEach { add("companion method ${it.name}") }
    }

    /**
     * The removed `@RDMA` boundary symbols (classes / top-level functions / top-level properties)
     * among [removedFqns], with their last-known metadata. These are the symbols that, when
     * removed without a completed migration, need an `R` polyfill.
     */
    fun removedBoundaries(changelog: Changelog, module: String, removedFqns: Set<String>): List<ChangelogChange> {
        if (removedFqns.isEmpty()) return emptyList()
        val lastKnown = RdmaChangelog.lastKnown(changelog, module)
        return removedFqns.mapNotNull { fqn ->
            val info = lastKnown[fqn] ?: return@mapNotNull null
            if (!info.isRdma) return@mapNotNull null
            val kind = info.symbolKind ?: return@mapNotNull null
            val boundary = kind == RdmaSymbolKind.CLASS ||
                kind == RdmaSymbolKind.TOP_LEVEL_FUNCTION ||
                kind == RdmaSymbolKind.TOP_LEVEL_PROPERTY
            if (!boundary) null else info
        }.sortedBy { it.fqn }
    }
}
