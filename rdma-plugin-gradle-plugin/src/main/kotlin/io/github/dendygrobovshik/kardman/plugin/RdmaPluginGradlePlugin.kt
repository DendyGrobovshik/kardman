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
package io.github.dendygrobovshik.kardman.plugin

import io.github.dendygrobovshik.kardman.types.RdmaConfig
import io.github.dendygrobovshik.kardman.types.RdmaToml
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.provider.Provider
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilation
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilerPluginSupportPlugin
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import org.jetbrains.kotlin.gradle.plugin.SubpluginArtifact
import org.jetbrains.kotlin.gradle.plugin.SubpluginOption
import org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask
import groovy.json.JsonSlurper
import groovy.json.JsonOutput
import java.io.File
import java.net.URLEncoder

private const val DEFAULT_PLUGIN_PROJECT = ":plugin"
private const val DEFAULT_PLUGIN_ROOT_PACKAGE = "com.example.plugin"
private const val DEFAULT_KERNEL_PROJECT = ":kernel"
private const val DEFAULT_KERNEL_ROOT_PACKAGE = "com.example.kernel"

/** Loads the project's `rdma.toml` (overridable via `-PrdmaConfigFile`). */
private fun Project.rdmaConfig(): RdmaConfig {
    val file = findProperty("rdmaConfigFile")?.toString()?.let {
        val f = File(it); if (f.isAbsolute) f else File(rootProject.projectDir, it)
    } ?: File(rootProject.projectDir, "rdma.toml")
    return RdmaToml.load(file)
}

/** The package of this plugin module, derived from its username path segment. */
private fun Project.pluginPackage(): String {
    val rootPackage = rdmaConfig().plugin.rootPackage.ifEmpty { DEFAULT_PLUGIN_ROOT_PACKAGE }
    val username = pluginUsername()
    return if (username.isEmpty()) rootPackage else "$rootPackage.$username"
}

/** The username segment of this plugin module (first path segment after the plugin container). */
private fun Project.pluginUsername(): String {
    val container = rdmaConfig().plugin.project.ifEmpty { DEFAULT_PLUGIN_PROJECT }
    return path.removePrefix(container).removePrefix(":").substringBefore(':')
}

/** Package of a kernel module identified by its project path. */
private fun kernelPackageOf(root: Project, kernelContainer: String, kernelPath: String, rootPackage: String): String {
    val suffix = kernelPath.removePrefix(kernelContainer).removePrefix(":").replace(':', '.')
    return if (suffix.isEmpty()) rootPackage else "$rootPackage.$suffix"
}

/** Sanitized module id of a kernel module path (mirrors `RdmaKernelGradlePlugin.kernelModuleId`). */
private fun kernelModuleIdOf(kernelContainer: String, kernelPath: String): String {
    val suffix = kernelPath.removePrefix(kernelContainer).removePrefix(":").replace(':', '_').replace('.', '_')
    return if (suffix.isEmpty()) "default" else suffix
}

/** Stable plugin id from the project path, e.g. `:plugin:alice:counter` → `alice:counter`. */
private fun Project.pluginId(): String {
    val container = rdmaConfig().plugin.project.ifEmpty { DEFAULT_PLUGIN_PROJECT }
    val suffix = path.removePrefix(container).removePrefix(":")
    return suffix.replace(':', '.').replaceFirst('.', ':')
}

/** The kernel versioning directory (changelog + derived snapshots). */
private fun Project.rdmaVersionsDir(): File {
    val dir = findProperty("rdmaVersionsDir")?.toString()
        ?: rootProject.findProperty("rdmaVersionsDir")?.toString()
        ?: "versions"
    val file = File(dir)
    return if (file.isAbsolute) file else File(rootProject.projectDir, dir)
}

/** Latest kernel version from `<rdmaVersionsDir>/changelog.json` (the `builtAgainstKernel` value). */
private fun Project.builtAgainstVersion(): Int {
    val changelog = File(rdmaVersionsDir(), "changelog.json")
    if (!changelog.isFile) {
        throw GradleException(
            "Kernel has not been released: no changelog at ${changelog.absolutePath}. " +
                "Run a static release of the kernel modules first.",
        )
    }
    val parsed = JsonSlurper().parseText(changelog.readText()) as Map<*, *>
    val entries = parsed["entries"] as? List<*>
        ?: throw GradleException("Malformed changelog at ${changelog.absolutePath}: missing 'entries'")
    return entries.mapNotNull { (it as? Map<*, *>)?.get("version") as? Number }
        .maxOfOrNull { it.toInt() }
        ?: throw GradleException("Malformed changelog at ${changelog.absolutePath}: no versioned entries")
}

/**
 * The plugin's declared `minHost` (compatibility.md §5.3). It moves only when the developer sets
 * `rdmaMinHost`; otherwise it is the oldest host the plugin can meet: the oldest supported kernel
 * (`kernel.oldestActiveKernel`) or, without a support floor, the first released kernel. A plugin
 * that needs a newer host fails to build instead of silently dropping older hosts.
 */
private fun Project.declaredMinHost(): Int {
    (findProperty("rdmaMinHost") ?: rootProject.findProperty("rdmaMinHost"))?.toString()?.toIntOrNull()?.let { return it }
    val changelog = File(rdmaVersionsDir(), "changelog.json")
    val first = if (changelog.isFile) {
        val parsed = JsonSlurper().parseText(changelog.readText()) as Map<*, *>
        (parsed["entries"] as? List<*>).orEmpty()
            .mapNotNull { (it as? Map<*, *>)?.get("version") as? Number }
            .minOfOrNull { it.toInt() } ?: 0
    } else {
        0
    }
    return maxOf(first, rdmaConfig().kernel.oldestActiveKernel ?: 0)
}

/** Merged floor map (node FQN → floor) over the visible kernel modules. */
private fun Project.floorMap(kernelContainer: String, visiblePaths: List<String>): Map<String, Int> {
    val merged = mutableMapOf<String, Int>()
    for (kernelPath in visiblePaths) {
        val moduleId = kernelModuleIdOf(kernelContainer, kernelPath)
        val file = File(rdmaVersionsDir(), "$moduleId/rdma_floor.json")
        if (!file.isFile) continue
        try {
            val parsed = JsonSlurper().parseText(file.readText()) as Map<*, *>
            for ((k, v) in parsed) {
                val key = k as? String ?: continue
                val value = (v as? Number)?.toInt() ?: continue
                merged[key] = maxOf(merged[key] ?: 0, value)
            }
        } catch (e: Exception) {
            // ignore a malformed floor file — minHost simply falls back to 0
        }
    }
    return merged
}

private fun runtimeBridgeSource(pluginPackage: String, pluginId: String) = """package $pluginPackage

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composer
import androidx.compose.runtime.CompositionTracer
import androidx.compose.runtime.InternalComposeTracingApi
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import kotlin.js.unsafeCast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

// Runs even for entry modules whose new version registers no components. The optional
// call allows the same bytecode to load on hosts predating transactional registration.
@OptIn(kotlin.ExperimentalStdlibApi::class, kotlin.js.ExperimentalJsExport::class)
@kotlin.js.JsExport
@kotlin.js.EagerInitialization
val rdmaPluginIdentity: String = "$pluginId".also { id ->
    if (jsTypeOf(RDMA.asDynamic().declarePlugin) == "function") RDMA.declarePlugin(id)
}

external object RDMA {
    fun declarePlugin(pluginId: String)
    fun registerComponent(name: String, paramDescs: String, content: dynamic, pluginId: String)
    fun setComposerEmpty(empty: Any)
    fun mutableStateOf(value: dynamic, typeDesc: String): dynamic
    fun derivedStateOf(calculation: dynamic, typeDesc: String, pluginId: String): dynamic
    fun mutableStateListOf(elements: dynamic, typeDesc: String): dynamic
    fun mutableStateMapOf(entries: dynamic, typeDesc: String): dynamic
    fun registerContinuation(onResult: dynamic, onError: dynamic): dynamic
    fun registerBlock(block: dynamic, pluginId: String): dynamic
    fun sideEffect(blockId: dynamic)
    fun disposableEffect(keys: dynamic, effectFn: dynamic)
    var listKind: ((dynamic) -> Int)?
    var mapKind: ((dynamic) -> Int)?
    var mapToEntries: ((dynamic) -> dynamic)?
    var longToParts: ((dynamic) -> dynamic)?
    var longFromParts: ((Int, Int) -> dynamic)?
    var listMethodNames: (() -> dynamic)?
    var mapMethodNames: (() -> dynamic)?
    var collectionPrototypes: (() -> dynamic)?
    var installTracer: ((Boolean) -> Unit)?
    val tracing: Boolean?
    fun traceStart(key: Int, dirty1: Int, dirty2: Int, info: String)
    fun traceEnd()
}

fun rdmaListKind(value: Any?): Int = when {
    value is ArrayList<*> -> 0
    value === emptyList<Any?>() -> 1
    else -> 2
}

fun rdmaMapKind(value: Any?): Int = when {
    value is LinkedHashMap<*, *> -> 0
    value is HashMap<*, *> -> 1
    value === emptyMap<Any?, Any?>() -> 2
    else -> 3
}

fun rdmaMapToEntries(value: Any?): dynamic {
    val out = js("[]")
    (value as Map<Any?, Any?>).entries.forEach { e ->
        val entry = js("[]")
        entry.push(e.key)
        entry.push(e.value)
        out.push(entry)
    }
    return out
}

// `Long` crossings (docs/design/type_descriptors.md#long-policy): a Kotlin/JS `Long`
// is a `Long(low, high)` object, not a JS number. The C++ boundary asks these two
// converters for its exact halves (and for a Long built from halves), so every Long
// keeps all 64 bits in both directions and plugin-side Long arithmetic keeps
// working on returned values. Returns `null` for values that are not a `Long` —
// the boundary turns that into a loud type error, never a coercion.
fun rdmaLongToParts(value: Any?): dynamic {
    if (value !is Long) return null
    return arrayOf(value.toInt(), (value shr 32).toInt())
}

fun rdmaLongFromParts(low: Int, high: Int): dynamic {
    val v: Long = (high.toLong() shl 32) or (low.toLong() and 0xFFFFFFFFL)
    return v.asDynamic()
}

// Kotlin/JS spells stdlib collection methods with compile-mangled suffixes (an
// `add`/`get`-style name plus a signature hash). The kernel-created collection
// proxies carry plain method names and must forward the mangled spellings too —
// this bridge (compiled by the same toolchain as the plugin) discovers the exact
// spellings from its own stdlib instances and hands them to the C++ boundary,
// which installs the plain and mangled-name aliases (docs/design/collections.md).
fun rdmaListMethodNames(): dynamic {
    val sample = arrayListOf<Any?>()
    val iteratorSample = sample.iterator()
    return js("(function(l,it){var out=[];var seen={};var push=function(s){for(var p=Object.getPrototypeOf(s);p!=null;p=Object.getPrototypeOf(p)){Object.getOwnPropertyNames(p).forEach(function(n){if(!seen[n]){seen[n]=1;out.push(n);}});}};push(l);push(it);return out;})(sample, iteratorSample)")
}

fun rdmaMapMethodNames(): dynamic {
    val sample = linkedMapOf<Any?, Any?>()
    return js("(function(s){var out=[];var seen={};for(var p=Object.getPrototypeOf(s);p!=null;p=Object.getPrototypeOf(p)){Object.getOwnPropertyNames(p).forEach(function(n){if(!seen[n]){seen[n]=1;out.push(n);}});}return out;})(sample)")
}

// Stdlib prototypes the runtime builds its shared proxy prototypes on
// (docs/design/runtime_rework.md §3.3): a kernel collection proxy inherits the
// Kotlin/JS `ArrayList`/`LinkedHashMap` prototype, so it is a real Kotlin collection.
// Samples are live instances of this bundle's stdlib (shared-runtime), read once.
fun rdmaCollectionPrototypes(): dynamic {
    val list = arrayListOf<Any?>()
    val map = linkedMapOf<Any?, Any?>(null to null)
    val protoOf: dynamic = js("Object.getPrototypeOf")
    val out: dynamic = js("({})")
    out.list = protoOf(list)
    out.iterator = protoOf(list.iterator())
    out.map = protoOf(map)
    out.keys = protoOf(map.keys)
    out.values = protoOf(map.values)
    out.entries = protoOf(map.entries)
    out.entry = protoOf(map.entries.first())
    return out
}

// Installs the collection classifiers on the RDMA bridge. Top-level `val`
// initializers run in the module init block (before `main`), but Kotlin/JS DCE
// removes an unreferenced private val; keep it public and reference it from
// `rdmaRegisterComponent` so the classifiers are always installed at bundle load.
val rdmaListKindInstalled = run {
    RDMA.listKind = { value: dynamic -> rdmaListKind(value) }
    RDMA.mapKind = { value: dynamic -> rdmaMapKind(value) }
    RDMA.mapToEntries = { value: dynamic -> rdmaMapToEntries(value) }
    RDMA.longToParts = { value: dynamic -> rdmaLongToParts(value) }
    RDMA.longFromParts = { low: Int, high: Int -> rdmaLongFromParts(low, high) }
    RDMA.listMethodNames = { -> rdmaListMethodNames() }
    RDMA.mapMethodNames = { -> rdmaMapMethodNames() }
    RDMA.collectionPrototypes = { -> rdmaCollectionPrototypes() }
    RDMA.installTracer = { on: Boolean -> rdmaInstallTracer(on) }
    if (RDMA.tracing == true) rdmaInstallTracer(true)
    Unit
}

// Recomposition tracer (docs/guide/threads_and_performance.md#recomposition-tracer): the
// Compose compiler emits `traceEventStart`/`traceEventEnd` into every composable, guarded by
// `isTraceInProgress()`, which is false while no tracer is set. The runtime installs this
// one (shared by all plugins: the Compose runtime is shared) only while tracing is on.
@OptIn(InternalComposeTracingApi::class)
private object RdmaCompositionTracer : CompositionTracer {
    override fun isTraceInProgress(): Boolean = true
    override fun traceEventStart(key: Int, dirty1: Int, dirty2: Int, info: String) =
        RDMA.traceStart(key, dirty1, dirty2, info)
    override fun traceEventEnd() = RDMA.traceEnd()
}

@OptIn(InternalComposeTracingApi::class)
fun rdmaInstallTracer(on: Boolean) {
    Composer.setTracer(if (on) RdmaCompositionTracer else null)
}

// State values cross through an erased channel that is typed by the descriptor the
// compiler bakes into the call site (docs/design/type_descriptors.md); the generic
// signature infers `T` from the argument so `var x by ...` keeps its static type.
fun <T> rdmaMutableStateOf(value: T, typeDesc: String): MutableState<T> =
    RDMA.mutableStateOf(value, typeDesc).unsafeCast<MutableState<T>>()

// A kernel derived state whose calculation is this lambda (docs/internals/compose_protocol.md
// #derived-states); the compiler bakes the result descriptor in as the first argument.
fun <T> rdmaDerivedStateOf(typeDesc: String, calculation: () -> T): State<T> =
    RDMA.derivedStateOf(calculation, typeDesc, "$pluginId").unsafeCast<State<T>>()

fun <T> rdmaMutableIntStateOf(value: T, typeDesc: String): MutableState<T> =
    RDMA.mutableStateOf(value, typeDesc).unsafeCast<MutableState<T>>()

// Snapshot collections: the kernel creates a `SnapshotStateList`/`SnapshotStateMap`
// from the given values and hands back a proxy over it, so mutations schedule a
// recomposition (docs/design/type_descriptors.md#state-semantics).
fun <T> rdmaMutableStateListOf(vararg elements: T, typeDesc: String): MutableList<T> {
    rdmaListKindInstalled
    return RDMA.mutableStateListOf(arrayListOf(*elements), typeDesc).unsafeCast<MutableList<T>>()
}

fun <K, V> rdmaMutableStateMapOf(vararg pairs: Pair<K, V>, typeDesc: String): MutableMap<K, V> {
    rdmaListKindInstalled
    return RDMA.mutableStateMapOf(linkedMapOf(*pairs), typeDesc).unsafeCast<MutableMap<K, V>>()
}

fun rdmaSideEffect(block: () -> Unit) {
    RDMA.sideEffect(RDMA.registerBlock(block, "$pluginId"))
}

// Guest-side stub for the `DisposableEffect` DSL. The effect body runs entirely
// in the plugin (JS); only the wrapped result object crosses back to the kernel,
// which calls its `dispose` property on `onForgotten`/`onAbandoned`. The result is
// a plain JS object literal (`{ dispose: fn }`) rather than a Kotlin class so the
// `dispose` name cannot be dead-code-eliminated or mangled: it is only ever called
// from C++, never from plugin Kotlin.
class RdmaDisposableEffectScope internal constructor() {
    fun onDispose(onDisposeEffect: () -> Unit): dynamic {
        val result = js("({})")
        result.dispose = onDisposeEffect
        return result
    }
}

private val RDMA_UNIT_KEY = "@rdma:unit"

@Composable
fun rdmaDisposableEffect(vararg keys: Any?, effect: RdmaDisposableEffectScope.() -> dynamic) {
    // Normalize `Unit` to a stable sentinel so `DisposableEffect(Unit)` is not
    // restarted on every recomposition (the kernel cannot marshal `Unit` itself).
    val marshalled = Array<Any?>(keys.size) { i -> if (keys[i] === Unit) RDMA_UNIT_KEY else keys[i] }
    RDMA.disposableEffect(marshalled, { effect(RdmaDisposableEffectScope()) })
}

// LaunchedEffect = DisposableEffect with a `suspend` body. Reuses the exact same
// DisposableEffect bridge: the effect body launches the block on the Hermes-thread
// `Dispatchers.Main` (deferred to the low-priority queue, so it runs after the
// current composition) and returns `{ dispose: { job.cancel() } }` so the kernel
// cancels it on key change / leaving composition.
@Composable
fun rdmaLaunchedEffect(vararg keys: Any?, block: suspend CoroutineScope.() -> Unit) {
    val marshalled = Array<Any?>(keys.size) { i -> if (keys[i] === Unit) RDMA_UNIT_KEY else keys[i] }
    RDMA.disposableEffect(marshalled, {
        val job = CoroutineScope(Dispatchers.Main).launch { block() }
        val result = js("({})")
        result.dispose = { job.cancel() }
        result
    })
}

// Plugin-local coroutine scope tied to composition lifetime. The scope is
// remembered (stable across recompositions) and cancelled when this call site
// leaves the composition. Uses `Dispatchers.Main.immediate` so `launch { }` runs
// inline on the (already Hermes) thread, matching `rememberCoroutineScope`'s
// current-thread semantics.
@Composable
fun rdmaRememberCoroutineScope(): CoroutineScope {
    val scope = remember { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }
    rdmaDisposableEffect(RDMA_UNIT_KEY) { onDispose { scope.cancel() } }
    return scope
}

// A component: a composable the host renders by name (`<pluginId>/<name>`) with typed
// arguments (`paramDescs`, baked by the JVM pass), any number of times.
fun rdmaRegisterComponent(name: String, paramDescs: String, content: Any) {
    rdmaListKindInstalled
    RDMA.setComposerEmpty(Composer.Companion.Empty)
    RDMA.registerComponent("$pluginId/" + name, paramDescs, content, "$pluginId")
}
"""

class RdmaPluginGradlePlugin : KotlinCompilerPluginSupportPlugin {

    override fun apply(target: Project) {
        // Static guest-side bridge (external RDMA object + generic protocol helpers).
        // The typed kernel stubs are generated by the compiler plugin into
        // `RdmaKernelStubs_<index>.kt`.
        val dir = File(target.buildDir, "generated/rdma")
        dir.mkdirs()
        File(dir, "RdmaRuntimeBridge.kt").writeText(runtimeBridgeSource(target.pluginPackage(), target.pluginId()))

        // A plugin runs on the shared runtime's libraries, so it must name their members the way
        // the shared runtime does. Dead-code elimination changes some member names (an overload
        // kept alone gets another name: `StringBuilder.append(Char)`), and the shared runtime is
        // built without it, so plugins are linked without it too. Only the plugin's own module
        // is shipped; its size does not depend on this.
        target.tasks.withType(KotlinCompilationTask::class.java).configureEach { task ->
            if (task.name.contains("KotlinJs")) task.compilerOptions.freeCompilerArgs.add("-Xir-dce=false")
        }
    }

    override fun isApplicable(kotlinCompilation: KotlinCompilation<*>): Boolean =
        kotlinCompilation.platformType == KotlinPlatformType.jvm ||
            kotlinCompilation.platformType == KotlinPlatformType.androidJvm

    override fun getCompilerPluginId(): String = "rdma-plugin-compiler-plugin"

    override fun getPluginArtifact(): SubpluginArtifact =
        SubpluginArtifact("io.github.dendygrobovshik.kardman", "rdma-plugin-compiler-plugin", "1.0")

    override fun applyToCompilation(kotlinCompilation: KotlinCompilation<*>): Provider<List<SubpluginOption>> {
        val project = kotlinCompilation.project
        return project.provider {
            val outputDir = "${project.buildDir}/generated/rdma"
            val pluginPackage = project.pluginPackage()

            val kernelContainer = project.rdmaConfig().kernel.project.ifEmpty { DEFAULT_KERNEL_PROJECT }
            val kernelRootPackage = project.rdmaConfig().kernel.rootPackage.ifEmpty { DEFAULT_KERNEL_ROOT_PACKAGE }

            // Any kernel module on this compilation's classpath is accessible, including
            // transitive project dependencies. Ownership does not restrict visibility.
            val internals = project.rdmaConfig().kernel.internals
            val kernelDependencies = project.configurations
                .getByName(kotlinCompilation.compileDependencyConfigurationName)
                .incoming.resolutionResult.allComponents
                .mapNotNull { it.id as? ProjectComponentIdentifier }
                .map { it.projectPath }
                .filter { it == kernelContainer || it.startsWith("$kernelContainer:") }
                .sorted()
            val visiblePaths = (internals + kernelDependencies).distinct()
                .filter { project.rootProject.findProject(it) != null }
            val manifestPaths = visiblePaths.mapNotNull { kernelPath ->
                project.rootProject.findProject(kernelPath)?.let { kp ->
                    File(kp.buildDir, "generated/rdma/rdma_api.json").absolutePath
                }
            }

            val registerComponentFqn = internals.firstOrNull()?.let { internalPath ->
                "${kernelPackageOf(project.rootProject, kernelContainer, internalPath, kernelRootPackage)}.registerComponent"
            }

            val moduleDeps = visiblePaths.map { kernelModuleIdOf(kernelContainer, it) }
            val pluginId = project.pluginId()
            val pluginVersion = (project.findProperty("rdmaPluginVersion")?.toString()
                ?: project.rootProject.findProperty("rdmaPluginVersion")?.toString()
                ?: "1").toIntOrNull() ?: 1
            val builtAgainstKernel = project.builtAgainstVersion()
            val builtAgainstToolchain = project.findProperty("rdmaBuiltAgainstToolchain")?.toString()
                ?: project.rootProject.findProperty("rdmaBuiltAgainstToolchain")?.toString()
                ?: ""
            // The floor map JSON may contain commas, which would break the comma-separated
            // `plugin:<id>:<option>=<value>` CLI option format; URL-encode it (the compiler
            // plugin URL-decodes it back before parsing the JSON).
            val floorMapJson = URLEncoder.encode(
                JsonOutput.toJson(project.floorMap(kernelContainer, visiblePaths)),
                "UTF-8",
            )

            listOf(
                SubpluginOption("rdmaManifest", manifestPaths.joinToString(File.pathSeparator)),
                SubpluginOption("pluginPackage", pluginPackage),
                SubpluginOption("registerComponentFqn", registerComponentFqn ?: ""),
                SubpluginOption("kernelRootPackage", kernelRootPackage),
                SubpluginOption("rdmaOutputDir", outputDir),
                SubpluginOption("pluginId", pluginId),
                SubpluginOption("pluginVersion", pluginVersion.toString()),
                SubpluginOption("builtAgainstKernel", builtAgainstKernel.toString()),
                SubpluginOption("builtAgainstToolchain", builtAgainstToolchain),
                SubpluginOption("rdmaModuleDeps", moduleDeps.joinToString(File.pathSeparator)),
                SubpluginOption("rdmaFloorMap", floorMapJson),
                SubpluginOption("minHost", project.declaredMinHost().toString()),
            )
        }
    }
}
