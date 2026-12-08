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

import java.io.File
import org.jetbrains.kotlin.cli.js.K2JSCompiler
import org.jetbrains.kotlin.cli.common.ExitCode
import kotlinx.serialization.json.Json

/** Prepares every F/R with the shared guest FIR checks/rewrites before Compose lowering. */
object RdmaPolyfillPreprocessor {
    @JvmStatic fun main(args: Array<String>) {
        val dir = File(args[0]).canonicalFile
        val libraries = Json.decodeFromString<List<String>>(File(args[1]).readText()).joinToString(File.pathSeparator)
        val plugin = File(args[2]).canonicalPath
        // A retry must not compile a removed declaration or installer from an earlier run.
        fun fresh(name: String) = File(dir, name).apply {
            check(!exists() || deleteRecursively()) { "Cannot clear polyfill output: $path" }
            check(mkdirs()) { "Cannot create polyfill output: $path" }
        }
        val prepared = fresh("prepared")
        val analysis = fresh("compose-analysis")
        val sources = dir.listFiles().orEmpty().filter { it.extension == "kt" }.sortedBy { it.name }
        val options = listOf("-Xir-produce-klib-file", "-ir-output-dir", analysis.path,
            "-ir-output-name", "polyfill-analysis", "-libraries", libraries, "-Xplugin=$plugin",
            "-P", "plugin:rdma-plugin-compiler-plugin:polyfill=true",
            "-P", "plugin:rdma-plugin-compiler-plugin:rdmaOutputDir=${prepared.path}",
            "-P", "plugin:rdma-plugin-compiler-plugin:pluginPackage=io.github.kardman.polyfill.bridge",
            "-P", "plugin:rdma-plugin-compiler-plugin:rdmaManifest=${File(dir, "polyfill-api.json").path}")
        val status = K2JSCompiler().exec(System.err, *(options + sources.map { it.path }).toTypedArray())
        check(status == ExitCode.OK) { "Polyfill source preparation failed: $status" }
        sources.filter { RdmaPluginTransformState.isGeneratedSource(it.path) }.forEach { it.copyTo(File(prepared, it.name), overwrite = true) }
    }
}
