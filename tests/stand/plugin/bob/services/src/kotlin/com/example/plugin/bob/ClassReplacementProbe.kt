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
import com.example.kernel.internal.services.NativeReplacementCounterProbe
import com.example.kernel.internal.services.ReplacementCounter
import com.example.kernel.internal.services.backgroundReplacementCounter
import com.example.kernel.internal.services.echoReplacementCounter
import com.example.kernel.internal.services.mutateReplacementCounter
import com.example.kernel.internal.services.nativeReplacementCounter

@Composable
internal fun ClassReplacementProbe() {
    NativeReplacementCounterProbe()
    LaunchedEffect(Unit) {
        val createdInNative = nativeReplacementCounter(7)
        check(createdInNative.implementation() == "class-hermes-v2")
        check(createdInNative.initial == 7)
        check(createdInNative.value == 7)
        check(createdInNative.next() == 12)
        check(mutateReplacementCounter(createdInNative) == 27)
        check(createdInNative.value == 20)
        val returned = echoReplacementCounter(createdInNative)
        check(returned.value == 20)
        returned.value = 50
        check(createdInNative.value == 50)
        check(backgroundReplacementCounter(returned) == 61)

        val createdInPlugin = ReplacementCounter(4)
        check(createdInPlugin.implementation() == "class-hermes-v2")
        check(createdInPlugin.initial == 4)
        check(mutateReplacementCounter(createdInPlugin) == 22)
        check(createdInPlugin.value == 16)
        check(echoReplacementCounter(createdInPlugin).next() == 24)
        println("CLASS_REPLACEMENT: OK")
    }
}
