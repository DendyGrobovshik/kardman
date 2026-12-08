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

import io.github.dendygrobovshik.kardman.types.RdmaManifest
import io.github.dendygrobovshik.kardman.types.codegen.RdmaKernelStubGenerator
import io.github.dendygrobovshik.kardman.types.codegen.RdmaRuntimeBridgeSource
import kotlinx.serialization.json.Json
import io.github.dendygrobovshik.kardman.types.RdmaAnalysis
import io.github.dendygrobovshik.kardman.types.RdmaBridgeNames
import io.github.dendygrobovshik.kardman.types.RdmaClassAbi
import io.github.dendygrobovshik.kardman.types.RdmaClassPolyfill
import io.github.dendygrobovshik.kardman.types.RdmaDeclaration
import io.github.dendygrobovshik.kardman.types.RdmaPolyfill
import io.github.dendygrobovshik.kardman.types.RdmaPolyfillCallable
import io.github.dendygrobovshik.kardman.types.RdmaSourceRange
import io.github.dendygrobovshik.kardman.types.RdmaSymbolKind
import io.github.dendygrobovshik.kardman.types.RdmaSymbolSources
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/** One synthetic source file of the polyfill module. */
data class PolyfillSourceFile(
    val name: String,
    val content: String,
)

/** Creates one Kotlin/JS program for an F or R bundle. Each source keeps its Kotlin package. */
object RdmaPolyfillMaterializer {
    private data class Export(val target: String, val classShape: RdmaClassPolyfill? = null, val slot: Boolean = false)
    private data class Source(
        val file: String,
        val header: String,
        val body: String,
        val fqn: String,
        val export: Export? = null,
    )

    fun materialize(analysis: RdmaAnalysis, result: PolyfillResult): List<PolyfillSourceFile> {
        if (result.isEmpty) return emptyList()
        val manual = analysis.polyfills.associateBy { it.target }.filterKeys { it in result.entries }
        val sources = mutableListOf<Source>()
        for (decl in analysis.declarations) {
            if (decl.fqn !in result.nodes || decl.fqn in manual) continue
            // A class's source already includes its members.
            if (decl.kind == RdmaSymbolKind.CLASS_METHOD || decl.kind == RdmaSymbolKind.CLASS_PROPERTY) continue
            val export = when {
                decl.fqn !in result.entries -> null
                decl.kind == RdmaSymbolKind.TOP_LEVEL_FUNCTION -> Export(decl.fqn, slot = true)
                decl.kind == RdmaSymbolKind.CLASS -> Export(decl.fqn, requireNotNull(decl.classPolyfill) {
                    "Missing class ABI for F polyfill ${decl.fqn}"
                })
                else -> null
            }
            val range = requireNotNull(decl.sourceRange) { "Missing source for polyfill declaration ${decl.fqn}" }
            sources += readSource(range, decl.fqn, export) { injectDefaultPrologue(restoreSuspend(it, decl), decl) }
        }
        for ((target, polyfill) in manual) sources += readManual(polyfill, Export(target, slot = true))
        return render(sources, analysis.bridgeFunctions, analysis.moduleId, analysis.bridgeApi)
    }

    fun resetForward(module: String): List<PolyfillSourceFile> = listOf(forwardMain(module, "native", emptyList(), emptyList()))

    internal fun materializeReverse(
        plan: RdmaReversePolyfills.Plan, snapshot: RdmaSymbolSources, current: RdmaAnalysis,
    ): List<PolyfillSourceFile> = render(plan.sources.map { saved ->
        val declaration = saved.declaration
        val header = extractHeader(saved.text).ifBlank { packageLine(packageOf(declaration.fqn)) }
        val body = saved.text.lines().filterNot(::isHeaderLine).joinToString("\n")
        val shape = if (saved.export != null && declaration.kind == RdmaSymbolKind.CLASS) declaration.classPolyfill else null
        Source(saved.file, header, injectDefaultPrologue(restoreSuspend(stripAnnotations(body), declaration), declaration), declaration.fqn,
            saved.export?.let { Export(it, shape) })
    }, snapshot.bridgeFunctions + current.bridgeFunctions, api = mergeApi(snapshot.analysis?.bridgeApi, current.bridgeApi))

    /** Restores removed functions and classes together so that the entire R bundle runs one main. */
    fun materializeRemoved(
        analysis: RdmaAnalysis,
        removedFunctions: List<String>,
        snapshot: RdmaSymbolSources,
        removedClasses: List<String> = emptyList(),
    ): List<PolyfillSourceFile> {
        val manual = analysis.polyfills.associateBy { it.target }
        val sources = mutableListOf<Source>()
        for (target in (removedFunctions + removedClasses).distinct().sorted()) {
            val shape = if (target in removedClasses) requireNotNull(snapshot.classPolyfills[target]) {
                "Missing class ABI for R polyfill $target"
            } else null
            val export = Export(target, shape)
            val override = manual[target]?.takeIf { shape == null }
            if (override != null) {
                sources += readManual(override, export)
                continue
            }
            val snippet = requireNotNull(snapshot.sources[target]) { "Cannot restore $target: missing source snapshot and no manual polyfill" }
            // Snapshots contain the original imports (aliases included). Old stand fixtures may
            // contain only a declaration; its package is still known from the changelog.
            val header = extractHeader(snippet).ifBlank { packageLine(packageOf(target)) }
            val body = snippet.lines().filterNot(::isHeaderLine).joinToString("\n")
            val declaration = snapshot.analysis?.declarations?.find { it.fqn == target }
            sources += Source(target, header, if (declaration == null) stripAnnotations(body) else injectDefaultPrologue(restoreSuspend(stripAnnotations(body), declaration), declaration), target, export)
        }
        return render(sources, snapshot.bridgeFunctions + analysis.bridgeFunctions, api = mergeApi(snapshot.analysis?.bridgeApi, analysis.bridgeApi))
    }

    fun materializeRemovedClasses(
        analysis: RdmaAnalysis,
        removedClasses: List<String>,
        snapshot: RdmaSymbolSources,
    ): List<PolyfillSourceFile> = materializeRemoved(analysis, emptyList(), snapshot, removedClasses)

    private fun readManual(polyfill: RdmaPolyfill, export: Export): Source {
        val range = requireNotNull(polyfill.sourceRange) { "Missing source for manual polyfill ${polyfill.fqn}" }
        return readSource(range, polyfill.fqn, export) { body -> polyfill.implementation?.let { restoreSuspend(body, it) } ?: body }
    }

    private fun readSource(range: RdmaSourceRange, fqn: String, export: Export?, prepare: (String) -> String): Source {
        val text = File(range.file).readText()
        val body = prepare(stripAnnotations(text.substring(range.start, range.end)))
        return Source(range.file, extractHeader(text), body, fqn, export)
    }

    private fun callableByNameForCompose(functions: List<RdmaPolyfillCallable>, target: String?): Boolean =
        target != null && functions.any { it.fqn == target && it.api?.composable == true }

    private fun render(sources: List<Source>, functions: List<RdmaPolyfillCallable>, forwardModule: String? = null, api: RdmaManifest? = null): List<PolyfillSourceFile> {
        if (sources.isEmpty()) return emptyList()
        val files = mutableListOf<PolyfillSourceFile>()
        val composable = sources.any { callableByNameForCompose(functions, it.export?.target) || Regex("@(?:androidx\\.compose\\.runtime\\.)?Composable\\b").containsMatchIn(it.body) }
        val installers = mutableListOf<String>()
        val occupied = (sources.map { it.fqn } + functions.map { it.fqn }).toMutableSet()
        val callableNames = functions.map { it.fqn }.toSet()
        val callableByName = functions.associateBy { it.fqn }
        val hasSuspend = functions.any { it.suspend } || sources.any { source -> source.export?.classShape?.api?.let { api -> (api.methods + api.internalMethods).any { it.isSuspend } } == true }
        if (hasSuspend) files += RdmaSuspendPolyfills.runtime()
        val references = mutableMapOf<String, String>()
        val wrapped = mutableSetOf<String>()
        for ((i, group) in sources.groupBy { it.file }.values.withIndex()) {
            val emittedBodies = group.joinToString("\n") { it.body }
            val header = if (!composable) group.first().header else group.first().header.lines().mapNotNull { line ->
                val imported = line.trim().takeIf { it.startsWith("import ") }?.removePrefix("import ")
                val fqn = imported?.substringBefore(" as ")
                val alias = imported?.substringAfter(" as ", imported.substringAfterLast('.'))?.trim('`')
                when {
                    line.trim() == "import androidx.compose.runtime.*" ->
                        io.github.dendygrobovshik.kardman.types.codegen.ComposeAllowlist.starImports("androidx.compose.runtime").joinToString("\n") { "import $it" }
                    // A mixed kernel file can also contain native-only widgets. An unused
                    // import from that part must not add a guest dependency. Keep referenced
                    // imports so genuinely unsupported code still gets the allowlist error.
                    fqn?.startsWith("androidx.compose.") == true && !fqn.endsWith(".*") &&
                        !io.github.dendygrobovshik.kardman.types.codegen.ComposeAllowlist.isAllowed(fqn) &&
                        !Regex("\\b${Regex.escape(requireNotNull(alias))}\\b").containsMatchIn(emittedBodies) -> null
                    else -> line
                }
            }.joinToString("\n")
            val exports = group.filter { it.export != null }
            val pkg = packageOf(group.first().fqn)
            val prefix = if (pkg.isEmpty()) "" else "$pkg."
            val content = buildString {
                if (header.isNotBlank()) appendLine(header).appendLine()
                for ((j, source) in group.withIndex()) {
                    val name = source.fqn.substringAfterLast('.')
                    references[source.fqn] = "::`$name`"
                    if (source.export?.target == source.fqn && source.fqn in callableNames) {
                        // Keep co-emitted entries behind their package stubs too. A caller
                        // retained from this bundle must see the next replacement of its callee.
                        var holder = "__kardmanBody${i}_$j"
                        while (!occupied.add(prefix + holder)) holder += "_"
                        val ref = if (name == "reference") "functionReference" else "reference"
                        appendLine("private object $holder {")
                        appendLine(source.body.trim())
                        val widget = callableByName[source.fqn]?.api?.takeIf { it.composable }
                        appendLine(if (widget == null) "    fun $ref() = ::`$name`" else "    fun $ref()" + RdmaComposablePolyfills.reference(widget, "`$name`"))
                        appendLine("}").appendLine()
                        references[source.fqn] = "$holder.$ref()"
                        wrapped += source.fqn
                    } else {
                        appendLine(source.body.trim()).appendLine()
                    }
                }
                if (exports.isNotEmpty()) {
                    // Registration sits beside the implementation, so a private manual polyfill
                    // and homonyms in two different packages are both valid.
                    var install = "__kardmanInstallPolyfill$i"
                    while (!occupied.add(prefix + install)) install += "_"
                    installers += if (pkg.isEmpty()) install else "${kotlinPackage(pkg)}.$install"
                    appendLine("internal fun $install() {")
                    appendLine("    val global = js(\"globalThis\")")
                    for (source in exports) {
                        val export = requireNotNull(source.export)
                        val obj = RdmaBridgeNames.packageObject(packageOf(export.target))
                        val name = export.target.substringAfterLast('.')
                        appendLine("    if (global.$obj == null) global.$obj = js(\"Object.create(null)\")")
                        if (export.classShape != null) {
                            append(RdmaClassPolyfills.registration(export.classShape, name, obj))
                            continue
                        }
                        val ref = references.getValue(source.fqn)
                        val callable = callableByName[export.target]
                        if (callable?.api?.composable == true) {
                            append(RdmaComposablePolyfills.registration(requireNotNull(callable.api), ref, export.slot))
                            continue
                        }
                        if (callable?.suspend == true) {
                            append(RdmaSuspendPolyfills.registration(export.target, ref, callable.parameters.size, export.slot))
                            continue
                        }
                        val member = "global.$obj[\"${RdmaBridgeNames.function(name)}\"]"
                        appendLine("    $member = $ref")
                        if (export.slot) {
                            appendLine("    if (js(\"RDMA\").installSlot != null) js(\"RDMA\").installSlot(${kotlinString(export.target)}, $member)")
                        }
                    }
                    appendLine("}")
                }
            }
            files += PolyfillSourceFile("Polyfill$i.kt", content)
        }
        // The original Kotlin namespace resolves aliases, qualified calls, local shadowing and
        // callable references. A file-level JsQualifier on an external function would cache the
        // function at bundle load. These inline bodies instead read the current package member.
        val emitted = sources.map { it.fqn }.toSet()
        val externals = functions.associateBy { it.fqn }.values.filter { it.fqn !in emitted || it.fqn in wrapped }
        val groups = externals.groupBy { packageOf(it.fqn) }.toSortedMap()
        for ((index, group) in (if (composable) emptyMap() else groups).entries.withIndex()) {
            val (pkg, entries) = group
            val obj = RdmaBridgeNames.packageObject(pkg)
            val content = buildString {
                appendLine("@file:Suppress(\"NOTHING_TO_INLINE\", \"unused\")")
                appendLine(packageLine(pkg)).appendLine()
                for (fn in entries.sortedBy { it.fqn }) {
                    val name = fn.fqn.substringAfterLast('.')
                    val params = fn.parameters.joinToString(", ") {
                        "`${it.name}`: dynamic" + if (it.hasDefault) " = js(\"undefined\")" else ""
                    }
                    val args = fn.parameters.joinToString(", ") { "`${it.name}`" }
                    if (fn.suspend) {
                        appendLine("internal suspend inline fun `$name`($params): ${fn.resultType} =")
                        appendLine("    kotlinx.coroutines.suspendCancellableCoroutine { continuation ->")
                        appendLine("        val host = js(\"RDMA\")")
                        appendLine("        val id = host.registerContinuation({ value: dynamic -> continuation.resumeWith(Result.success(value)) }, { error: dynamic -> continuation.resumeWith(Result.failure(${io.github.dendygrobovshik.kardman.types.RdmaSuspendAbi.failure("error")})) })")
                        appendLine("        continuation.invokeOnCancellation { host.cancelContinuation(id) }")
                        appendLine("        if (continuation.isActive) try { js(\"$obj\")[\"${RdmaBridgeNames.async(name)}\"](id${if (args.isEmpty()) "" else ", $args"}) }")
                        appendLine("        catch (error: Throwable) { host.cancelContinuation(id); throw error }")
                        appendLine("    }")
                    } else {
                        appendLine("internal inline fun `$name`($params): ${fn.resultType} =")
                        appendLine("    js(\"$obj\")[\"${RdmaBridgeNames.function(name)}\"]($args)")
                    }
                }
            }
            files += PolyfillSourceFile("PolyfillStubs$index.kt", content)
        }
        if (composable) {
            val fullApi = requireNotNull(api) { "Rebuild the kernel manifest to materialize Compose polyfills" }
            val exposed = fullApi.copy(
                classes = fullApi.classes.filter { it.qualifiedName !in emitted },
                enums = fullApi.enums.filter { it.qualifiedName !in emitted },
                functions = functions.mapNotNull { it.api }.distinctBy { it.qualifiedName },
            )
            val pkg = "io.github.kardman.polyfill.bridge"
            RdmaKernelStubGenerator(listOf(exposed), "", pkg, "").generate().forEach { (name, content) -> files += PolyfillSourceFile(name, content) }
            files += PolyfillSourceFile("RdmaRuntimeBridge.kt", RdmaRuntimeBridgeSource.generate(pkg, ""))
            files += PolyfillSourceFile("polyfill-api.json", Json.encodeToString(RdmaManifest.serializer(), fullApi))
        }
        if (installers.isNotEmpty()) {
            files += if (forwardModule == null) {
                PolyfillSourceFile("PolyfillMain.kt", "fun main() {\n" + installers.joinToString("\n") { "    $it()" } + "\n}\n")
            } else {
                val members = sources.mapNotNull { it.export }.flatMap { export ->
                    val obj = RdmaBridgeNames.packageObject(packageOf(export.target))
                    val name = export.target.substringAfterLast('.')
                    val keys = when {
                        export.classShape?.enumApi != null -> listOf(RdmaBridgeNames.enumOrdinal(name), RdmaBridgeNames.enumValueOf(name))
                        export.classShape != null -> listOf(RdmaBridgeNames.factory(name)) +
                            export.classShape.api?.statics.orEmpty().map { RdmaBridgeNames.staticMember(name, it.name) } +
                            export.classShape.api?.let { api -> (api.methods + api.internalMethods).filter { it.isSuspend }.map { RdmaBridgeNames.asyncMethod(name, it.name) } }.orEmpty()
                        else -> listOf(when { callableByName[export.target]?.api?.composable == true -> RdmaBridgeNames.widget(name); callableByName[export.target]?.suspend == true -> RdmaBridgeNames.async(name); else -> RdmaBridgeNames.function(name) })
                    }
                    keys.map { key ->
                        val slot = if (export.classShape?.api?.nativeReplacement == true &&
                            key == RdmaBridgeNames.factory(name)) RdmaClassAbi.constructorSlot(export.target)
                        else export.target.takeIf { export.slot }
                        Triple(obj, key, slot)
                    }
                }
                val token = RdmaContentHasher.sha256(files.joinToString("\u0000") { it.content })
                forwardMain(forwardModule, token, members, installers)
            }
        }
        return files
    }

    /** Replacing a cumulative F also retires entries that returned to native since its predecessor.
     * Original property descriptors are saved before the first override; a later R may own the
     * same name, so only restore a JS member if it still points to this F. */
    private fun forwardMain(module: String, token: String, members: List<Triple<String, String, String?>>, installers: List<String>): PolyfillSourceFile {
        val entries = members.joinToString { (pkg, key, slot) ->
            "arrayOf<dynamic>(${kotlinString(pkg)}, ${kotlinString(key)}, ${slot?.let(::kotlinString) ?: "null"})"
        }
        return PolyfillSourceFile("PolyfillMain.kt", buildString {
            appendLine("fun main() {")
            appendLine("    val replace = js(\"\"\"" + replaceForwardJs + "\"\"\")")
            appendLine("    replace(${kotlinString(module)}, ${kotlinString(token)}, arrayOf<dynamic>($entries), {")
            for (install in installers) appendLine("        $install()")
            appendLine("    })")
            appendLine("}")
        })
    }

    private val replaceForwardJs = """
        (function(module, token, entries, install) {
            var registry = RDMA.forwardOverrides || (RDMA.forwardOverrides = Object.create(null));
            var old = registry[module];
            if (old && old.token === token) return;
            function capture(entry) {
                var obj = globalThis[entry[0]];
                return {entry: entry, descriptor: obj && Object.getOwnPropertyDescriptor(obj, entry[1])};
            }
            function restore(saved) {
                var entry = saved.entry, obj = globalThis[entry[0]];
                if (saved.descriptor) Object.defineProperty(obj, entry[1], saved.descriptor);
                else if (obj) delete obj[entry[1]];
            }
            function slot(entry, value) {
                if (entry[2] !== null && RDMA.installSlot) RDMA.installSlot(entry[2], value && value.__kardmanSlotImplementation || value);
            }
            var previous = old ? old.members.map(function(m) { return capture(m.entry); }) : [];
            if (old) old.members.forEach(function(m) {
                var obj = globalThis[m.entry[0]];
                if (obj && obj[m.entry[1]] === m.installed) restore(m);
                slot(m.entry, null);
            });
            var next = entries.map(capture);
            try {
                install();
                next.forEach(function(m) { m.installed = globalThis[m.entry[0]][m.entry[1]]; });
                registry[module] = {token: token, members: next};
            } catch (error) {
                next.forEach(function(m) { restore(m); slot(m.entry, null); });
                previous.forEach(restore);
                if (old) old.members.forEach(function(m) { slot(m.entry, m.installed); });
                throw error;
            }
        })
    """.trimIndent()

    private fun kotlinString(text: String): String = JsonPrimitive(text).toString().replace("$", "\\$")
    private fun packageOf(fqn: String): String = fqn.substringBeforeLast('.', "")
    private fun kotlinPackage(pkg: String): String = pkg.split('.').joinToString(".") { "`$it`" }
    private fun packageLine(pkg: String): String = if (pkg.isEmpty()) "" else "package ${kotlinPackage(pkg)}"

    private fun isHeaderLine(line: String): Boolean =
        line.trimStart().startsWith("package ") || line.trimStart().startsWith("import ")

    private fun extractHeader(text: String): String = text.lines()
        .filter(::isHeaderLine)
        .filterNot { it.trimEnd().endsWith(".RDMA") || it.trimEnd().endsWith(".Polyfill") || it.trimEnd().endsWith(".RuntimeLocal") }
        .joinToString("\n")

    // FIR source ranges may begin at `fun`, omitting its suspend modifier.
    private fun restoreSuspend(text: String, declaration: RdmaDeclaration): String {
        var result = text
        val prefix = result.take(Regex("\\bfun\\b").find(result)?.range?.first ?: result.length)
        if (declaration.suspend && !Regex("\\bsuspend\\b").containsMatchIn(prefix))
            result = result.replaceFirst(Regex("\\bfun\\b"), "suspend fun")
        if (declaration.composable && !Regex("@(?:androidx\\.compose\\.runtime\\.)?Composable\\b").containsMatchIn(prefix))
            result = "@androidx.compose.runtime.Composable\n" + result
        return result
    }

    private fun mergeApi(old: RdmaManifest?, current: RdmaManifest?): RdmaManifest? = when {
        old == null -> current
        current == null -> old
        else -> RdmaManifest((old.classes + current.classes).associateBy { it.qualifiedName }.values.toList(),
            (old.functions + current.functions).associateBy { it.qualifiedName }.values.toList(),
            (old.enums + current.enums).associateBy { it.qualifiedName }.values.toList())
    }

    private fun stripAnnotations(text: String): String =
        text.replace(Regex("@RDMA\\b\\s*"), "").replace(Regex("@RuntimeLocal\\b\\s*"), "").replace(Regex("@Polyfill\\s*\\([^)]*\\)\\s*"), "")

    /**
     * Injects a default-parameter prologue into a polyfilled top-level function. The plugin calls
     * `RDMA.<name>(...)` as a raw JS function, so Kotlin/JS's own default-argument machinery (which
     * only applies through the typed `$default` bridge) never runs. The prologue re-materializes
     * each omitted trailing defaulted parameter from the raw `arguments` array.
     *
     * `fun foo(a: Int, b: Int = 5): Int = a + b` becomes:
     * ```
     * fun foo(_p0: Int, _p1: Int = 5): Int {
     *     val a = _p0
     *     val b = if (js("arguments[1] === undefined")) (5) else _p1
     *     return a + b
     * }
     * ```
     *
     * Parameters are renamed `_p0.._pN` so the ordered `val <name>` declarations can re-materialize
     * the resolved values without redeclaring a parameter (which would be a compile error). The
     * ordered declarations also make cross-parameter defaults (`b = a * 2`) resolve correctly.
     */
    private fun injectDefaultPrologue(source: String, decl: RdmaDeclaration): String {
        if (decl.kind != RdmaSymbolKind.TOP_LEVEL_FUNCTION) return source
        val sig = decl.signature ?: return source
        val defaulted = sig.indices.filter { sig[it].hasDefault && sig[it].defaultValue != null }
        if (defaulted.isEmpty()) return source
        // Defensive: a default without its source text cannot be re-materialized.
        if (sig.any { it.hasDefault && it.defaultValue == null }) return source

        val funIdx = source.indexOf("fun ")
        if (funIdx < 0) return source
        val open = source.indexOf('(', funIdx)
        if (open < 0) return source
        val close = matchingParen(source, open) ?: return source

        val renamed = renameParamsAt(source, open, close, sig, decl.suspend || decl.composable) ?: return source
        val close2 = matchingParen(renamed, open) ?: return source
        val after = renamed.substring(close2 + 1)
        val eqRel = after.indexOf('=')
        val braceRel = after.indexOf('{')

        val prologue = sig.indices.joinToString("") { i ->
            val name = sig[i].name
            val d = sig[i].defaultValue
            if (sig[i].hasDefault && d != null) {
                val original = RdmaDefaultSupport.splitParams(source.substring(open + 1, close))[i]
                val equals = RdmaDefaultSupport.topLevelIndex(original, '=')
                val colon = RdmaDefaultSupport.topLevelIndex(original, ':')
                val type = if (colon >= 0 && equals > colon) original.substring(colon + 1, equals).trim() else null
                if (decl.composable && d.trimStart().startsWith("{") && type != null) {
                    "    val $name: $type\n    if (jsTypeOf(_p$i.asDynamic()) == \"undefined\") $name = ($d) else $name = _p$i\n"
                } else if (decl.suspend || decl.composable) "    val $name = if (jsTypeOf(_p$i.asDynamic()) == \"undefined\") (${d}) else _p$i\n"
                else "    val $name = if (js(\"arguments[$i] === undefined\")) (${d}) else _p$i\n"
            } else {
                "    val $name = _p$i\n"
            }
        }

        return if (braceRel >= 0 && (eqRel < 0 || braceRel < eqRel)) {
            // Block body: insert the prologue right after the opening brace.
            val braceAbs = close2 + 1 + braceRel
            renamed.substring(0, braceAbs + 1) + "\n" + prologue + renamed.substring(braceAbs + 1)
        } else if (eqRel >= 0) {
            // Expression body: rewrite to a block body with the prologue + `return expr`.
            val eqAbs = close2 + 1 + eqRel
            val head = renamed.substring(0, eqAbs).trimEnd()
            val expr = renamed.substring(eqAbs + 1).trim()
            "$head {\n$prologue    return $expr\n}"
        } else {
            renamed
        }
    }

    /** Renames each parameter in the `(…)` list `[open, close)` to `_p0.._pN`, or null on mismatch. */
    private fun renameParamsAt(source: String, open: Int, close: Int, sig: List<io.github.dendygrobovshik.kardman.types.RdmaParameterSignature>, suspend: Boolean): String? {
        val params = RdmaDefaultSupport.splitParams(source.substring(open + 1, close))
        if (params.size != sig.size) return null
        val renamed = params.mapIndexed { i, p ->
            val renamed = renameParam(p, "_p$i")
            if (suspend && sig[i].hasDefault) {
                val equals = RdmaDefaultSupport.topLevelIndex(renamed, '=')
                if (equals < 0) renamed else renamed.substring(0, equals) + "= js(\"undefined\")"
            } else renamed
        }.joinToString(", ")
        return source.substring(0, open + 1) + renamed + source.substring(close)
    }

    /** Replaces the name (everything before the top-level `:`) of a single parameter. */
    private fun renameParam(param: String, newName: String): String {
        val colon = topLevelColon(param)
        return if (colon < 0) param else newName + param.substring(colon)
    }

    private fun topLevelColon(s: String): Int = RdmaDefaultSupport.topLevelIndex(s, ':')

    private fun matchingParen(source: String, open: Int): Int? {
        var depth = 0
        var i = open
        while (i < source.length) {
            when (source[i]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
            i++
        }
        return null
    }

}
