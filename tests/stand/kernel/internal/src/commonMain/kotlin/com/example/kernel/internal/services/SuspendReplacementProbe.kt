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
@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package com.example.kernel.internal.services

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import io.github.dendygrobovshik.kardman.RDMA
import io.github.dendygrobovshik.kardman.RuntimeLocal
import kotlinx.coroutines.*

@RDMA
suspend fun replacementPrice(n: Int = 5): Int { delay(40); return n + 1 }

@RDMA
suspend fun replacementImmediate(n: Int): Int = n + 1

@RDMA
suspend fun replacementLong(value: Long): Long { delay(5); return value + 1L }

@RDMA
suspend fun replacementCounter(): SuspendReplacementCounter { delay(5); return SuspendReplacementCounter(30) }

@RDMA
suspend fun replacementNested(n: Int): Int { return nativeReplacementPrice(n) + 1 }

@RDMA
suspend fun nativeReplacementWait(token: String): String = replacementCancellable(token)

@RDMA
suspend fun replacementNestedCancellation(token: String): String = nativeReplacementWait(token) + "suspend-native-v1"

private suspend fun awaitSuspendCancellation(token: String): Boolean = withTimeoutOrNull(2000) {
    while (!wasSuspendCancelled(token)) delay(5)
    true
} ?: false

@RDMA
suspend fun replacementFailure(): Int {
    delay(5)
    throw IllegalStateException("suspend-native-v1-error", IllegalArgumentException("inner-suspend-cause"))
}

@RDMA
suspend fun replacementSelfCancellation(): Int {
    delay(5)
    throw CancellationException("suspend-native-v1-cancel")
}

@RDMA
suspend fun nativeReplacementSelfCancellation(): Boolean = try {
    replacementSelfCancellation(); false
} catch (error: CancellationException) {
    error.message?.contains("suspend-js-v2-cancel") == true
}

@RDMA
suspend fun replacementList(): List<Int> { delay(5); return listOf(1, 2) }

@RDMA
suspend fun replacementMap(): Map<String, Int> { delay(5); return mapOf("version" to 1) }

@RDMA
suspend fun replacementNullable(present: Boolean): String? { delay(5); return if (present) "suspend-native-v1" else null }

@RDMA
suspend fun replacementUnit(token: String) { delay(5); recordSuspendCancellation(token) }

@RuntimeLocal
private val suspendCancellationTokens = kotlin.concurrent.atomics.AtomicReference<Set<String>>(emptySet())

@RDMA
fun recordSuspendCancellation(token: String = "unit") {
    while (true) {
        val previous = suspendCancellationTokens.load()
        if (suspendCancellationTokens.compareAndSet(previous, previous + token)) return
    }
}

@RDMA
fun wasSuspendCancelled(token: String): Boolean = token in suspendCancellationTokens.load()

@RDMA
suspend fun replacementCancellable(token: String): String = try {
    delay(10000)
    "suspend-native-v1"
} finally { recordSuspendCancellation(token) }

@RDMA
class SuspendReplacementCounter(val initial: Int) {
    private var value = initial
    init { println("SUSPEND_CLASS_INIT: suspend-native-v1") }
    val state: Int get() = value
    suspend fun add(delta: Int = 2): Int { delay(5); value += delta + 1; return value }
    suspend fun waitLong(token: String): String = try {
        delay(10000)
        "suspend-native-v1"
    } finally { recordSuspendCancellation(token) }
}

// These callers are baked into V1 and remain unchanged while their callees move to JS.
@RDMA
suspend fun nativeReplacementPrice(n: Int): Int = replacementPrice(n)

@RDMA
suspend fun nativeReplacementCounterAdd(counter: SuspendReplacementCounter, n: Int): Int = counter.add(n)

@RDMA
suspend fun nativeReplacementCounterCancel(counter: SuspendReplacementCounter, token: String): Boolean {
    withTimeoutOrNull(100) { counter.waitLong(token) }
    return awaitSuspendCancellation(token)
}

@RDMA
suspend fun nativeReplacementFailure(): String = try {
    replacementFailure(); "did not throw"
} catch (error: Throwable) {
    check(error.cause?.message?.contains("inner-suspend-cause") == true)
    error.message ?: "missing message"
}

@RDMA
suspend fun nativeReplacementCancellation(token: String): Boolean {
    withTimeoutOrNull(100) { replacementCancellable(token) }
    return awaitSuspendCancellation(token)
}

internal expect fun replacementOnUiThread(): Boolean

@RDMA
@Composable
fun NativeSuspendReplacementProbe() {
    LaunchedEffect(Unit) {
        withContext(CoroutineName("native-ui")) {
            check(replacementOnUiThread())
            coroutineScope {
                var ticked = false
                launch { delay(5); ticked = true }
                check(replacementPrice(1) == 101)
                check(ticked) { "Native UI thread was blocked waiting for JS" }
                check(replacementOnUiThread())
                check(currentCoroutineContext()[CoroutineName]?.name == "native-ui")
            }
            check(replacementPrice() == 105)
            check(replacementImmediate(2) == 102)
            check(replacementLong(Long.MAX_VALUE - 100L) == Long.MAX_VALUE)
            val returned = replacementCounter()
            check(returned.initial == 40)
            check(returned.add(1) == 141)
            check(returned.state == 141)
            check(replacementList() == listOf(100, 200))
            check(replacementMap()["version"] == 2)
            check(replacementNullable(false) == null)
            check(replacementNullable(true) == "suspend-js-v2")
            replacementUnit("native-unit")
            check(wasSuspendCancelled("native-unit"))
            val counter = SuspendReplacementCounter(10)
            check(counter.add() == 112)
            check(counter.state == 112)
            check(nativeReplacementCounterAdd(counter, 3) == 215)
            check(counter.state == 215)
            check(nativeReplacementCounterCancel(counter, "native-class"))
            check(nativeReplacementFailure().contains("suspend-js-v2-error"))
            check(nativeReplacementSelfCancellation())
            check(nativeReplacementCancellation("native-ui"))
            check(replacementNested(2) == 202)
            withTimeoutOrNull(100) { replacementNestedCancellation("nested-native") }
            check(awaitSuspendCancellation("nested-native"))
        }
        withContext(Dispatchers.Default + CoroutineName("native-background")) {
            check(replacementPrice(2) == 102)
            check(!replacementOnUiThread())
            check(currentCoroutineContext()[CoroutineName]?.name == "native-background")
        }
        println("SUSPEND_REPLACEMENT_NATIVE: OK")
    }
}
