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
plugins {
    alias(libs.plugins.kotlinJvm)
}

val polyfillTestStdlib by configurations.creating
val composeTestCompiler by configurations.creating

dependencies {
    implementation(project(":rdma-kernel-compiler-plugin"))
    implementation(project(":rdma-types"))
    implementation(libs.kotlin.compiler.embeddable)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlin.testJunit)
    testImplementation(libs.junit)
    testImplementation(project(":rdma-plugin-compiler-plugin"))
    testImplementation(libs.compose.runtime)
    composeTestCompiler("org.jetbrains.kotlin:kotlin-compose-compiler-plugin-embeddable:${libs.versions.kotlin.get()}")
    polyfillTestStdlib("org.jetbrains.kotlin:kotlin-stdlib-js:${libs.versions.kotlin.get()}@klib")
}

tasks.test {
    dependsOn(":shared-runtime:exportPolyfillLibraries", ":rdma-plugin-compiler-plugin:jar")
    inputs.files(composeTestCompiler)
    systemProperty("rdma.test.composeCompiler", composeTestCompiler.files.single { it.name.startsWith("kotlin-compose-compiler-plugin-embeddable") }.absolutePath)
    val polyfillLibraries = rootProject.layout.projectDirectory.file("shared-runtime/build/rdma/polyfill-libraries.json")
    inputs.file(polyfillLibraries)
    systemProperty("rdma.test.jsLibraries", polyfillLibraries.asFile.absolutePath)
    inputs.files(polyfillTestStdlib)
    systemProperty("rdma.test.jsStdlib", polyfillTestStdlib.singleFile.absolutePath)
}
