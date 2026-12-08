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

import io.github.dendygrobovshik.kardman.kernel.*
import io.github.dendygrobovshik.kardman.types.*
import kotlinx.serialization.json.*
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.jetbrains.kotlin.cli.js.K2JSCompiler
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import kotlin.test.*

class RdmaSuspendReplacementTest {
    @get:Rule val tmp = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true }

    private fun analyze(text: String, module: String = "shop"): Pair<RdmaAnalysis, File> {
        val root = tmp.newFolder()
        val annotation = File(root, "RDMA.kt").apply { writeText("package io.github.dendygrobovshik.kardman; internal annotation class RDMA") }
        val source = File(root, "Api.kt").apply { writeText("package shop\nimport io.github.dendygrobovshik.kardman.RDMA\n$text") }
        val manifest = File(root, "manifest/kernel_manifest_android.json")
        val output = ByteArrayOutputStream()
        val code = PrintStream(output).use { K2JVMCompiler().exec(it,
            "-no-stdlib", "-no-reflect", "-classpath", location(Unit::class.java),
            "-Xplugin=${location(RdmaReleaseCli::class.java)}", "-P", "plugin:rdma-kernel-compiler-plugin:moduleId=$module",
            "-P", "plugin:rdma-kernel-compiler-plugin:jsonOutputDir=${manifest.parent}",
            "-d", File(root, "classes").path, annotation.path, source.path) }
        assertEquals(ExitCode.OK, code, output.toString())
        return json.decodeFromString<RdmaAnalysis>(manifest.readText()) to manifest
    }

    private fun cli(expected: Int, vararg args: String): String {
        val libraries = listOf(RdmaReleaseCli::class.java, RdmaAnalysis::class.java, Json::class.java,
            kotlinx.serialization.KSerializer::class.java, Unit::class.java)
        val process = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path,
            "-cp", libraries.map(::location).distinct().joinToString(File.pathSeparator),
            RdmaReleaseCli::class.java.name, *args).directory(tmp.root).redirectErrorStream(true).start()
        val message = process.inputStream.bufferedReader().use { it.readText() }
        assertEquals(expected, process.waitFor(), message)
        return message
    }

    @Test
    fun `dynamic suspend replacement and reverse polyfill retain the async ABI`() {
        val versions = tmp.newFolder("versions")
        val (old, oldManifest) = analyze("@RDMA suspend fun price(n: Int = 3): Int = n + 1")
        assertTrue(old.bridgeFunctions.single().suspend)
        assertNull(old.declarations.single { it.fqn == "shop.price" }.hotfixBlocker)
        val first = tmp.newFolder("first")
        cli(0, "static-release", oldManifest.path, versions.path, first.path)
        cli(0, "commit-release", first.path, versions.path)
        val historyFile = File(versions, "changelog.json")
        val historyText = historyFile.readText()
        val history = json.decodeFromString<Changelog>(historyText)
        assertTrue(history.entries.single().nativeSuspendBridge)
        assertTrue(history.entries.single().changes.single { it.fqn == "shop.price" }.nativeSuspendSlot)
        val (_, nextManifest) = analyze("@RDMA suspend fun price(n: Int = 3): Int = n + 2")
        val next = tmp.newFolder("next")
        cli(0, "dynamic-release", nextManifest.path, versions.path, next.path)
        val code = next.walkTopDown().filter { it.extension == "kt" }.joinToString("\n") { it.readText() }
        assertContains(code, "rdmaZasync_price")
        assertContains(code, "launchCall")
        assertContains(code, "installSlot(\"shop.price\"")
        compileJs(next.walkTopDown().filter { it.extension == "kt" }.map { it.readText() }.toList())
        assertEquals(historyText, historyFile.readText())

        // A newer compiler cannot supply a native slot absent from an older host.
        historyFile.writeText(json.encodeToString(Changelog.serializer(), history.copy(entries = history.entries.map { entry ->
            entry.copy(changes = entry.changes.map { it.copy(nativeSuspendSlot = false) })
        })))
        assertContains(cli(1, "dynamic-release", nextManifest.path, versions.path, tmp.newFolder().path), "native suspend bridge is absent")
        historyFile.writeText(historyText)
        historyFile.writeText(json.encodeToString(Changelog.serializer(), history.copy(entries = history.entries.map { it.copy(nativeSuspendBridge = false) })))
        assertContains(cli(1, "dynamic-release", nextManifest.path, versions.path, tmp.newFolder().path), "native suspend bridge is absent")
        historyFile.writeText(historyText)
        val (_, additive) = analyze("@RDMA suspend fun price(n: Int = 3, extra: Int = n * 2): Int = n + extra")
        val appended = tmp.newFolder()
        cli(0, "dynamic-release", additive.path, versions.path, appended.path)
        compileJs(appended.walkTopDown().filter { it.extension == "kt" }.map { it.readText() }.toList())
        val (_, incompatible) = analyze("@RDMA fun price(n: Int = 3): Int = n + 2")
        assertContains(cli(1, "dynamic-release", incompatible.path, versions.path, tmp.newFolder().path), "suspend modifier changed")

        val (_, removed) = analyze("internal fun helper(): Int = 0")
        val reverse = tmp.newFolder("reverse")
        cli(0, "static-release", removed.path, versions.path, reverse.path)
        val restored = reverse.walkTopDown().filter { it.extension == "kt" }.map { it.readText() }.toList()
        assertTrue(restored.joinToString().contains("rdmaZasync_price"))
        compileJs(restored)
    }

    @Test
    fun `static SDK upgrade distinguishes hosts with identical source and different suspend bridges`() {
        val versions = tmp.newFolder()
        val (_, original) = analyze("@RDMA suspend fun price(n: Int): Int = n + 1")
        val first = tmp.newFolder()
        cli(0, "static-release", original.path, versions.path, first.path)
        cli(0, "commit-release", first.path, versions.path)
        val historyFile = File(versions, "changelog.json")
        val history = json.decodeFromString<Changelog>(historyFile.readText())
        historyFile.writeText(json.encodeToString(Changelog.serializer(), history.copy(entries = history.entries.map { entry ->
            entry.copy(nativeSuspendBridge = false, changes = entry.changes.map { it.copy(nativeSuspendSlot = false) })
        })))
        val upgrade = tmp.newFolder()
        cli(0, "static-release", original.path, versions.path, upgrade.path)
        cli(0, "commit-release", upgrade.path, versions.path)
        val (_, changed) = analyze("@RDMA suspend fun price(n: Int): Int = n + 2")
        val next = tmp.newFolder()
        val output = cli(0, "static-release", changed.path, versions.path, next.path)
        assertContains(output, "NOT DELIVERED to hosts 1")
        val plan = json.parseToJsonElement(File(next, "plan.json").readText()).jsonObject
        val hosts = plan.getValue("f").jsonArray.single().jsonObject.getValue("hosts").jsonArray
        assertEquals(listOf(2), hosts.map { it.jsonPrimitive.int })
    }

    @Test
    fun `class with suspend members remains a whole class replacement`() {
        val versions = tmp.newFolder()
        val (_, before) = analyze("@RDMA class Counter(val initial: Int) { private var value = initial; suspend fun next(): Int = ++value }")
        val first = tmp.newFolder()
        cli(0, "static-release", before.path, versions.path, first.path)
        cli(0, "commit-release", first.path, versions.path)
        val (_, after) = analyze("@RDMA class Counter(val initial: Int) { private var value = initial; suspend fun next(): Int { value += 2; return value }; val state: Int get() = value }")
        val next = tmp.newFolder()
        cli(0, "dynamic-release", after.path, versions.path, next.path)
        val sources = next.walkTopDown().filter { it.extension == "kt" }.map { it.readText() }.toList()
        assertContains(sources.joinToString(), "shop.Counter#new")
        assertContains(sources.joinToString(), "rdmaZasyncMethod_CounterZsnext")
        compileJs(sources)
    }

    @Test
    fun `JS wrappers suspend cancel and follow a replaced suspend dependency`() {
        val (caller) = analyze("import shop.dependency\n@RDMA suspend fun price(n: Int): Int = dependency(n) + 1\n@RDMA suspend fun dependency(n: Int): Int = n * 2", "caller")
        val first = RdmaPolyfillMaterializer.materialize(caller, PolyfillResult(setOf("shop.price"), setOf("shop.price")))
        val (dependency) = analyze("@RDMA suspend fun dependency(n: Int): Int = n * 3", "dependency")
        val second = RdmaPolyfillMaterializer.materialize(dependency, PolyfillResult(setOf("shop.dependency"), setOf("shop.dependency")))
        val one = compileJs(first.map { it.content })
        val two = compileJs(second.map { it.content })
        val driver = tmp.newFile("verify.js").apply { writeText("""
            const vm=require('node:vm'),fs=require('node:fs'),assert=require('node:assert/strict');
            let id=0; const pending=new Map(), slots=new Map();
            const host={registerContinuation(ok,fail){pending.set(++id,{ok,fail});return id;},
              completeSuspend(id,value,error){const c=pending.get(id);if(!c)return;pending.delete(id);error?c.fail(error):c.ok(value);},
              cancelContinuation(id){pending.delete(id);host.cancelJsSuspend?.(id);},
              installSlot(name,fn){slots.set(name,fn);}};
            const api={rdmaZasync_dependency(id,n){setTimeout(()=>host.completeSuspend(id,n*2,null),0);}};
            const ctx=vm.createContext({RDMA:host,RDMA_shop:api,setTimeout,clearTimeout,console});
            function load(path){vm.runInContext(fs.readFileSync(path,'utf8'),ctx);}
            function call(fn,n){return new Promise((ok,fail)=>fn(host.registerContinuation(ok,fail),n));}
            (async()=>{
              load(process.argv[2]); const retained=api.rdmaZasync_price;
              assert.equal(await call(retained,10),21);
              assert.equal(slots.get('shop.price'),retained);
              load(process.argv[3]);
              assert.equal(await call(retained,10),31);
              for(let i=0;i<100;i++){const key=host.registerContinuation(()=>{throw Error('cancelled result');},()=>{throw Error('cancelled error');});retained(key,1);host.cancelContinuation(key);}
              await new Promise(r=>setTimeout(r,50));
              assert.equal(pending.size,0); assert.equal(Object.keys(host.jsSuspendJobs).length,0);
            })().catch(e=>{console.error(e);process.exitCode=1;});
        """.trimIndent()) }
        val process = ProcessBuilder("node", driver.path, one.path, two.path).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        assertEquals(0, process.waitFor(), output)
    }

    private fun compileJs(sources: List<String>): File {
        val root = tmp.newFolder().canonicalFile
        val paths = sources.mapIndexed { i, text -> File(root, "Source$i.kt").apply { writeText(text) }.path }
        val libraries = json.decodeFromString<List<String>>(File(System.getProperty("rdma.test.jsLibraries")).readText()).joinToString(File.pathSeparator)
        fun stage(vararg args: String) {
            val bytes = ByteArrayOutputStream()
            val include = args.firstOrNull { it.startsWith("-Xinclude=") }?.substringAfter("=")
            val dependencies = libraries + if (include == null) "" else File.pathSeparator + include
            val exit = PrintStream(bytes).use { K2JSCompiler().exec(it, "-libraries", dependencies, "-ir-output-name", "bundle", *args) }
            assertEquals(ExitCode.OK, exit, bytes.toString())
        }
        stage("-Xir-produce-klib-file", "-ir-output-dir", File(root, "klib").path, *paths.toTypedArray())
        stage("-Xir-produce-js", "-ir-output-dir", File(root, "js").path, "-Xinclude=${File(root, "klib/bundle.klib")}", "-main", "call", "-Xir-dce")
        return File(root, "js/bundle.js")
    }

    private fun location(type: Class<*>) = File(type.protectionDomain.codeSource.location.toURI()).path
}
