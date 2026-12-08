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

package io.github.dendygrobovshik.kardman.runtime

import kotlinx.cinterop.*
import io.github.dendygrobovshik.kardman.ios.cinterop.rdma_nativeStartSuspend
import io.github.dendygrobovshik.kardman.ios.cinterop.rdma_nativeCancelSuspend
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Framework-owned scope used to launch `@RDMA` suspend bodies on iOS. Mirrors the
 * Android `RdmaSuspend`; the body itself chooses its real dispatcher via
 * `withContext(...)`.
 */
object RdmaSuspend {
    suspend fun awaitJs(blockId: Long, args: Array<Any?>, pd: String, rd: String): Any? =
        suspendCancellableCoroutine { continuation ->
            if (continuation.isActive) {
                val call = startJs(blockId, args, pd, rd) { value, error ->
                    continuation.resumeWith(if (error == null) Result.success(value) else Result.failure(error))
                }
                continuation.invokeOnCancellation { cancelJs(call) }
            }
        }

    fun startJs(id: Long, args: Array<Any?>, pd: String, rd: String, callback: (Any?, Throwable?) -> Unit): Long =
        rdma_nativeStartSuspend(id, StableRef.create(args).asCPointer(), pd, rd, StableRef.create(callback).asCPointer())
    fun cancelJs(id: Long) = rdma_nativeCancelSuspend(id)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun launch(block: suspend CoroutineScope.() -> Unit) {
        scope.launch(block = block)
    }

    private val calls = RdmaSuspendCalls(
        scope, RdmaComposeHost::nativeInvokeContinuation, RdmaComposeHost::nativeInvokeContinuationError,
    )

    fun launch(completionId: Long, block: suspend CoroutineScope.() -> Unit) {
        // Argument conversion/defaults may reenter JS and cancel before job registration.
        // The generated wrapper is still on Hermes here; no user code runs before put().
        if (RdmaComposeHost.nativeIsContinuationActive(completionId)) calls.launch(completionId, block)
    }

    /** Called by the runtime when the plugin cancels the coroutine waiting for [completionId]. */
    fun cancel(completionId: Long) = calls.cancel(completionId)

    fun completeResult(completionId: Long, value: Any?) = calls.completeResult(completionId, value)

    fun completeError(completionId: Long, throwable: Throwable) = calls.completeError(completionId, throwable)
}

/** Owns jobs until their result or terminal cancellation has been reported. */
internal class RdmaSuspendCalls(
    private val scope: CoroutineScope,
    private val onResult: (Long, Any?) -> Unit,
    private val onError: (Long, Throwable) -> Unit,
) {
    private val jobs = kotlin.concurrent.AtomicReference<Map<Long, Job>>(emptyMap())

    private fun put(id: Long, job: Job) {
        while (true) {
            val current = jobs.value
            if (jobs.compareAndSet(current, current + (id to job))) return
        }
    }

    private fun remove(id: Long, expected: Job? = null): Boolean {
        while (true) {
            val current = jobs.value
            val job = current[id] ?: return false
            if (expected != null && job !== expected) return false
            if (jobs.compareAndSet(current, current - id)) return true
        }
    }

    fun launch(completionId: Long, block: suspend CoroutineScope.() -> Unit) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            // Includes default-argument evaluation in generated Android wrappers.
            try { block() }
            catch (t: Throwable) { completeError(completionId, t) }
        }
        put(completionId, job)
        job.invokeOnCompletion { cause ->
            // A cancelled, queued coroutine may never enter its body or its catch.
            if (remove(completionId, job) && cause != null) onError(completionId, cause)
        }
        job.start()
    }

    fun cancel(completionId: Long) {
        // Keep ownership until completion, including cancellation before dispatch.
        jobs.value[completionId]?.cancel()
    }

    fun completeResult(completionId: Long, value: Any?) {
        remove(completionId)
        onResult(completionId, value)
    }

    fun completeError(completionId: Long, throwable: Throwable) {
        remove(completionId)
        // iOS may fail while resolving defaults before a job is registered.
        onError(completionId, throwable)
    }
}

/** `rdma_cancelSuspend` (registered in the C ABI function registry). */
fun rdma_cancelSuspend(completionId: Long) = RdmaSuspend.cancel(completionId)

fun rdma_finishJsSuspend(callback: COpaquePointer, value: COpaquePointer?, failure: COpaquePointer?, unit: Int) {
    fun take(handle: COpaquePointer?): Any? = handle?.let {
        val ref = it.asStableRef<Any>()
        try { ref.get() } finally { ref.dispose() }
    }
    val result = take(value)
    val error = take(failure) as Throwable?
    rdmaCaptureError(Unit) {
        callback.asStableRef<(Any?, Throwable?) -> Unit>().get()(if (unit != 0 && error == null) Unit else result, error)
    }
}

fun rdma_suspendException(type: CPointer<ByteVar>, message: CPointer<ByteVar>, stack: CPointer<ByteVar>, cause: COpaquePointer?): COpaquePointer {
    val exception = cause?.let {
        val ref = it.asStableRef<RdmaException>()
        try { ref.get() } finally { ref.dispose() }
    }
    return StableRef.create(RdmaException(type.toKString(), message.toKString(), stack.toKString(), exception)).asCPointer()
}

fun rdma_suspendCancellation(handle: COpaquePointer): COpaquePointer {
    val ref = handle.asStableRef<Throwable>()
    val error = try { ref.get() } finally { ref.dispose() }
    return StableRef.create(kotlinx.coroutines.CancellationException(error.message, error)).asCPointer()
}
