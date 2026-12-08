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
    `maven-publish`
}

group = "io.github.dendygrobovshik.kardman"
version = "1.0"

kotlin {
    compilerOptions {
        optIn.add("org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi")
        optIn.add("org.jetbrains.kotlin.fir.symbols.SymbolInternals")
        optIn.add("org.jetbrains.kotlin.fir.declarations.DirectDeclarationsAccess")
        freeCompilerArgs.add("-Xcontext-parameters")
    }
}

dependencies {
    compileOnly(libs.kotlin.compiler.embeddable)
    implementation(project(":rdma-types"))
    implementation(libs.kotlinx.serialization.json)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlin.testJunit)
    testImplementation(libs.junit)
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            from(components["java"])
        }
    }
}

// Source preparation runs in an isolated compiler process, before Compose lowering.
val polyfillCompiler by configurations.creating
dependencies { polyfillCompiler(libs.kotlin.compiler.embeddable) }
tasks.register<JavaExec>("preparePolyfill") {
    dependsOn(tasks.jar, ":shared-runtime:exportPolyfillLibraries")
    classpath = sourceSets.main.get().runtimeClasspath + polyfillCompiler
    mainClass.set("io.github.dendygrobovshik.kardman.plugin.RdmaPolyfillPreprocessor")
    args(providers.gradleProperty("polyfillDir").getOrElse(""),
        rootProject.file("shared-runtime/build/rdma/polyfill-libraries.json").absolutePath,
        tasks.jar.get().archiveFile.get().asFile.absolutePath)
}
