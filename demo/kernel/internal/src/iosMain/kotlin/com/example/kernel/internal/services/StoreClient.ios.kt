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
@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.example.kernel.internal.services

import io.github.dendygrobovshik.kardman.runtime.RdmaBridge
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSURL
import platform.Foundation.NSURLSession
import platform.Foundation.create
import platform.Foundation.dataTaskWithRequest
import platform.Foundation.setHTTPBody
import platform.Foundation.setHTTPMethod
import platform.Foundation.setValue
import platform.Foundation.writeToFile
import platform.posix.memcpy
import platform.posix.mkdir

private val json = Json { ignoreUnknownKeys = true }

private var storeBaseUrl = "http://localhost:8080"
private var storeCacheDir = ""
private var storeHostVersion = 1
private var storeHostGeneration = ""
private var storeHostModules: List<String>? = null
private val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
private val syncMutex = Mutex()
private val activeForward = mutableMapOf<String, String>()
private var restoredForward = false
private fun forwardFile() = "${storeCacheDir}forward.json"

internal actual fun installStoreImpl(
    baseUrl: String, cacheDir: String, hostVersion: Int, hostGeneration: String, kernelModules: List<String>?,
) {
    storeBaseUrl = baseUrl
    storeCacheDir = cacheDir.let { if (it.endsWith("/")) it else "$it/" }
    storeHostVersion = hostVersion
    storeHostGeneration = hostGeneration
    storeHostModules = kernelModules?.toList()
    mkdir(storeCacheDir, 0x1FFu.toUShort())
}

internal actual fun generateExecute(code: String, onDone: (String) -> Unit, onError: (String) -> Unit) {
    storeScope.launch {
        runCatching {
            val body = buildJsonObject { put("code", code) }.toString()
            val generated = json.parseToJsonElement(request("generate", body).decodeToString()).jsonObject
            val id = checkNotNull(generated["pluginId"]?.jsonPrimitive?.content)
            val response = sync(id)
            check(response["status"]?.jsonPrimitive?.content == "UPDATE") { "Generated plugin $id is unavailable" }
            "updated $id -> v${response["targetVersion"]}"
        }.fold(onDone) { onError(it.message ?: "generate failed") }
    }
}

internal actual fun syncKernelExecute() {
    storeScope.launch {
        runCatching { sync() }.onFailure { println("Kernel re-sync: ${it.message}") }
    }
}

internal actual fun resyncExecute(pluginId: String, version: Int, onDone: (String) -> Unit, onError: (String) -> Unit) {
    storeScope.launch {
        runCatching {
            val response = sync(pluginId, version)
            val targetVersion = response["targetVersion"]?.jsonPrimitive?.int
            when (response["status"]?.jsonPrimitive?.content) {
                "UPDATE" -> "updated $pluginId -> v$targetVersion"
                "CURRENT" -> "current $pluginId v$targetVersion"
                "REFUSED" -> "refused $pluginId"
                else -> "unavailable $pluginId"
            }
        }.fold(onDone) { onError(it.message ?: "resync failed") }
    }
}

private suspend fun sync(pluginId: String? = null, version: Int = 0) = syncMutex.withLock {
    if (!restoredForward) {
        restoredForward = true
        runCatching {
            val saved = NSFileManager.defaultManager.contentsAtPath(forwardFile())?.toByteArray()?.decodeToString() ?: return@runCatching
            val forward = decodeForward(saved, storeHostVersion, storeHostGeneration)
            val files = forward.values.map { verifiedBundle(it, fromCache = true) }
            applyVerified(files)
            activeForward.putAll(forward)
        }.onFailure { println("Cached kernel re-sync: ${it.message}") }
    }
    val body = buildJsonObject {
        if (pluginId != null) put("pluginId", pluginId)
        put("version", version)
        put("builtAgainstKernel", storeHostVersion)
        put("hostVersion", storeHostVersion)
        put("hostGeneration", storeHostGeneration)
        storeHostModules?.let { put("hostModules", JsonArray(it.map(::JsonPrimitive))) }
    }.toString()
    val response = json.parseToJsonElement(request("resync", body).decodeToString()).jsonObject
    val forward = response["forward"]?.jsonObject.orEmpty().mapValues { it.value.jsonPrimitive.content }
    val required = response["polyfills"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content }
    val pluginBundle = if (response["status"]?.jsonPrimitive?.content == "UPDATE")
        checkNotNull(response["bundleHash"]?.jsonPrimitive?.content) else null
    val files = updateKeys(forward, activeForward, required, pluginBundle).map { verifiedBundle(it) }
    applyVerified(files)
    if (forward.any { (module, hash) -> activeForward[module] != hash }) {
        activeForward.putAll(forward)
        val saved = encodeForward(storeHostVersion, storeHostGeneration, activeForward).encodeToByteArray()
        if (!saved.toNSData().writeToFile(forwardFile(), atomically = true)) println("Could not save forward bundles")
    }
    response
}

private suspend fun applyVerified(files: List<String>) {
    if (files.isNotEmpty()) {
        files.forEach(RdmaBridge::stageUpdate)
        RdmaBridge.applyUpdates()
        withTimeout(10_000) { while (!RdmaBridge.nativeIsReady()) delay(16) }
    }
}

private suspend fun verifiedBundle(hash: String, fromCache: Boolean = false): String {
    require(hash.length == 64 && hash.all { it in '0'..'9' || it in 'a'..'f' }) { "Invalid bundle hash: $hash" }
    val path = "$storeCacheDir$hash.hbc"
    val cached = NSFileManager.defaultManager.contentsAtPath(path)?.toByteArray()
    if (cached != null && RdmaBridge.verifyBundle(cached, hash, null, emptyList())) return path
    check(!fromCache) { "Missing or invalid cached bundle $hash" }
    val bytes = request("bundle/$hash")
    check(RdmaBridge.verifyBundle(bytes, hash, null, emptyList())) { "Invalid bundle $hash" }
    check(bytes.toNSData().writeToFile(path, atomically = true)) { "Could not cache bundle $hash" }
    return path
}

private suspend fun request(path: String, body: String? = null): ByteArray = suspendCancellableCoroutine { result ->
    val url = NSURL(string = "$storeBaseUrl/$path")
    if (url == null) {
        result.resumeWithException(IllegalArgumentException("Invalid URL: $path"))
        return@suspendCancellableCoroutine
    }
    val request = NSMutableURLRequest.requestWithURL(url)
    request.setHTTPMethod(if (body == null) "GET" else "POST")
    if (body != null) {
        request.setValue("application/json", forHTTPHeaderField = "Content-Type")
        request.setHTTPBody(body.encodeToByteArray().toNSData())
    }
    val task = NSURLSession.sharedSession.dataTaskWithRequest(request) { data, response, error ->
        val code = (response as? NSHTTPURLResponse)?.statusCode?.toInt()
        if (error == null && code != null && code in 200..299 && data != null) {
            result.resume(data.toByteArray())
        } else {
            result.resumeWithException(IllegalStateException(error?.localizedDescription ?: "HTTP $code for $path"))
        }
    }
    result.invokeOnCancellation { task.cancel() }
    task.resume()
}

private fun ByteArray.toNSData(): NSData =
    usePinned { pinned -> NSData.create(bytes = pinned.addressOf(0), length = size.toULong()) }

private fun NSData.toByteArray(): ByteArray {
    val size = length.toInt()
    return ByteArray(size).also { arr ->
        if (size > 0) {
            arr.usePinned { pinned -> memcpy(pinned.addressOf(0), bytes, length) }
        }
    }
}
