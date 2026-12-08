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
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import com.example.kernel.internal.services.replacementComposableStable
import com.example.kernel.internal.services.ComposableReplacementLeaf
import com.example.kernel.internal.services.NativeComposableReplacementProbe
import com.example.kernel.internal.services.ReplacementComposableView
import com.example.kernel.internal.services.recordComposableProbe
import com.example.kernel.internal.services.composableProbeCount
import com.example.kernel.internal.services.replacementComposableTitle
import com.example.kernel.internal.services.replacementComposableExact
import com.example.kernel.internal.services.replacementComposableNullable
import com.example.kernel.internal.services.replacementComposableMap
import com.example.kernel.internal.services.replacementComposableArguments
import com.example.kernel.internal.services.replacementComposableCallback
import com.example.kernel.internal.services.replacementComposableItems
import com.example.kernel.internal.services.replacementComposableObject
import com.example.kernel.internal.services.ComposableReplacementCard
import kotlinx.coroutines.*

@Composable private fun ComposableSkipProbe() {
    var value by remember { mutableIntStateOf(0) }
    var tick by remember { mutableIntStateOf(0) }
    val callback = remember { { recordComposableProbe("stable-callback:plugin") } }
    val content: @Composable () -> Unit = { ComposableReplacementLeaf("stable-plugin") }
    recordComposableProbe("stable-parent:plugin:$tick")
    replacementComposableStable("plugin", value, callback, content)
    LaunchedEffect(Unit) {
        repeat(5) { step ->
            delay(25)
            tick = step + 1
            withTimeout(5000) {
                while (composableProbeCount("stable-parent:plugin:${step + 1}") == 0) delay(10)
            }
        }
        delay(50)
        val bodies = composableProbeCount("stable-body-v2:plugin")
        check(bodies == 1) { "plugin stable child ran $bodies times for unchanged arguments" }
        value = 1
        withTimeout(5000) { while (composableProbeCount("stable-value:plugin:1") == 0) delay(10) }
        check(composableProbeCount("stable-body-v2:plugin") == 2)
        check(composableProbeCount("stable-remember:plugin") == 1) { "plugin callback remember key changed" }
        check(composableProbeCount("stable-content-key:plugin") == 1) { "plugin content remember key changed" }
        check(composableProbeCount("stable-effect:plugin") == 1) { "plugin callback effect restarted" }
        recordComposableProbe("stable-finished:plugin")
    }
}

@Composable fun ComposableReplacementProbe() {
    ComposableSkipProbe()
    NativeComposableReplacementProbe()
    val card = remember { ComposableReplacementCard(30).also { it.increment() } }
    check(card.label() == "composable-card-js-v2:61") { "plugin class composable result/default" }
    val arguments = replacementComposableArguments(mapOf("n" to listOf(9007199254740993L, null)))
    check(arguments == "arguments-v2:9007199254740993, null:7:true:1.5:2.5:9007199254740993") {
        "plugin composable Map and defaults: $arguments"
    }
    val nulls = replacementComposableArguments(null, null, null, null, null, null)
    check(nulls == "arguments-v2:null:null:null:null:null:null") { "plugin composable explicit nulls: $nulls" }
    val supplied = replacementComposableArguments(emptyMap(), 0, false, 3.5, 4.5f, -1L)
    check(supplied == "arguments-v2:null:0:false:3.5:4.5:-1") { "plugin composable supplied values: $supplied" }
    card.render("plugin")
    var tag by remember { mutableStateOf("plugin-a") }
    var seed by remember { mutableIntStateOf(10) }
    var shown by remember { mutableStateOf(true) }
    if (shown) {
        val title = replacementComposableTitle(tag, seed)
        val default = replacementComposableTitle("plugin-default")
        check(default == "composable-js-v2:5:105:tail") { "plugin composable default: $default" }
        check(replacementComposableExact(9007199254740993L) == 9007199254741093L) { "plugin composable Long" }
        check(replacementComposableNullable(true) == "composable-js-v2" && replacementComposableNullable(false) == null) { "plugin composable nullable" }
        check(replacementComposableItems() == listOf(100, 200)) { "plugin composable list" }
        check(replacementComposableMap() == mapOf("version" to 2)) { "plugin composable map" }
        check(replacementComposableCallback()(5) == 12) { "plugin composable callback result" }
        check(replacementComposableObject().value == 100) { "plugin composable object" }
        SideEffect { recordComposableProbe("title:$tag:$title") }
        ReplacementComposableView(tag, seed, { value -> recordComposableProbe("plugin-callback:$tag:$value") }, listOf({ recordComposableProbe("plugin-action:$tag") })) { value ->
            SideEffect { recordComposableProbe("plugin-content:$tag:$value") }
        }
    }
    LaunchedEffect(Unit) {
        var phase = "initial"
        suspend fun await(event: String) = withTimeout(5000) { while (composableProbeCount(event) == 0) delay(10) }
        try {
            await("plugin-content:plugin-a:111")
            await("leaf:plugin-a:111")
            await("plugin-callback:plugin-a:111")
            await("plugin-action:plugin-a")
            await("title:plugin-a:composable-js-v2:10:110:tail")
            check(composableProbeCount("view-remember:plugin-a") == 1)
            check(composableProbeCount("title-remember:plugin-a") == 1)
            phase = "argument change"
            seed = 20
            await("title:plugin-a:composable-js-v2:20:110:tail")
            check(composableProbeCount("view-remember:plugin-a") == 1)
            check(composableProbeCount("title-remember:plugin-a") == 1)
            phase = "effect key change"
            tag = "plugin-b"
            await("effect-dispose:plugin-a")
            await("launch-cancel:plugin-a")
            await("plugin-content:plugin-b:121")
            await("plugin-callback:plugin-b:121")
            await("title:plugin-b:composable-js-v2:20:120:tail")
            check(composableProbeCount("view-remember:plugin-b") == 1)
            phase = "leave composition"
            shown = false
            await("effect-dispose:plugin-b")
            await("launch-cancel:plugin-b")
            check(composableProbeCount("effect-start:plugin-a") == 1)
            check(composableProbeCount("effect-start:plugin-b") == 1)
            phase = "stable child skipping"
            await("card:plugin:composable-card-js-v2:61")
            await("stable-finished:plugin")
            println("COMPOSABLE_REPLACEMENT_PLUGIN: OK")
        } catch (error: Throwable) {
            println("COMPOSABLE_REPLACEMENT_PLUGIN_FAILED: $phase: ${error.message}")
            throw error
        }
    }
}
