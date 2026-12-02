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
package io.github.dendygrobovshik.kardman.store

import io.github.dendygrobovshik.kardman.kernel.RdmaBundleFiles
import io.github.dendygrobovshik.kardman.kernel.RdmaChangelog
import io.github.dendygrobovshik.kardman.kernel.RdmaPolyfillIndex
import io.github.dendygrobovshik.kardman.types.PolyfillIndex
import io.github.dendygrobovshik.kardman.kernel.RdmaPluginReleases
import io.github.dendygrobovshik.kardman.types.Changelog
import io.github.dendygrobovshik.kardman.types.ChangelogChangeKind
import io.github.dendygrobovshik.kardman.types.ChangelogEntry
import io.github.dendygrobovshik.kardman.types.UpdateSeverity
import io.github.dendygrobovshik.kardman.types.PluginRelease
import io.github.dendygrobovshik.kardman.types.PluginState
import io.github.dendygrobovshik.kardman.types.ResyncRequest
import io.github.dendygrobovshik.kardman.types.ResyncResponse
import io.github.dendygrobovshik.kardman.types.ResyncStatus
import java.io.File
import java.time.Instant

/**
 * The in-memory store: the plugin registry, the changelog (source of truth) and the re-sync
 * reconciliation (§8.2). It is the single place that computes the plugin state and severity on
 * every re-sync.
 */
class RdmaStore(
    private var changelog: Changelog = Changelog(),
) {
    private val releases = mutableMapOf<String, MutableList<PluginRelease>>()
    private val usageBySymbol = mutableMapOf<String, Int>()
    private val bundles = mutableMapOf<String, ByteArray>()
    private val gzipped = mutableMapOf<String, ByteArray>()
    private var totalLive = 0
    private var index = PolyfillIndex()
    // Live plugin versions seen by re-sync ("<pluginId>@<version>"), persisted in
    // `versions/telemetry.json`: the usage the `R` retention policy reads (§7.3).
    private val seen = mutableMapOf<String, LivePlugin>()

    /** Directory holding `changelog.json`, `plugins/` and `bundles/`; used by [reload]. */
    var versionsDir: File? = null

    /**
     * Re-reads the changelog, plugin releases and bundles from disk. The store is static (§8.1):
     * CI populates [versionsDir], and re-sync serves from it. Reloading lets a long-running server
     * pick up newly published releases without restarting.
     */
    @Synchronized
    fun reload() {
        val dir = versionsDir ?: return
        val nextReleases = RdmaPluginReleases.loadAll(dir)
        val nextChangelog = File(dir, "changelog.json").takeIf { it.isFile }?.let(RdmaChangelog::read) ?: Changelog()
        val nextIndex = RdmaPolyfillIndex.read(dir)
        loadBundles(File(dir, "bundles"))
        releases.clear()
        nextReleases.values.flatten().forEach(::registerRelease)
        changelog = nextChangelog
        index = nextIndex
        File(dir, TELEMETRY_FILE).takeIf { it.isFile }?.let { f -> runCatching { seen.putAll(decodeTelemetry(f.readText())) } }
    }

    /** The polyfill index (normally read from `versions/polyfills.json` by [reload]). */
    @Synchronized
    fun setPolyfillIndex(index: PolyfillIndex) {
        this.index = index
    }

    /**
     * The polyfill bundles [target] needs on host `(H, G)`, or null when the store does not have
     * them (compatibility.md §8.2): for each kernel module the plugin uses that changed after
     * `H` up to the kernel the plugin was built against, an `F` built at least that recently.
     */
    private fun fPolyfillsFor(target: PluginRelease, hostVersion: Int, hostGeneration: String): Map<String, String>? {
        val builtAgainst = target.contract.builtAgainstKernel
        val keys = linkedMapOf<String, String>()
        for (module in target.contract.moduleDeps) {
            val lastChange = RdmaChangelog.lastChange(changelog, module, builtAgainst)
            if (lastChange <= hostVersion) continue
            val ref = index.f[module]?.get(hostVersion.toString())?.get(hostGeneration) ?: return null
            if (ref.version < lastChange) return null
            keys[module] = ref.hash
        }
        return keys
    }

    @Synchronized
    fun registerRelease(release: PluginRelease) {
        releases.getOrPut(release.contract.pluginId) { mutableListOf() }.add(release)
    }

    /** Loads plugin releases from the `versions/plugins/` directory. */
    @Synchronized
    fun loadReleases(versionsDir: File) {
        RdmaPluginReleases.loadAll(versionsDir).values.forEach { list -> list.forEach { registerRelease(it) } }
    }

    /**
     * Stores a downloadable bundle (polyfill or plugin bundle) under a content key (§8.1), with
     * its release-time gzip copy when there is one ([RdmaBundleFiles]).
     */
    @Synchronized
    fun putBundle(key: String, bytes: ByteArray, gzipped: ByteArray? = null) {
        bundles[key] = bytes
        if (gzipped != null) this.gzipped[key] = gzipped else this.gzipped.remove(key)
    }

    @Synchronized
    fun bundle(key: String): ByteArray? = bundles[key]

    /** The bundle's gzip copy made at release time, or null when it was published without one. */
    @Synchronized
    fun gzippedBundle(key: String): ByteArray? = gzipped[key]

    /**
     * Loads bundles from a `bundles/` directory: each file is stored under its file name as the
     * content key (§8.1). Keys are `F:<module>:<H>` / `R:<module>` / plugin-bundle sha256 hashes.
     */
    @Synchronized
    fun loadBundles(dir: File) {
        if (!dir.isDirectory) return
        dir.listFiles { f -> f.isFile && !f.name.endsWith(RdmaBundleFiles.GZIP_SUFFIX) && !f.name.startsWith(".") }?.forEach { f ->
            val gz = File(dir, f.name + RdmaBundleFiles.GZIP_SUFFIX).takeIf { it.isFile }?.readBytes()
            putBundle(f.name, f.readBytes(), gz)
        }
    }

    @Synchronized
    fun setChangelog(changelog: Changelog) {
        this.changelog = changelog
    }

    @Synchronized
    fun changelog(): Changelog = changelog

    /** Telemetry of live plugins for the `R` retention policy (§7.3). */
    @Synchronized
    fun recordLive(usedSymbols: List<String>) {
        totalLive++
        val needed = usedSymbols.toMutableSet()
        val queue = ArrayDeque(usedSymbols)
        while (queue.isNotEmpty()) {
            val symbol = queue.removeFirst()
            val dependencies = index.r.values.flatMap { it.values }.flatten()
                .filter { symbol in it.symbols }.flatMap { it.dependencies }
            for (dependency in dependencies) if (needed.add(dependency)) queue.addLast(dependency)
        }
        needed.forEach { usageBySymbol[it] = (usageBySymbol[it] ?: 0) + 1 }
    }

    @Synchronized
    fun resync(request: ResyncRequest, now: Instant = Instant.now()): ResyncResponse {
        // A newly introduced plugin module may have an F for an older host, but no native
        // callers there. Its artifact is selected through that plugin's moduleDeps below.
        val bakedModules = request.hostModules?.toSet() ?: changelog.entries
            .filter { it.version <= request.hostVersion }.map { it.module }.toSet()
        val forward = index.f.toSortedMap().filterKeys { it in bakedModules }.mapNotNull { (module, hosts) ->
            hosts[request.hostVersion.toString()]?.get(request.hostGeneration)?.let { module to it.hash }
        }.toMap()
        val id = request.pluginId ?: return ResyncResponse(null, PluginState.CURRENT, UpdateSeverity.NONE,
            ResyncStatus.CURRENT, 0, 0, forward = forward)
        val releasesForHost = releases[id].orEmpty()
            .filter { it.contract.builtAgainstToolchain == request.hostGeneration }
        val current = releasesForHost.firstOrNull { it.contract.version == request.version }
        val removals = changelog.entries.flatMap { entry ->
            entry.changes.filter { it.kind == ChangelogChangeKind.REMOVE }.map { it.fqn to entry }
        }.toMap()
        val native = mutableMapOf<String, Map<String, String>>()
        fun nativeModule(module: String): Map<String, String> = native.getOrPut(module) {
            RdmaChangelog.manifest(changelog, module, request.hostVersion)
        }
        fun removalNeedingBundle(fqn: String): ChangelogEntry? {
            val removal = removals[fqn] ?: return null
            return removal.takeUnless { fqn in nativeModule(it.module) }
        }
        fun retained(fqn: String, removal: ChangelogEntry): Boolean {
            val removedAt = Instant.parse(removal.time)
            return RdmaStoreEngine.isRRetained(removedAt, now, usageFraction(fqn, now))
        }
        fun reverse(fqn: String): List<String>? {
            val visiting = mutableSetOf<String>()
            val bundles = linkedSetOf<String>()
            fun resolve(symbol: String): Boolean {
                if (!visiting.add(symbol)) return true
                val removed = removalNeedingBundle(symbol)
                val ref = if (removed != null) {
                    if (!retained(symbol, removed)) return false
                    index.r[removed.module]?.get(request.hostGeneration)?.firstOrNull {
                        it.version == removed.version && symbol in it.symbols
                    } ?: return false
                } else {
                    val owner = changelog.entries.lastOrNull { entry ->
                        entry.changes.any { it.fqn == symbol && it.kind != ChangelogChangeKind.REMOVE }
                    } ?: return false
                    val nativeState = nativeModule(owner.module)
                    if (symbol in nativeState && owner.module in bakedModules) return true
                    if (nativeState.isNotEmpty() && owner.module !in bakedModules) return false
                    val forwardRef = index.f[owner.module]?.get(request.hostVersion.toString())?.get(request.hostGeneration)
                        ?: return false
                    if (forwardRef.version < owner.version) return false
                    forwardRef
                }
                for (dependency in ref.dependencies) if (!resolve(dependency)) return false
                bundles += ref.hash
                return true
            }
            return if (resolve(fqn)) bundles.toList() else null
        }
        fun stateOf(release: PluginRelease): PluginState = RdmaStoreEngine.pluginState(changelog, release.contract.usedSymbols) { fqn ->
            removalNeedingBundle(fqn)?.let { reverse(fqn) != null } ?: true
        }

        // A candidate is runnable only when every dependency of *that release* exists on this
        // host or has an indexed artifact for this generation. Installed state drives severity.
        data class Candidate(val release: PluginRelease, val forward: Map<String, String>, val reverse: List<String>)
        val target = releasesForHost.sortedByDescending { it.contract.version }.firstNotNullOfOrNull { release ->
            if (release.contract.minHost > request.hostVersion) return@firstNotNullOfOrNull null
            // A cumulative F is compiled against this H's native module. It cannot replace
            // an entire module that this particular app omitted when that baseline was nonempty.
            val missingModule = request.hostModules != null &&
                release.contract.moduleDeps.any { it !in bakedModules && nativeModule(it).isNotEmpty() }
            if (missingModule) return@firstNotNullOfOrNull null
            val f = fPolyfillsFor(release, request.hostVersion, request.hostGeneration) ?: return@firstNotNullOfOrNull null
            val r = mutableListOf<String>()
            for (fqn in release.contract.usedSymbols) {
                val removal = removalNeedingBundle(fqn) ?: continue
                r += reverse(fqn) ?: return@firstNotNullOfOrNull null
            }
            Candidate(release, f, r.distinct())
        }
        val state = current?.let(::stateOf) ?: target?.release?.let(::stateOf) ?: PluginState.CURRENT
        if (current != null && state != PluginState.BROKEN) {
            val needed = current.contract.usedSymbols.toMutableSet()
            val queue = ArrayDeque(current.contract.usedSymbols)
            while (queue.isNotEmpty()) {
                val symbol = queue.removeFirst()
                val removal = removals[symbol] ?: continue
                val ref = index.r[removal.module]?.get(request.hostGeneration)?.firstOrNull {
                    it.version == removal.version && symbol in it.symbols
                } ?: continue
                for (dependency in ref.dependencies) if (needed.add(dependency)) queue.addLast(dependency)
            }
            recordSeen(id, request.version, needed.toList(), now)
        }
        val status = when {
            target == null && state == PluginState.BROKEN -> ResyncStatus.REFUSED
            target == null -> ResyncStatus.UNAVAILABLE
            target.release.contract.version != request.version -> ResyncStatus.UPDATE
            else -> ResyncStatus.CURRENT
        }
        val pluginForward = target?.forward.orEmpty()
        return ResyncResponse(id, state, RdmaStoreEngine.severityFor(state), status, request.version,
            target?.release?.contract?.version ?: request.version, target?.release?.bundleHash,
            (pluginForward.values + target?.reverse.orEmpty()).distinct(), forward + pluginForward)
    }

    private fun recordSeen(pluginId: String, version: Int, usedSymbols: List<String>, now: Instant) {
        seen["$pluginId@$version"] = LivePlugin(now.toString(), usedSymbols.distinct())
        val dir = versionsDir ?: return
        runCatching { File(dir, TELEMETRY_FILE).writeText(encodeTelemetry(seen)) }
    }

    /**
     * The share of live plugin versions using [fqn]: those seen by re-sync within the retention
     * window, plus any recorded through [recordLive].
     */
    private fun usageFraction(fqn: String, now: Instant = Instant.now()): Double {
        val cutoff = now.minus(java.time.Duration.ofDays(RdmaStoreEngine.RETENTION_DAYS))
        val live = seen.values.filter { runCatching { Instant.parse(it.lastSeen) }.getOrNull()?.isAfter(cutoff) == true }
        val total = totalLive + live.size
        if (total == 0) return 0.0
        return ((usageBySymbol[fqn] ?: 0) + live.count { fqn in it.usedSymbols }).toDouble() / total
    }

    private companion object {
        const val TELEMETRY_FILE = "telemetry.json"

        fun encodeTelemetry(seen: Map<String, LivePlugin>): String =
            kotlinx.serialization.json.JsonObject(
                seen.mapValues { (_, p) ->
                    kotlinx.serialization.json.JsonObject(
                        mapOf(
                            "lastSeen" to kotlinx.serialization.json.JsonPrimitive(p.lastSeen),
                            "usedSymbols" to kotlinx.serialization.json.JsonArray(p.usedSymbols.map { kotlinx.serialization.json.JsonPrimitive(it) }),
                        ),
                    )
                },
            ).toString()

        fun decodeTelemetry(text: String): Map<String, LivePlugin> {
            val root = kotlinx.serialization.json.Json.parseToJsonElement(text) as kotlinx.serialization.json.JsonObject
            return root.mapValues { (_, v) ->
                val o = v as kotlinx.serialization.json.JsonObject
                LivePlugin(
                    (o["lastSeen"] as kotlinx.serialization.json.JsonPrimitive).content,
                    (o["usedSymbols"] as kotlinx.serialization.json.JsonArray).map { (it as kotlinx.serialization.json.JsonPrimitive).content },
                )
            }
        }
    }
}

/** A plugin version seen by re-sync: when last, and the kernel symbols it uses. */
data class LivePlugin(val lastSeen: String, val usedSymbols: List<String>)
