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
import io.github.dendygrobovshik.kardman.plugin.RdmaPolyfillPreprocessor
import kotlinx.serialization.json.*
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import kotlin.test.*

class RdmaComposableReplacementTest {
    @get:Rule val tmp = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true }
    private val compose get() = System.getProperty("rdma.test.composeCompiler")

    private fun analyze(body: String, slotSource: String? = null): Pair<RdmaAnalysis, File> {
        val dir = tmp.newFolder().canonicalFile
        val annotation = File(dir, "RDMA.kt").apply { writeText("package io.github.dendygrobovshik.kardman; internal annotation class RDMA; internal annotation class RuntimeLocal") }
        val source = File(dir, "Api.kt").apply { writeText("package shop\nimport io.github.dendygrobovshik.kardman.RDMA\nimport androidx.compose.runtime.*\nimport androidx.compose.runtime.ReusableContent\n$body") }
        val slots = slotSource?.let { File(dir, "Slots.kt").apply { writeText(it) } }
        val manifest = File(dir, "manifest/kernel_manifest_android.json")
        val output = ByteArrayOutputStream()
        val status = PrintStream(output).use { K2JVMCompiler().exec(it,
            "-jvm-target", "11", "-no-stdlib", "-no-reflect", "-classpath", listOf(location(Unit::class.java), location(androidx.compose.runtime.Composable::class.java), location(kotlinx.coroutines.CoroutineScope::class.java)).joinToString(File.pathSeparator),
            "-Xplugin=$compose,${location(RdmaReleaseCli::class.java)}",
            "-P", "plugin:rdma-kernel-compiler-plugin:moduleId=shop",
            "-P", "plugin:rdma-kernel-compiler-plugin:jsonOutputDir=${manifest.parent}",
            "-d", File(dir, "classes").path, annotation.path, source.path, *listOfNotNull(slots?.path).toTypedArray()) }
        assertEquals(ExitCode.OK, status, output.toString())
        return json.decodeFromString<RdmaAnalysis>(manifest.readText()) to manifest
    }

    private fun cli(expected: Int, vararg args: String): String {
        val libraries = listOf(RdmaReleaseCli::class.java, RdmaAnalysis::class.java, Json::class.java,
            kotlinx.serialization.KSerializer::class.java, Unit::class.java)
        val proc = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path,
            "-cp", libraries.map(::location).distinct().joinToString(File.pathSeparator), RdmaReleaseCli::class.java.name, *args)
            .directory(tmp.root).redirectErrorStream(true).start()
        val text = proc.inputStream.bufferedReader().use { it.readText() }
        assertEquals(expected, proc.waitFor(), text)
        return text
    }

    @Test fun `both Compose result kinds compile as F and retained R with shared state and effect rewrites`() {
        val versions = tmp.newFolder()
        fun source(value: Int) = """
            @RDMA @Composable fun title(n: Int = 3): String = remember(n) { "v${'$'}n-$value" }
            @RDMA @Composable fun noArguments(): Int = $value
            @RDMA @Composable fun Widget(n: Int = 3, content: @Composable () -> Unit = {}) {
                val state = remember { mutableIntStateOf(n) }
                SideEffect { state.intValue = n }
                DisposableEffect(n) { onDispose { state.intValue = 0 } }
                LaunchedEffect(n) { state.intValue = n + $value }
                content()
            }
        """.trimIndent()
        val (old, before) = analyze(source(1))
        assertTrue(old.declarations.single { it.fqn == "shop.title" }.composable)
        assertTrue(old.declarations.single { it.fqn == "shop.Widget" }.emulatable)
        assertEquals("kotlin.String", old.bridgeApi!!.functions.single { it.name == "title" }.returnType.let { (it.type as RdmaType.Primitive).fqn })
        val first = tmp.newFolder()
        cli(0, "static-release", before.path, versions.path, first.path)
        cli(0, "commit-release", first.path, versions.path)
        val (_, after) = analyze(source(100))
        val changed = tmp.newFolder()
        cli(0, "dynamic-release", after.path, versions.path, changed.path)
        val output = changed.walkTopDown().single { it.name == "polyfill-api.json" }.parentFile
        File(output, "prepared/OldInstaller.kt").apply {
            parentFile.mkdirs()
            writeText("fun staleInstaller() = removedFromPreviousAttempt()")
        }
        compile(changed)
        val prepared = changed.walkTopDown().filter { it.name.endsWith("_rdma.kt") }.joinToString { it.readText() }
        assertContains(prepared, "io.github.kardman.polyfill.bridge.rdmaMutableIntStateOf")
        assertContains(prepared, "io.github.kardman.polyfill.bridge.rdmaDisposableEffect")
        assertContains(prepared, "io.github.kardman.polyfill.bridge.rdmaLaunchedEffect")
        val historyFile = File(versions, "changelog.json")
        val saved = historyFile.readText()
        val history = json.decodeFromString<Changelog>(saved)
        historyFile.writeText(json.encodeToString(Changelog.serializer(), history.copy(entries = history.entries.map { it.copy(nativeComposableBridge = false) })))
        assertContains(cli(1, "dynamic-release", after.path, versions.path, tmp.newFolder().path), "native Compose bridge is absent")
        historyFile.writeText(saved)
        historyFile.writeText(json.encodeToString(Changelog.serializer(), history.copy(entries = history.entries.map { e -> e.copy(changes = e.changes.map { it.copy(nativeComposableSlot = false) }) })))
        assertContains(cli(1, "dynamic-release", after.path, versions.path, tmp.newFolder().path), "native Compose bridge is absent")
        historyFile.writeText(saved)
        val (_, addition) = analyze(source(100) + "\n@RDMA @Composable fun added(): String = title()")
        val withAddition = tmp.newFolder()
        cli(0, "dynamic-release", addition.path, versions.path, withAddition.path)
        compile(withAddition)
        val (_, incompatible) = analyze("@RDMA fun title(n: Int = 3): String = n.toString()\n@RDMA @Composable fun Widget(n: Int = 3, content: @Composable () -> Unit = {}) {}")
        assertContains(cli(1, "dynamic-release", incompatible.path, versions.path, tmp.newFolder().path), "composable modifier changed")
        val (_, removed) = analyze("internal fun helper() = 0")
        val reverse = tmp.newFolder()
        cli(0, "static-release", removed.path, versions.path, reverse.path)
        compile(reverse)
        assertContains(reverse.walkTopDown().filter { it.extension == "kt" }.joinToString { it.readText() }, "rdmaZwidget_title")
    }

    @Test fun `a retained Compose caller follows a changed dependency through the package ABI`() {
        val (first) = analyze("@RDMA @Composable fun caller(n: Int): Int { val kept = remember { n }; return dependency(kept) + 1 }\n@RDMA @Composable fun dependency(n: Int): Int = n * 2")
        val callerFiles = RdmaPolyfillMaterializer.materialize(first, PolyfillResult(setOf("shop.caller"), setOf("shop.caller")))
        val caller = tmp.newFolder().apply { callerFiles.forEach { File(this, it.name).writeText(it.content) } }
        val (next) = analyze("@RDMA @Composable fun dependency(n: Int): Int = n * 3")
        val dependency = tmp.newFolder().apply { RdmaPolyfillMaterializer.materialize(next, PolyfillResult(setOf("shop.dependency"), setOf("shop.dependency"))).forEach { File(this, it.name).writeText(it.content) } }
        val one = compile(caller)
        val two = compile(dependency)
        val driver = tmp.newFile("verify-compose.js").apply { writeText("""
            const vm=require('node:vm'),fs=require('node:fs'),assert=require('node:assert/strict');
            let composer, remembered;
            composer = new Proxy({}, { get(_, key) {
              if (String(key).startsWith('rememberedValue')) return () => remembered === undefined ? host.empty : remembered;
              if (String(key).startsWith('updateRememberedValue')) return value => {remembered=value;};
              if (String(key).startsWith('startRestartGroup')) return () => composer;
              if (String(key).startsWith('endRestartGroup')) return () => null;
              if (String(key).startsWith('changed') || String(key).startsWith('shouldExecute')) return () => true;
              if (String(key).startsWith('get_skipping')) return () => false;
              return () => undefined;
            }});
            const slots=new Map();
            const host={failNext:false,setComposerEmpty(value){this.empty=value;},installSlot(name,fn){
              if(fn && this.failNext){this.failNext=false;throw Error('install failure');}
              if(fn)slots.set(name,fn);else slots.delete(name);
            },composableEntry(fn){return (...args)=>fn(args,composer);}};
            const api={rdmaZwidget_dependency(n){return n*2;}};
            const ctx=vm.createContext({RDMA:host,RDMA_shop:api,console,setTimeout,clearTimeout});
            vm.runInContext(fs.readFileSync(process.argv[2],'utf8'),ctx);
            const retained=api.rdmaZwidget_caller;
            assert.equal(slots.get('shop.caller')([10],composer),21);
            assert.equal(retained(20),21);
            vm.runInContext(fs.readFileSync(process.argv[3],'utf8'),ctx);
            assert.equal(retained(10),31);
            const nativeEntry=slots.get('shop.dependency');
            host.forwardOverrides.shop.token += '-retry';
            host.failNext=true;
            assert.throws(()=>vm.runInContext(fs.readFileSync(process.argv[3],'utf8'),ctx),/install failure/);
            assert.equal(slots.get('shop.dependency'),nativeEntry);
            assert.equal(api.rdmaZwidget_dependency(10),30);
            assert.equal(nativeEntry([10],composer),30);
        """.trimIndent()) }
        val proc = ProcessBuilder("node", driver.path, one.path, two.path).redirectErrorStream(true).start()
        val text = proc.inputStream.bufferedReader().use { it.readText() }
        assertEquals(0, proc.waitFor(), text)
    }

    @Test fun `non-Compose F and retained R use typed collections and their private closure`() {
        fun source(value: Int) = """
            @RDMA fun numbers(): List<Long> = listOf(9007199254740993L, ${value}L)
            @RDMA fun labels(): Map<String, String> = mapOf("name" to "v$value")
            @RDMA fun summary(): String = format(numbers(), labels()) + ":$value"
            private fun format(values: List<Long>, labels: Map<String, String>) = Formatter().render(values, labels)
            private class Formatter {
                fun render(values: List<Long>, labels: Map<String, String>) =
                    values.map { it + 1L }.joinToString() + ":" + labels.getValue("name")
            }
        """.trimIndent()
        val versions = tmp.newFolder()
        val (_, before) = analyze(source(1))
        val baseline = tmp.newFolder()
        cli(0, "static-release", before.path, versions.path, baseline.path)
        cli(0, "commit-release", baseline.path, versions.path)
        val (_, after) = analyze(source(2))
        val forward = tmp.newFolder()
        cli(0, "dynamic-release", after.path, versions.path, forward.path)
        val first = compile(forward)
        cli(0, "commit-release", forward.path, versions.path)
        // R must restore summary and its private closure while following the current
        // public numbers/labels boundaries, not snapshotting those implementations.
        val (_, removed) = analyze(source(3).replace("@RDMA fun summary(): String = format(numbers(), labels()) + \":3\"", ""))
        val removal = tmp.newFolder()
        cli(0, "static-release", removed.path, versions.path, removal.path)
        val plan = json.parseToJsonElement(File(removal, "plan.json").readText()).jsonObject
        val current = compile(File(plan.getValue("f").jsonArray.single().jsonObject.getValue("dir").jsonPrimitive.content))
        val restored = compile(File(plan.getValue("rDir").jsonPrimitive.content))
        val driver = tmp.newFile("typed-collections.js").apply { writeText("""
            const vm=require('node:vm'),fs=require('node:fs'),assert=require('node:assert/strict');
            const api={}, slots=new Map();
            const ctx=vm.createContext({RDMA_shop:api,RDMA:{installSlot(k,fn){if(fn)slots.set(k,fn);else slots.delete(k);}}});
            function load(path){vm.runInContext(fs.readFileSync(path,'utf8'),ctx);}
            load(process.argv[2]);
            assert.equal(typeof ctx.RDMA.listKind,'function');
            assert.equal(typeof ctx.RDMA.longToParts,'function');
            const retained=api.summary;
            assert.equal(retained(),'9007199254740994, 3:v2:2');
            load(process.argv[3]); load(process.argv[4]);
            assert.equal(retained(),'9007199254740994, 4:v3:2');
            assert.equal(api.summary(),'9007199254740994, 4:v3:2');
        """.trimIndent()) }
        val proc = ProcessBuilder("node", driver.path, first.path, current.path, restored.path).redirectErrorStream(true).start()
        val text = proc.inputStream.bufferedReader().use { it.readText() }
        assertEquals(0, proc.waitFor(), text)
    }

    @Test fun `SDK upgrades distinguish identical sources with different native Compose bridges`() {
        val versions = tmp.newFolder()
        val (_, before) = analyze("@RDMA @Composable fun price(n: Int): Int = n + 1")
        val first = tmp.newFolder()
        cli(0, "static-release", before.path, versions.path, first.path)
        cli(0, "commit-release", first.path, versions.path)
        val historyFile = File(versions, "changelog.json")
        val history = json.decodeFromString<Changelog>(historyFile.readText())
        historyFile.writeText(json.encodeToString(Changelog.serializer(), history.copy(entries = history.entries.map { e ->
            e.copy(nativeComposableBridge = false, changes = e.changes.map { it.copy(nativeComposableSlot = false) })
        })))
        val upgrade = tmp.newFolder()
        cli(0, "static-release", before.path, versions.path, upgrade.path)
        cli(0, "commit-release", upgrade.path, versions.path)
        val (_, changed) = analyze("@RDMA @Composable fun price(n: Int): Int = n + 2")
        val next = tmp.newFolder()
        assertContains(cli(0, "static-release", changed.path, versions.path, next.path), "NOT DELIVERED to hosts 1")
        val plan = json.parseToJsonElement(File(next, "plan.json").readText()).jsonObject
        assertEquals(listOf(2), plan.getValue("f").jsonArray.single().jsonObject.getValue("hosts").jsonArray.map { it.jsonPrimitive.int })
        cli(0, "commit-release", next.path, versions.path)
        assertEquals(2, RdmaFloor.read("shop", versions)["shop.price"])
        val (_, added) = analyze("@RDMA @Composable fun price(n: Int): Int = n + 2\n@RDMA @Composable fun added(n: Int): Int = price(n)")
        val addition = tmp.newFolder()
        cli(0, "static-release", added.path, versions.path, addition.path)
        cli(0, "commit-release", addition.path, versions.path)
        val floors = RdmaFloor.read("shop", versions)
        assertEquals(2, floors["shop.added"])
        assertEquals(2, RdmaFloor.minHost(floors, setOf("shop.added")))
    }

    @Test fun `an eligible replacement class exports its composable members in F and R`() {
        val versions = tmp.newFolder()
        fun source(value: Int) = """
            @RDMA class Price(val seed: Int) {
                private var n = seed
                fun increment() { n++ }
                @Composable fun label(extra: Int = seed${if (value == 2) ", bonus: Int = 2" else ""}): String =
                    remember(extra) { (n + extra + $value${if (value == 2) " + bonus" else ""}).toString() }
                @Composable fun render() { SideEffect { increment() } }
            }
        """.trimIndent()
        val (old, before) = analyze(source(1))
        val shape = old.bridgeApi!!.classes.single { it.className == "Price" }
        val label = shape.methods.single { it.name == "label" }
        assertEquals("shop.Price", label.composable!!.receiverClass)
        assertEquals(listOf("extra"), label.composable!!.parameters.map { it.name })
        assertTrue(shape.nativeReplacement)
        val first = tmp.newFolder()
        cli(0, "static-release", before.path, versions.path, first.path)
        cli(0, "commit-release", first.path, versions.path)
        val (_, changed) = analyze(source(2))
        val historyFile = File(versions, "changelog.json")
        val historyText = historyFile.readText()
        val history = json.decodeFromString<Changelog>(historyText)
        assertTrue(history.entries.single().changes.single { it.fqn == "shop.Price.label" }.nativeComposableSlot)
        historyFile.writeText(json.encodeToString(Changelog.serializer(), history.copy(entries = history.entries.map { entry ->
            entry.copy(changes = entry.changes.map { change ->
                if (change.fqn == "shop.Price.label") change.copy(nativeComposableSlot = false) else change
            })
        })))
        assertContains(cli(1, "dynamic-release", changed.path, versions.path, tmp.newFolder().path),
            "shop.Price.label: native Compose bridge is absent")
        historyFile.writeText(historyText)
        val forward = tmp.newFolder()
        cli(0, "dynamic-release", changed.path, versions.path, forward.path)
        val f = compile(forward)
        cli(0, "commit-release", forward.path, versions.path)
        val (_, removed) = analyze("@RDMA fun current(): Int = 1")
        val reverse = tmp.newFolder()
        cli(0, "static-release", removed.path, versions.path, reverse.path)
        val plan = json.parseToJsonElement(File(reverse, "plan.json").readText()).jsonObject
        val r = compile(File(plan.getValue("rDir").jsonPrimitive.content))
        val driver = tmp.newFile("verify-compose-method.js").apply { writeText("""
            const vm=require('node:vm'),fs=require('node:fs'),assert=require('node:assert/strict');
            for (const file of process.argv.slice(2)) {
              let composer;
              const slots=new Map(), api={};
              const host={setComposerEmpty(v){this.empty=v;},installSlot(n,f){slots.set(n,f);},
                composableEntry(fn){return (...args)=>fn(args,composer);},sideEffect(id){id();},
                registerBlock(fn){return fn;}};
              composer=new Proxy({}, {get(_,key){
                if(String(key).startsWith('startRestartGroup'))return ()=>composer;
                if(String(key).startsWith('rememberedValue'))return ()=>host.empty;
                if(String(key).startsWith('changed')||String(key).startsWith('shouldExecute'))return ()=>true;
                return ()=>undefined;
              }});
              vm.runInNewContext(fs.readFileSync(file,'utf8'),{RDMA:host,RDMA_shop:api});
              const instance=api.rdmaZnew_Price(7);
              instance.increment();
              assert.equal(api.rdmaZwidgetMethod_PriceZslabel(instance),'19');
              assert.equal(slots.get('shop.Price.label')([4,instance],composer,[0]),'16');
              api.rdmaZwidgetMethod_PriceZsrender(instance);
              assert.equal(api.rdmaZwidgetMethod_PriceZslabel(instance,4),'17');
            }
        """.trimIndent()) }
        val proc = ProcessBuilder("node", driver.path, f.path, r.path).redirectErrorStream(true).start()
        val output = proc.inputStream.bufferedReader().use { it.readText() }
        assertEquals(0, proc.waitFor(), output)
    }

    @Test fun `merging platforms retains Compose bridge API and refuses different actual bodies`() {
        val (android) = analyze("@RDMA @Composable fun price(n: Int): Int = n + 1")
        val (ios) = analyze("@RDMA @Composable fun price(n: Int): Int = n + 1")
        val merged = RdmaAnalysisMerge.merge(listOf(android, ios))
        assertTrue(merged.declarations.single { it.fqn == "shop.price" }.emulatable)
        assertTrue(merged.bridgeApi!!.functions.single { it.name == "price" }.composable)
        val files = RdmaPolyfillMaterializer.materialize(merged, PolyfillResult(setOf("shop.price"), setOf("shop.price")))
        val dir = tmp.newFolder().apply { files.forEach { File(this, it.name).writeText(it.content) } }
        compile(dir)
        val (different) = analyze("@RDMA @Composable fun price(n: Int): Int = n + 2")
        val unsupported = RdmaAnalysisMerge.merge(listOf(android, different)).declarations.single { it.fqn == "shop.price" }
        assertFalse(unsupported.emulatable)
        assertContains(unsupported.emulationBlocker!!, "platform-specific")
        val (ordinary) = analyze("@RDMA fun price(n: Int): Int = n + 1")
        assertContains(assertFailsWith<IllegalArgumentException> { RdmaAnalysisMerge.merge(listOf(android, ordinary)) }.message!!, "suspend/composable ABI")
    }

    @Test fun `composable polyfills retain guest restrictions on native type identity`() {
        val (analysis) = analyze("""
            @RDMA class Person(val name: String)
            @RDMA @Composable fun title(value: Person): String = (value as Any as Person).name
        """.trimIndent())
        val files = RdmaPolyfillMaterializer.materialize(analysis, PolyfillResult(setOf("shop.title"), setOf("shop.title")))
        val dir = tmp.newFolder().apply { files.forEach { File(this, it.name).writeText(it.content) } }
        val error = assertFailsWith<IllegalStateException> {
            RdmaPolyfillPreprocessor.main(arrayOf(dir.path, System.getProperty("rdma.test.jsLibraries"), location(RdmaPolyfillPreprocessor::class.java)))
        }
        assertContains(error.message!!, "Polyfill source preparation failed")
    }

    @Test fun `native Compose slots forward all changed masks before entering original groups`() {
        val parameters = (0..10).joinToString { "p$it: Int" }
        val (_, manifest) = analyze("@RDMA @Composable fun target($parameters): Int = p0", """
            package com.example.kernel
            internal class RdmaSlotCell(val fqn: String, pd: String, rd: String) { @Volatile @JvmField var blockId: Long = 1L }
            internal fun rdmaSlotInvoke(cell: RdmaSlotCell, args: Array<Any?>): Any? = null
            internal fun rdmaSlotHandled(value: Any?): Boolean = true
            @io.github.dendygrobovshik.kardman.RuntimeLocal
            internal var observedChanged: Array<Any?> = emptyArray()
            internal fun rdmaComposableSlotInvoke(cell: RdmaSlotCell, args: Array<Any?>, composer: Any?, defaults: Array<Any?>, changed: Array<Any?>): Any? {
                observedChanged = changed
                return args[0]
            }
        """.trimIndent())
        val classes = File(manifest.parentFile.parentFile, "classes")
        var reads = 0
        org.jetbrains.org.objectweb.asm.ClassReader(File(classes, "shop/ApiKt.class").readBytes()).accept(
            object : org.jetbrains.org.objectweb.asm.ClassVisitor(org.jetbrains.org.objectweb.asm.Opcodes.ASM9) {
                override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<out String>?): org.jetbrains.org.objectweb.asm.MethodVisitor? {
                    if (name != "target") return null
                    return object : org.jetbrains.org.objectweb.asm.MethodVisitor(org.jetbrains.org.objectweb.asm.Opcodes.ASM9) {
                        override fun visitFieldInsn(opcode: Int, owner: String, name: String, descriptor: String) {
                            if (owner == "com/example/kernel/RdmaSlotCell" && name == "blockId") reads++
                        }
                        override fun visitMethodInsn(opcode: Int, owner: String, name: String, descriptor: String, isInterface: Boolean) {
                            assertFalse(owner == "com/example/kernel/RdmaSlotCell" && name == "getBlockId", "The fast path must not call a getter")
                        }
                    }
                }
            }, org.jetbrains.org.objectweb.asm.ClassReader.SKIP_DEBUG,
        )
        assertEquals(1, reads)
        java.net.URLClassLoader(arrayOf(classes.toURI().toURL()), javaClass.classLoader).use { loader ->
            val composerType = androidx.compose.runtime.Composer::class.java
            val composer = java.lang.reflect.Proxy.newProxyInstance(loader, arrayOf(composerType)) { _, method, _ ->
                error("The native slot must run before original Composer operations: ${'$'}{method.name}")
            }
            val target = loader.loadClass("shop.ApiKt").methods.single { it.name == "target" }
            val result = target.invoke(null, *((0..10).map { it as Any? } + listOf(composer, 0x42, 0x84)).toTypedArray())
            assertEquals(0, result)
            val observed = loader.loadClass("com.example.kernel.SlotsKt").methods.single { it.name == "getObservedChanged" }.invoke(null) as Array<*>
            assertEquals(listOf(0x42, 0x84), observed.toList())
        }
    }

    private fun compile(input: File): File = compilePolyfill(input)
    private fun location(type: Class<*>) = File(type.protectionDomain.codeSource.location.toURI()).path
}
