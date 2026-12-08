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
package com.example.plugin.bob

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import com.example.kernel.internal.services.CallbackCounter
import com.example.kernel.internal.services.NativeUnitCallbackProbe
import com.example.kernel.internal.services.backgroundUnitCallback
import com.example.kernel.internal.services.catchUnitCallback
import com.example.kernel.internal.services.unitCallbackArguments
import com.example.kernel.internal.services.unitCallbackResult
import com.example.kernel.internal.services.suspendThrowingDefault
import com.example.kernel.internal.services.waitLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

@Composable
fun CallbackSemanticsProbe() {
    val uiCounter = remember { CallbackCounter() }
    NativeUnitCallbackProbe(uiCounter, { uiCounter.value++ }, { error("unit-callback-boom") })
    LaunchedEffect(Unit) {
        val counter = CallbackCounter()
        val order = mutableListOf("before")
        check(unitCallbackResult { order.add("body") })
        order.add("after")
        check(order == listOf("before", "body", "after"))
        check(catchUnitCallback { error("unit-callback-boom") }.contains("unit-callback-boom"))
        val arguments = mutableListOf<String>()
        check(unitCallbackArguments(
            { arguments.add("$it") },
            { n, s -> arguments.add("$n:$s") },
            { n, s, b -> arguments.add("$n:$s:$b") },
        ))
        check(arguments == listOf("1", "2:two", "3:three:true"))
        check(unitCallbackResult { check(unitCallbackResult { counter.value++ }) })
        println("UNIT_CALLBACK_HERMES: OK")
        check(backgroundUnitCallback(counter) { counter.value++ })
        println("UNIT_CALLBACK_BACKGROUND: OK")

        // UNDISPATCHED deliberately enters the stub with an already cancelled Job.
        val cancelled = Job().also { it.cancel() }
        var completed = false
        CoroutineScope(cancelled + Dispatchers.Unconfined).launch(start = CoroutineStart.UNDISPATCHED) {
            waitLong(1)
            completed = true
        }.join()
        check(!completed)
        println("SUSPEND_ALREADY_CANCELLED: OK")

        val failure = try {
            withTimeout(2000) { suspendThrowingDefault() }
            "did not throw"
        } catch (t: Throwable) { t.message ?: "missing message" }
        check(failure.contains("suspend-default-boom"))
        println("SUSPEND_DEFAULT_ERROR: OK")
    }
}
