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

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import io.github.dendygrobovshik.kardman.RDMA
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@RDMA
class CallbackCounter(var value: Int = 0)

/** Widening the return type must still produce Kotlin Unit, not null. */
@RDMA
fun unitCallbackResult(callback: () -> Unit): Boolean {
    val widened: () -> Any? = callback
    return widened() === Unit
}

@RDMA
fun catchUnitCallback(callback: () -> Unit): String =
    try { callback(); "did not throw" } catch (t: Throwable) { t.message ?: "missing message" }

@RDMA
fun unitCallbackArguments(one: (Int) -> Unit, two: (Int, String) -> Unit, three: (Int, String, Boolean) -> Unit): Boolean {
    val f1: (Int) -> Any? = one
    val f2: (Int, String) -> Any? = two
    val f3: (Int, String, Boolean) -> Any? = three
    return f1(1) === Unit && f2(2, "two") === Unit && f3(3, "three", true) === Unit
}

@RDMA
suspend fun backgroundUnitCallback(counter: CallbackCounter, callback: () -> Unit): Boolean =
    withContext(Dispatchers.Default) {
        val before = counter.value
        check(unitCallbackResult(callback))
        counter.value == before + 1
    }

@RDMA
suspend fun recordSuspendEntry(counter: CallbackCounter): Int = ++counter.value

@RDMA
suspend fun suspendThrowingDefault(n: Int = error("suspend-default-boom")): Int = n

@RDMA
@Composable
fun NativeUnitCallbackProbe(counter: CallbackCounter, onEvent: () -> Unit, onFailure: () -> Unit) {
    SideEffect {
        val before = counter.value
        onEvent()
        check(counter.value == before + 1) { "UI callback returned before JS finished" }
        check(catchUnitCallback(onFailure).contains("unit-callback-boom"))
        println("UNIT_CALLBACK_UI: OK")
    }
}
