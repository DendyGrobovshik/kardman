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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import io.github.dendygrobovshik.kardman.RDMA
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// These callers are baked into the native app and stay unchanged for the class release.
@RDMA
fun nativeReplacementCounter(initial: Int): ReplacementCounter = ReplacementCounter(initial)

@RDMA
fun mutateReplacementCounter(counter: ReplacementCounter): Int {
    counter.value += 10
    counter.adjustment = 5
    return counter.advance(2)
}

@RDMA
fun echoReplacementCounter(counter: ReplacementCounter): ReplacementCounter = counter

@RDMA
suspend fun backgroundReplacementCounter(counter: ReplacementCounter): Int =
    withContext(Dispatchers.Default) { counter.advance(3) }

@Composable
@RDMA
fun NativeReplacementCounterProbe() {
    val counter = remember { ReplacementCounter(30) }
    LaunchedEffect(Unit) {
        check(counter.implementation() == "class-hermes-v2")
        counter.value = 40
        check(counter.next() == 45)
        println("CLASS_REPLACEMENT_UI: OK")
    }
}
