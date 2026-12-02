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

import org.gradle.api.Project
import org.gradle.testfixtures.ProjectBuilder
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilation
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Proxy
import java.net.URLDecoder
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RdmaKernelModuleAccessTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun `compilation sees other owners and transitive kernel dependencies with their floors`() {
        val root = ProjectBuilder.builder().withName("workspace").withProjectDir(temporary.root).build()
        fun child(parent: Project, name: String) = ProjectBuilder.builder().withParent(parent).withName(name).build()
        val kernel = child(root, "kernel")
        val internal = child(kernel, "internal")
        val user = child(kernel, "user")
        val alice = child(user, "alice")
        val carol = child(user, "carol")
        child(user, "bob")
        val unrelated = child(user, "unrelated")
        val outsideKernel = child(root, "kernel-tools")
        val bobPlugin = child(child(child(root, "plugin"), "bob"), "services")

        fun outgoing(project: Project) = project.configurations.create("default").apply {
            isCanBeResolved = false
            isCanBeConsumed = true
        }
        listOf(internal, alice, carol, unrelated, outsideKernel).forEach(::outgoing)
        alice.dependencies.add("default", alice.dependencies.project(mapOf("path" to carol.path)))
        val classpath = bobPlugin.configurations.create("kernelCompileClasspath").apply {
            isCanBeConsumed = false
        }
        listOf(internal, alice, outsideKernel).forEach {
            bobPlugin.dependencies.add(classpath.name, bobPlugin.dependencies.project(mapOf("path" to it.path)))
        }

        File(root.projectDir, "rdma.toml").writeText("""
            [kernel]
            project = ":kernel"
            rootPackage = "sample.kernel"
            internals = [":kernel:internal"]
            oldestActiveKernel = 1
            [plugin]
            project = ":plugin"
            rootPackage = "sample.plugin"
        """.trimIndent())
        val versions = File(root.projectDir, "versions").apply { mkdirs() }
        File(versions, "changelog.json").writeText("""{"entries":[{"version":1},{"version":7}]}""")
        File(versions, "user_alice/rdma_floor.json").apply {
            parentFile.mkdirs()
            writeText("""{"sample.kernel.user.alice.nativeClock":7}""")
        }
        File(versions, "user_carol/rdma_floor.json").apply {
            parentFile.mkdirs()
            writeText("""{"sample.kernel.user.carol.nativeClock":5}""")
        }

        @Suppress("UNCHECKED_CAST")
        val compilation = Proxy.newProxyInstance(
            KotlinCompilation::class.java.classLoader, arrayOf(KotlinCompilation::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getProject" -> bobPlugin
                "getCompileDependencyConfigurationName" -> classpath.name
                else -> error("Unexpected compilation accessor ${method.name}")
            }
        } as KotlinCompilation<*>
        val options = RdmaPluginGradlePlugin().applyToCompilation(compilation).get().associate { it.key to it.value }

        assertEquals("internal${File.pathSeparator}user_alice${File.pathSeparator}user_carol", options["rdmaModuleDeps"])
        val manifests = options.getValue("rdmaManifest").split(File.pathSeparator)
        assertEquals(listOf(internal, alice, carol).map {
            File(it.layout.buildDirectory.get().asFile, "generated/rdma/rdma_api.json").absolutePath
        }, manifests)
        val floor = URLDecoder.decode(options.getValue("rdmaFloorMap"), "UTF-8")
        assertTrue(floor.contains("\"sample.kernel.user.alice.nativeClock\":7"), floor)
        assertTrue(floor.contains("\"sample.kernel.user.carol.nativeClock\":5"), floor)
        assertEquals("1", options["minHost"])
        assertEquals("7", options["builtAgainstKernel"])
    }
}
