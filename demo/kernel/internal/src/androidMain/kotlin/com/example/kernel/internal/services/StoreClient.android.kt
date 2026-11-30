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

import io.github.dendygrobovshik.kardman.runtime.RdmaBridge
import io.github.dendygrobovshik.kardman.types.ResyncRequest
import io.github.dendygrobovshik.kardman.types.ResyncResponse
import io.github.dendygrobovshik.kardman.types.ResyncStatus
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

private val json = Json { ignoreUnknownKeys = true }
private val storeExecutor = Executors.newSingleThreadExecutor()

private var storeBaseUrl = "http://10.0.2.2:8080"
private var storeCacheDir: File? = null
private var storeHostVersion = 1
private var storeHostGeneration = ""
private var storeHostModules: List<String>? = null
private val activeForward = mutableMapOf<String, String>()
private var restoredForward = false
private fun forwardFile() = File(checkNotNull(storeCacheDir), "forward.json")

@Serializable
private data class GenerateResponse(val pluginId: String, val version: Int)

/**
 * Installs the demo store endpoint + bundle cache location + the host's native kernel
 * version (`h`). Called once by the host before any [generate]/[resync].
 */
internal actual fun installStoreImpl(
    baseUrl: String, cacheDir: String, hostVersion: Int, hostGeneration: String, kernelModules: List<String>?,
) {
    storeBaseUrl = baseUrl
    storeCacheDir = File(cacheDir).apply { mkdirs() }
    storeHostVersion = hostVersion
    storeHostGeneration = hostGeneration
    storeHostModules = kernelModules?.toList()
}

internal actual fun generateExecute(code: String, onDone: (String) -> Unit, onError: (String) -> Unit) {
    storeExecutor.submit {
        try {
            val body = "{\"code\":${json.encodeToString(code)}}"
            val text = http("POST", "$storeBaseUrl/generate", body)
            val resp = json.decodeFromString(GenerateResponse.serializer(), text)
            val bundle = sync(resp.pluginId, 0)
            check(bundle.status == ResyncStatus.UPDATE) { "Generated plugin ${resp.pluginId} is unavailable" }
            onDone("updated ${resp.pluginId} -> v${bundle.targetVersion}")
        } catch (e: Exception) {
            onError(e.message ?: "generate failed")
        }
    }
}

internal actual fun syncKernelExecute() {
    storeExecutor.submit {
        runCatching { sync() }.onFailure { android.util.Log.i("RDMA", "Kernel re-sync: ${it.message}") }
    }
}

internal actual fun resyncExecute(pluginId: String, version: Int, onDone: (String) -> Unit, onError: (String) -> Unit) {
    storeExecutor.submit {
        try {
            val resp = sync(pluginId, version)
            val message = when (resp.status) {
                ResyncStatus.UPDATE -> "updated $pluginId -> v${resp.targetVersion}"
                ResyncStatus.CURRENT -> "current $pluginId v${resp.targetVersion}"
                ResyncStatus.UNAVAILABLE -> "unavailable $pluginId"
                ResyncStatus.REFUSED -> "refused $pluginId"
            }
            onDone(message)
        } catch (e: Exception) {
            onError(e.message ?: "resync failed")
        }
    }
}

private fun sync(pluginId: String? = null, version: Int = 0): ResyncResponse {
    if (!restoredForward) {
        restoredForward = true
        runCatching {
            val saved = forwardFile().takeIf { it.isFile }?.readText() ?: return@runCatching
            val forward = decodeForward(saved, storeHostVersion, storeHostGeneration)
            val files = forward.values.map { verifiedBundle(it, fromCache = true) }
            applyVerified(files)
            activeForward.putAll(forward)
        }.onFailure { android.util.Log.i("RDMA", "Cached kernel re-sync: ${it.message}") }
    }
    val request = ResyncRequest(pluginId, version, storeHostVersion, storeHostVersion, storeHostGeneration, storeHostModules)
    val body = json.encodeToString(ResyncRequest.serializer(), request)
    val response = json.decodeFromString(ResyncResponse.serializer(), http("POST", "$storeBaseUrl/resync", body))
    val pluginBundle = if (response.status == ResyncStatus.UPDATE) checkNotNull(response.bundleHash) else null
    val files = updateKeys(response.forward, activeForward, response.polyfills, pluginBundle).map { verifiedBundle(it) }
    applyVerified(files)
    if (response.forward.any { (module, hash) -> activeForward[module] != hash }) {
        activeForward.putAll(response.forward)
        runCatching {
            val target = forwardFile()
            writeContent(target, encodeForward(storeHostVersion, storeHostGeneration, activeForward).encodeToByteArray())
        }.onFailure { android.util.Log.i("RDMA", "Saving forward state: ${it.message}") }
    }
    return response
}

private fun applyVerified(files: List<File>) {
    if (files.isNotEmpty()) {
        files.forEach { RdmaBridge.stageUpdate(it.absolutePath) }
        RdmaBridge.applyUpdates()
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10)
        while (!RdmaBridge.nativeIsReady()) {
            check(System.nanoTime() < deadline) { "Timed out applying kernel or plugin bundles" }
            Thread.sleep(16)
        }
    }
}

private fun verifiedBundle(hash: String, fromCache: Boolean = false): File {
    require(hash.length == 64 && hash.all { it in '0'..'9' || it in 'a'..'f' }) { "Invalid bundle hash: $hash" }
    val file = File(checkNotNull(storeCacheDir), "$hash.hbc")
    if (file.isFile && RdmaBridge.verifyBundle(file.readBytes(), hash, null, emptyList())) return file
    check(!fromCache) { "Missing or invalid cached bundle $hash" }
    val bytes = checkNotNull(download("$storeBaseUrl/bundle/$hash")) { "Bundle $hash is unavailable" }
    check(RdmaBridge.verifyBundle(bytes, hash, null, emptyList())) { "Invalid bundle $hash" }
    writeContent(file, bytes)
    return file
}

private fun writeContent(file: File, bytes: ByteArray) {
    val temporary = File(file.parentFile, "${file.name}.tmp").apply { writeBytes(bytes) }
    check(temporary.renameTo(file)) { "Could not replace ${file.name}" }
}

private fun download(url: String): ByteArray? {
    val connection = URL(url).openConnection() as HttpURLConnection
    connection.connectTimeout = 5_000
    connection.readTimeout = 10_000
    connection.requestMethod = "GET"
    val code = connection.responseCode
    val bytes = if (code == 200) connection.inputStream.use { it.readBytes() } else null
    connection.disconnect()
    return bytes
}

private fun http(method: String, url: String, body: String): String {
    val connection = URL(url).openConnection() as HttpURLConnection
    connection.connectTimeout = 5_000
    connection.readTimeout = 10_000
    connection.requestMethod = method
    connection.doOutput = true
    connection.setRequestProperty("Content-Type", "application/json")
    connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
    val code = connection.responseCode
    val stream = if (code in 200..299) connection.inputStream else connection.errorStream
    val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
    connection.disconnect()
    if (code !in 200..299) throw IllegalStateException("HTTP $code: $text")
    return text
}
