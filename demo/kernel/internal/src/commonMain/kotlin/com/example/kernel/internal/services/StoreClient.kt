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
package com.example.kernel.internal.services

import io.github.dendygrobovshik.kardman.RDMA
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * Store-facing services for the demo. Both are `@RDMA` so they are reachable from a
 * plugin over the bridge as well as callable directly from the host. The network +
 * bundle evaluation lives in platform `actual`s (see `StoreClient.android.kt` /
 * `StoreClient.ios.kt`), so the host/plugin never touches HTTP or the mmap cache.
 */
@RDMA
fun installStore(
    baseUrl: String, cacheDir: String, hostVersion: Int, hostGeneration: String = "", kernelModules: List<String>? = null,
) {
    installStoreImpl(baseUrl, cacheDir, hostVersion, hostGeneration, kernelModules)
}

@RDMA
fun syncKernelFromStore() {
    syncKernelExecute()
}

@RDMA
fun generate(code: String, onDone: (String) -> Unit, onError: (String) -> Unit) {
    generateExecute(code, onDone, onError)
}

@RDMA
fun resync(pluginId: String, version: Int, onDone: (String) -> Unit, onError: (String) -> Unit) {
    resyncExecute(pluginId, version, onDone, onError)
}

internal expect fun installStoreImpl(
    baseUrl: String, cacheDir: String, hostVersion: Int, hostGeneration: String, kernelModules: List<String>?,
)

internal expect fun syncKernelExecute()

internal expect fun generateExecute(code: String, onDone: (String) -> Unit, onError: (String) -> Unit)

internal expect fun resyncExecute(pluginId: String, version: Int, onDone: (String) -> Unit, onError: (String) -> Unit)

internal fun updateKeys(forward: Map<String, String>, applied: Map<String, String>, required: List<String>, pluginBundle: String?): List<String> =
    (forward.filter { (module, hash) -> applied[module] != hash }.values +
        required.filter { it !in forward.values } + listOfNotNull(pluginBundle)).distinct()

internal fun encodeForward(host: Int, generation: String, forward: Map<String, String>): String = buildJsonObject {
    put("hostVersion", host)
    put("hostGeneration", generation)
    put("forward", JsonObject(forward.mapValues { JsonPrimitive(it.value) }))
}.toString()

internal fun decodeForward(text: String, host: Int, generation: String): Map<String, String> {
    val saved = Json.parseToJsonElement(text) as? JsonObject ?: return emptyMap()
    if ((saved["hostVersion"] as? JsonPrimitive)?.intOrNull != host ||
        (saved["hostGeneration"] as? JsonPrimitive)?.contentOrNull != generation
    ) return emptyMap()
    val forward = saved["forward"] as? JsonObject ?: return emptyMap()
    return forward.mapNotNull { (module, hash) ->
        (hash as? JsonPrimitive)?.contentOrNull?.let { module to it }
    }.toMap()
}
