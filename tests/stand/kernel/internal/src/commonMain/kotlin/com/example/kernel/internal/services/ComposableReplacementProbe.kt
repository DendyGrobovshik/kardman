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

import androidx.compose.runtime.*
import androidx.compose.material3.Text
import io.github.dendygrobovshik.kardman.RDMA
import io.github.dendygrobovshik.kardman.RuntimeLocal
import kotlinx.coroutines.*

@RuntimeLocal
private val composableProbeEvents = kotlin.concurrent.atomics.AtomicReference<Map<String, Int>>(emptyMap())

@RDMA fun recordComposableProbe(event: String) {
    while (true) {
        val before = composableProbeEvents.load()
        if (composableProbeEvents.compareAndSet(before, before + (event to ((before[event] ?: 0) + 1)))) return
    }
}
@RDMA fun composableProbeCount(event: String): Int = composableProbeEvents.load()[event] ?: 0

private class RememberedComposableSeed(val value: Int)

@RDMA @Composable
fun replacementComposableTitle(tag: String, seed: Int = 5): String {
    val remembered = remember(tag) { recordComposableProbe("title-remember:$tag"); RememberedComposableSeed(seed + 1) }
    return "composable-native-v1:$seed:${remembered.value}"
}

@RDMA @Composable fun replacementComposableExact(value: Long): Long = value + 1L
@RDMA @Composable fun replacementComposableNullable(present: Boolean): String? = if (present) "composable-native-v1" else null
@RDMA @Composable fun replacementComposableItems(): List<Int> = listOf(1, 2)
@RDMA @Composable fun replacementComposableMap(): Map<String, Int> = mapOf("version" to 1)
@RDMA @Composable
fun replacementComposableArguments(
    values: Map<String, List<Long?>>?,
    count: Int? = 7,
    enabled: Boolean? = true,
    scale: Double? = 1.5,
    weight: Float? = 2.5f,
    id: Long? = 9007199254740993L,
): String = "arguments-v1:${values?.get("n")?.joinToString()}:$count:$enabled:$scale:$weight:$id"

// Unchanged native endpoint exercises the static value-returning bridge too.
@RDMA @Composable fun replacementComposableCallback(): (Int) -> Int = { it + 7 }

@RDMA @Composable
fun ComposableReplacementLeaf(label: String) {
    Text(label)
    SideEffect { recordComposableProbe("leaf:$label") }
}

@RDMA class ComposableProbeValue(val value: Int)
@RDMA @Composable fun replacementComposableObject(): ComposableProbeValue = ComposableProbeValue(1)

@RDMA
class ComposableReplacementCard(val seed: Int) {
    private var count = seed

    fun increment() { count++ }

    @Composable
    fun label(extra: Int = seed): String = remember(extra) { "composable-card-native-v1:${count + extra}" }

    @Composable
    fun render(tag: String) {
        val label = label()
        SideEffect { recordComposableProbe("card:$tag:$label") }
    }
}

@RDMA @Composable
fun ReplacementComposableView(tag: String, seed: Int, onState: (Int) -> Unit, actions: List<() -> Unit>, content: @Composable (Int) -> Unit) {
    val remembered = remember(tag) { recordComposableProbe("view-remember:$tag"); RememberedComposableSeed(seed + 1) }
    val state = remember(tag) { mutableIntStateOf(remembered.value) }
    SideEffect { onState(state.intValue); actions.forEach { it() } }
    DisposableEffect(tag) {
        recordComposableProbe("effect-start:$tag")
        onDispose { recordComposableProbe("effect-dispose:$tag") }
    }
    LaunchedEffect(tag) {
        try {
            recordComposableProbe("launch-start:$tag")
            delay(60)
            state.intValue++
            recordComposableProbe("launch-update:$tag")
            awaitCancellation()
        } finally { recordComposableProbe("launch-cancel:$tag") }
    }
    ComposableReplacementLeaf("$tag:${state.intValue}")
    content(state.intValue)
}

// Stable native lambdas must not force the replacement body to run on parent ticks.
@RDMA @Composable
fun replacementComposableStable(tag: String, value: Int, callback: () -> Unit, content: @Composable () -> Unit) {
    recordComposableProbe("stable-body-v1:$tag")
    recordComposableProbe("stable-value:$tag:$value")
    remember(callback) { recordComposableProbe("stable-remember:$tag") }
    remember(content) { recordComposableProbe("stable-content-key:$tag") }
    DisposableEffect(callback) {
        recordComposableProbe("stable-effect:$tag")
        onDispose { recordComposableProbe("stable-dispose:$tag") }
    }
    SideEffect { callback() }
    content()
}

@RDMA @Composable
fun NativeComposableSkipProbe() {
    var value by remember { mutableIntStateOf(0) }
    var tick by remember { mutableIntStateOf(0) }
    val callback = remember { { recordComposableProbe("stable-callback:native") } }
    val content: @Composable () -> Unit = { ComposableReplacementLeaf("stable-native") }
    recordComposableProbe("stable-parent:native:$tick")
    replacementComposableStable("native", value, callback, content)
    LaunchedEffect(Unit) {
        repeat(5) { delay(25); tick++ }
        withTimeout(5000) { while (composableProbeCount("stable-parent:native:5") == 0) delay(10) }
        delay(50)
        val bodies = composableProbeCount("stable-body-v2:native")
        check(bodies == 1) { "native stable child ran $bodies times for unchanged arguments" }
        value = 1
        withTimeout(5000) { while (composableProbeCount("stable-value:native:1") == 0) delay(10) }
        check(composableProbeCount("stable-body-v2:native") == 2)
        check(composableProbeCount("stable-remember:native") == 1) { "native callback remember key changed" }
        check(composableProbeCount("stable-content-key:native") == 1) { "native content remember key changed" }
        check(composableProbeCount("stable-effect:native") == 1) { "native callback effect restarted" }
        recordComposableProbe("stable-finished:native")
    }
}

// This native caller stays byte-for-byte unchanged when only its callees move to Hermes.
@RDMA @Composable
fun NativeComposableReplacementProbe() {
    NativeComposableSkipProbe()
    val card = remember { ComposableReplacementCard(20).also { it.increment() } }
    check(card.label() == "composable-card-js-v2:41") { "native class composable result/default" }
    val arguments = replacementComposableArguments(mapOf("n" to listOf(9007199254740993L, null)))
    check(arguments == "arguments-v2:9007199254740993, null:7:true:1.5:2.5:9007199254740993") {
        "native composable Map and defaults: $arguments"
    }
    val nulls = replacementComposableArguments(null, null, null, null, null, null)
    check(nulls == "arguments-v2:null:null:null:null:null:null") { "native composable explicit nulls: $nulls" }
    card.render("native")
    var tag by remember { mutableStateOf("native-a") }
    var seed by remember { mutableIntStateOf(10) }
    var shown by remember { mutableStateOf(true) }
    if (shown) {
        val title = replacementComposableTitle(tag, seed)
        val default = replacementComposableTitle("native-default")
        check(default == "composable-js-v2:5:105:tail") { "native composable default: $default" }
        check(replacementComposableExact(9007199254740993L) == 9007199254741093L) { "native composable Long" }
        check(replacementComposableNullable(true) == "composable-js-v2" && replacementComposableNullable(false) == null) { "native composable nullable" }
        check(replacementComposableItems() == listOf(100, 200)) { "native composable list" }
        check(replacementComposableMap() == mapOf("version" to 2)) { "native composable map" }
        check(replacementComposableCallback()(5) == 12) { "native composable callback result" }
        check(replacementComposableObject().value == 100) { "native composable object" }
        SideEffect { recordComposableProbe("title:$tag:$title") }
        ReplacementComposableView(tag, seed, { value -> recordComposableProbe("native-callback:$tag:$value") }, listOf({ recordComposableProbe("native-action:$tag") })) { value ->
            check(replacementOnUiThread()) { "Native content left the UI thread" }
            SideEffect { recordComposableProbe("native-content:$tag:$value") }
        }
    }
    LaunchedEffect(Unit) {
        var phase = "initial"
        suspend fun await(event: String) = withTimeout(5000) { while (composableProbeCount(event) == 0) delay(10) }
        try {
            await("native-content:native-a:111")
            await("card:native:composable-card-js-v2:41")
            await("leaf:native-a:111")
            await("native-callback:native-a:111")
            await("native-action:native-a")
            await("title:native-a:composable-js-v2:10:110:tail")
            check(composableProbeCount("view-remember:native-a") == 1)
            check(composableProbeCount("title-remember:native-a") == 1)
            phase = "argument change"
            seed = 20
            await("title:native-a:composable-js-v2:20:110:tail")
            check(composableProbeCount("view-remember:native-a") == 1)
            check(composableProbeCount("title-remember:native-a") == 1)
            phase = "effect key change"
            tag = "native-b"
            await("effect-dispose:native-a")
            await("launch-cancel:native-a")
            await("native-content:native-b:121")
            await("native-callback:native-b:121")
            await("title:native-b:composable-js-v2:20:120:tail")
            check(composableProbeCount("view-remember:native-b") == 1)
            phase = "leave composition"
            shown = false
            await("effect-dispose:native-b")
            await("launch-cancel:native-b")
            check(composableProbeCount("effect-start:native-a") == 1)
            check(composableProbeCount("effect-start:native-b") == 1)
            phase = "stable child skipping"
            await("stable-finished:native")
            println("COMPOSABLE_REPLACEMENT_NATIVE: OK")
        } catch (error: Throwable) {
            println("COMPOSABLE_REPLACEMENT_NATIVE_FAILED: $phase: ${error.message}")
            throw error
        }
    }
}
