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
package io.github.dendygrobovshik.kardman.tests

import io.github.dendygrobovshik.kardman.plugin.RdmaPolyfillPreprocessor
import io.github.dendygrobovshik.kardman.types.*
import kotlinx.serialization.json.Json
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.js.K2JSCompiler
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import kotlin.test.assertEquals

/** Exercise the release source-preparation path, rather than compiling raw snapshots. */
internal fun compilePolyfill(input: File): File {
    val dir = (if (File(input, "polyfill-api.json").isFile) input
        else input.walkTopDown().single { it.name == "polyfill-api.json" }.parentFile).canonicalFile
    val plugin = File(RdmaPolyfillPreprocessor::class.java.protectionDomain.codeSource.location.toURI()).path
    RdmaPolyfillPreprocessor.main(arrayOf(dir.path, System.getProperty("rdma.test.jsLibraries"), plugin))
    val libraries = Json.decodeFromString<List<String>>(File(System.getProperty("rdma.test.jsLibraries")).readText()).joinToString(File.pathSeparator)
    val sources = File(dir, "prepared").listFiles()!!.filter { it.extension == "kt" }.map { it.path }
    fun stage(vararg args: String) {
        val output = ByteArrayOutputStream()
        val include = args.firstOrNull { it.startsWith("-Xinclude=") }?.substringAfter('=')
        val deps = libraries + if (include == null) "" else File.pathSeparator + include
        val status = PrintStream(output).use { K2JSCompiler().exec(it, "-libraries", deps,
            "-ir-output-name", "bundle", "-Xplugin=${System.getProperty("rdma.test.composeCompiler")}", *args) }
        assertEquals(ExitCode.OK, status, output.toString())
    }
    stage("-Xir-produce-klib-file", "-ir-output-dir", File(dir, "klib").path, *sources.toTypedArray())
    stage("-Xir-produce-js", "-ir-output-dir", File(dir, "js").path,
        "-Xinclude=${File(dir, "klib/bundle.klib")}", "-main", "call", "-Xir-dce")
    return File(dir, "js/bundle.js")
}

/** Small typed API for source-materialization fixtures; real release tests use the indexer. */
internal fun intPolyfillCallable(fqn: String, parameters: List<RdmaParameterSignature> = emptyList()): RdmaPolyfillCallable =
    RdmaPolyfillCallable(fqn, parameters, "kotlin.Int", api = RdmaFunctionInfo(
        fqn.substringAfterLast('.'), fqn, "", false,
        parameters.map { RdmaParameterInfo(it.name, RdmaTypeRef(RdmaType.Primitive(it.type)),
            hasDefault = it.hasDefault, defaultValue = it.defaultValue) },
        RdmaTypeRef(RdmaType.Primitive("kotlin.Int")),
    ))
