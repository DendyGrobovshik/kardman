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
    alias(libs.plugins.kotlinMultiplatform)
}

// Release bundles must link against the exact dependency KLIBs exported by this runtime.
tasks.register("exportPolyfillLibraries") {
    val libraries = kotlin.targets.getByName("js").compilations.getByName("main").compileDependencyFiles
    val destination = layout.buildDirectory.file("rdma/polyfill-libraries.json")
    inputs.files(libraries)
    outputs.file(destination)
    doLast {
        val file = destination.get().asFile
        file.parentFile.mkdirs()
        file.writeText(libraries.files.filter { it.extension == "klib" }.joinToString(",", "[", "]") {
            "\"" + it.absolutePath.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        })
    }
}

kotlin {
    js {
        browser()
        binaries.executable()
        compilerOptions {
            freeCompilerArgs.add("-Xir-minimized-member-names=false")
            freeCompilerArgs.add("-Xir-export-all")
            freeCompilerArgs.add("-Xir-dce=false")
        }
    }

    sourceSets {
        jsMain.dependencies {
            implementation(libs.compose.runtime)
        }
    }
}
