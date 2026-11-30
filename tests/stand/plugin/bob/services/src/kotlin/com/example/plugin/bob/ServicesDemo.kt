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

import com.example.kernel.internal.addWithDefaults
import com.example.kernel.internal.computeSumDefault
import com.example.kernel.internal.Counter
import com.example.kernel.internal.describeDefault
import com.example.kernel.internal.greet
import com.example.kernel.internal.services.appendToList
import com.example.kernel.internal.services.computeSum
import com.example.kernel.internal.services.describeInfoSuspend
import com.example.kernel.internal.services.echoIntList
import com.example.kernel.internal.services.echoIntListList
import com.example.kernel.internal.services.echoIntListMap
import com.example.kernel.internal.services.echoIntListSuspend
import com.example.kernel.internal.services.echoIntMapSuspend
import com.example.kernel.internal.services.echoMethod
import com.example.kernel.internal.services.echoMethodList
import com.example.kernel.internal.services.echoMethodSuspend
import com.example.kernel.internal.services.entryProbeMap
import com.example.kernel.internal.services.echoStringMap
import com.example.kernel.internal.services.defaultMethod
import com.example.kernel.internal.services.EnumConfig
import com.example.kernel.internal.services.failNestedSuspend
import com.example.kernel.internal.services.failSuspend
import com.example.kernel.internal.services.fetchPlatformInfoSuspend
import com.example.kernel.internal.services.httpGet
import com.example.kernel.internal.services.invokeNow
import com.example.kernel.internal.services.HttpMethod
import com.example.kernel.internal.services.mapValue
import com.example.kernel.internal.services.maybeNullSuspend
import com.example.kernel.internal.services.mutateInPlace
import com.example.kernel.internal.services.platformInfo
import com.example.kernel.internal.services.putMapValue
import com.example.kernel.internal.services.sumList
import com.example.kernel.internal.services.touchSuspend
import com.example.kernel.internal.services.withMethod
import com.example.kernel.internal.services.SuspendService
import com.example.kernel.internal.services.Square
import com.example.kernel.internal.services.Ticker
import com.example.kernel.internal.services.waitLong
import com.example.kernel.internal.services.wasLongWaitCancelled
import com.example.kernel.internal.services.LambdaBox
import com.example.kernel.internal.services.applyTwice
import com.example.kernel.internal.services.makeGreeter
import com.example.kernel.internal.services.describeShape
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

fun runServicesDemo() {
    val info = platformInfo()
    println("Platform: os=${info.os} model=${info.deviceModel} version=${info.osVersion}")

    httpGet(
        "https://example.com",
        { response ->
            println("HTTP ${response.status}: ${response.body ?: ""}")
        },
        { err -> println("HTTP ERR: $err") },
    )

    runListMutationDemo()
    runListNestingDemo()
    runListCrossRuntimeDemo()
    runListIterationDemo()
    runCollectionIdiomsDemo()
    runShapeDemo()
    runLambdaMemberDemo()
    runLambdaValueDemo()
    runBlockLifetimeDemo()
    runMapMutationDemo()
    runMapNestingDemo()
    runMapCrossRuntimeDemo()
    runDefaultParamsDemo()

    CoroutineScope(Dispatchers.Main).launch { runSuspendDemo() }
}

fun runDefaultParamsDemo() {
    // Cross-parameter default: `b` defaults to `a * 2`.
    val add = addWithDefaults(5)
    println("DEFAULT_FN: add=$add")

    // All-defaulted call.
    println("DEFAULT_FN2: greet=${greet()}")

    // Nullable return with a defaulted trailing parameter.
    println("DEFAULT_NULL: ${describeDefault(true)}")

    // Defaulted constructor + method default referencing `this`.
    val counter = Counter()
    println("DEFAULT_CTOR: tag=${counter.tag()}")

    // Defaulted method where `times` defaults to `this.step`.
    val bumped = counter.bump(5)
    println("DEFAULT_METHOD: bump=$bumped")
}

suspend fun runSuspendDemo() {
    val sum = computeSum(2, 3)
    println("SUSPEND_FN: sum=$sum")

    // Defaulted suspend function: `b` defaults to 10.
    val defaultedSum = computeSumDefault(5)
    println("SUSPEND_DEFAULT: sum=$defaultedSum")

    val list = echoIntListSuspend(listOf(1, 2, 3))
    println("SUSPEND_LIST: size=${list.size} first=${list.get(0)}")

    val service = SuspendService()
    val v = service.fetch(7)
    println("SUSPEND_METHOD: v=$v")

    val map = echoIntMapSuspend(mapOf("a" to 1, "b" to 2))
    println("SUSPEND_MAP: size=${map.size} b=${map.get("b")}")

    touchSuspend()
    println("SUSPEND_UNIT: ok")

    val nullVal = maybeNullSuspend(false)
    val nonNull = maybeNullSuspend(true)
    println("SUSPEND_NULL: null=${nullVal ?: "null"} v=$nonNull")

    val info = platformInfo()
    val desc = describeInfoSuspend(info)
    println("SUSPEND_ARG: $desc")

    try {
        failSuspend()
        println("SUSPEND_ERR: NOT_THROWN")
    } catch (e: Throwable) {
        println("SUSPEND_ERR: caught=${e.message}")
    }

    try {
        failNestedSuspend()
        println("SUSPEND_CAUSE: NOT_THROWN")
    } catch (e: Throwable) {
        println("SUSPEND_CAUSE: msg=${e.message} cause=${e.cause?.message} inner=${e.cause?.cause?.message}")
    }

    val pinfo = fetchPlatformInfoSuspend()
    println("SUSPEND_RDMA: os=${pinfo.os} model=${pinfo.deviceModel} version=${pinfo.osVersion}")

    // Three suspend calls fired concurrently; each completion must be routed back
    // to its own continuation.
    CoroutineScope(Dispatchers.Main).launch {
        val a = computeSum(1, 1)
        println("SUSPEND_CONCURRENT_1: $a")
    }
    CoroutineScope(Dispatchers.Main).launch {
        val b = computeSum(2, 2)
        println("SUSPEND_CONCURRENT_2: $b")
    }
    CoroutineScope(Dispatchers.Main).launch {
        val c = computeSum(3, 3)
        println("SUSPEND_CONCURRENT_3: $c")
    }

    runTimerDemo()
    runEnumDemo()
}

suspend fun runTimerDemo() {
    // delay(1000) must not complete within 100ms: the timeout fires first, proving
    // the timer actually waits rather than resuming immediately.
    val timedOut = withTimeoutOrNull(100) { delay(1000); "done" }
    println("SUSPEND_TIMEOUT_OK: result=${timedOut ?: "null"}")

    // delay(100) must complete within 500ms: proving the timer does fire and resume.
    val completed = withTimeoutOrNull(500) { delay(100); "done" }
    println("SUSPEND_TIMEOUT_DONE: result=${completed ?: "null"}")

    // Cancelling a pending delay must not crash and must not block the scope.
    val job = CoroutineScope(Dispatchers.Main).launch { delay(10000) }
    delay(20)
    job.cancel()
    delay(30)
    println("SUSPEND_CANCEL_OK")

    // Cancelling the plugin coroutine cancels the kernel call it waits for.
    val waiting = CoroutineScope(Dispatchers.Main).launch { waitLong(10000) }
    delay(100)
    waiting.cancel()
    delay(500)
    println("SUSPEND_KERNEL_CANCEL: cancelled=${wasLongWaitCancelled()}")
}

/**
 * Enum boundary exercises. Entry references compile to string literals, `when`
 * matches on plain JS string equality against the kernel-returned value, and the
 * `ordinal`/`valueOf` members go through the RDMA bridges.
 */
suspend fun runEnumDemo() {
    // Entry reference inlines to "GET"; the kernel echoes the entry back as its name.
    val echoed = echoMethod(HttpMethod.GET)
    when (echoed) {
        HttpMethod.GET -> println("ENUM_WHEN: get")
        HttpMethod.POST -> println("ENUM_WHEN: post")
        else -> println("ENUM_WHEN: other")
    }

    // Pattern matching on a suspend-returned enum value.
    val suspended = echoMethodSuspend(HttpMethod.POST)
    when (suspended) {
        HttpMethod.GET -> println("ENUM_SUSPEND_WHEN: get")
        HttpMethod.POST -> println("ENUM_SUSPEND_WHEN: post")
        else -> println("ENUM_SUSPEND_WHEN: other")
    }

    // Enum-typed constructor argument + mutable enum property round-trip.
    val config = EnumConfig(HttpMethod.GET)
    config.method = HttpMethod.POST
    println("ENUM_CONFIG: label=${config.methodLabel()} isGet=${config.method == HttpMethod.GET}")

    // Members: `.name` is identity (the value IS the name); `.ordinal` and
    // `valueOf` are validated kernel-side through RDMA.
    println(
        "ENUM_MEMBERS: name=${HttpMethod.GET.name} ordinal=${HttpMethod.GET.ordinal} " +
            "valueOf=${HttpMethod.valueOf("POST") == HttpMethod.POST} default=${defaultMethod() == HttpMethod.POST}",
    )

    // Enums in generic positions (runtime_rework §5.0): list elements, a callback parameter
    // and an exhaustive `when` expression without `else` — at run time the values are the
    // entry-name strings the kernel hands out.
    val methods = echoMethodList(listOf(HttpMethod.GET, HttpMethod.POST))
    val codes = methods.map { m ->
        when (m) {
            HttpMethod.GET -> "g"
            HttpMethod.POST -> "p"
        }
    }
    println("ENUM_GENERIC: codes=${codes.joinToString(",")} names=${methods.joinToString(",") { it.name }} hasPost=${HttpMethod.POST in methods}")
    withMethod(HttpMethod.POST) { m ->
        println("ENUM_CALLBACK: ${m.name} isPost=${m == HttpMethod.POST} ordinal=${m.ordinal}")
    }
}

fun runListMutationDemo() {
    val list = mutableListOf(1, 2, 3)
    val echoed = echoIntList(list)
    list.add(4)
    list.set(0, 10)
    list.removeAt(1)
    println("LIST_MUT: size=${list.size} first=${list.get(0)} echoedSize=${echoed.size}")
    list.clear()
    println("LIST_MUT_CLEAR: size=${list.size}")
}

fun runListNestingDemo() {
    val nested = listOf(listOf(1, 2), listOf(3, 4))
    val echoed = echoIntListList(nested)
    val firstInner = echoed.get(0)
    println("LIST_NEST: outer=${echoed.size} inner0size=${firstInner.size} inner00=${firstInner.get(0)}")
}

fun runListCrossRuntimeDemo() {
    val list = mutableListOf(1, 2, 3)
    echoIntList(list)
    list.add(4)
    val sum = sumList(list)
    println("LIST_XRT_READ: sum=$sum")

    val list2 = mutableListOf(10, 20)
    echoIntList(list2)
    val appended = appendToList(list2, 30)
    println("LIST_XRT_WRITE: size=${appended.size} last=${appended.get(2)}")

    val list3 = mutableListOf(7)
    mutateInPlace(list3)
    println("LIST_XRT_K2J: size=${list3.size} last=${list3.get(list3.size - 1)}")
}

fun runListIterationDemo() {
    val list = mutableListOf(1, 2, 3)
    echoIntList(list)
    list.add(4)
    val doubled = list.map { it * 2 }
    println("LIST_ITER: sum=${doubled.sum()} joined=${list.joinToString(",")}")
    println("LIST_STR: ${list.toString()}")
    println("LIST_KSTR: ${echoIntList(listOf(5, 6)).toString()}")
}

/**
 * Collections returned by the kernel are real Kotlin collections in the plugin
 * (docs/design/runtime_rework.md §3): stdlib idioms work on them as on plugin-created ones.
 */
fun runCollectionIdiomsDemo() {
    val fromKernel = echoIntList(listOf(3, 1, 2))
    var loopSum = 0
    for (x in fromKernel) loopSum += x
    println(
        "COLL_LIST: loop=$loopSum filter=${fromKernel.filter { it % 2 == 0 }} sorted=${fromKernel.sorted()} " +
            "first=${fromKernel.first()} contains=${2 in fromKernel} isList=${(fromKernel as Any) is List<*>}",
    )
    val map = echoStringMap(mapOf("a" to "1", "b" to "2"))
    var visited = 0
    map.forEach { (_, _) -> visited++ }
    println(
        "COLL_MAP: keys=${map.keys.sorted().joinToString(",")} " +
            "entries=${map.map { (k, v) -> "$k=$v" }.sorted().joinToString(",")} forEach=$visited " +
            "getOrElse=${map.getOrElse("z") { "none" }}",
    )
    val nested = echoIntListMap(mapOf(1 to listOf(1, 2), 2 to listOf(3, 4)))
    println("COLL_NESTED: flat=${nested.values.flatten().sum()} max=${nested.values.maxOf { it.size }}")
    val entries = entryProbeMap()
    val expected = linkedMapOf("first" to 1.5, "second" to 1.5, "last" to 2.5)
    val nativeEntry = entries.entries.first()
    val guestEntry = expected.entries.first()
    val paired = entries.map { it.key to it.value } == expected.toList()
    val equal = nativeEntry == guestEntry && guestEntry == nativeEntry
    val hash = nativeEntry.hashCode() == guestEntry.hashCode()
    val contains = guestEntry in entries.entries
    val mutable = echoStringMap(linkedMapOf("first" to "same", "second" to "same", "last" to "other")) as MutableMap<String, String>
    val iterator = mutable.values.iterator()
    iterator.next()
    iterator.next()
    iterator.remove()
    val removed = mutable.keys.toSet() == setOf("first", "last") && iterator.next() == "other" && !iterator.hasNext()
    val removedEntry = mutable.entries.remove(linkedMapOf("first" to "same").entries.first())
    println("COLL_VIEW: paired=$paired equal=$equal hash=$hash contains=$contains selected=$removed removeEntry=$removedEntry")

}

/**
 * 200 lambdas handed to the kernel and dropped there: their blocks must be released once
 * the holders are collected (the e2e asserts the registry does not keep them).
 */
fun runBlockLifetimeDemo() {
    var calls = 0
    repeat(200) { invokeNow { calls++ } }
    invokeNow { println("BLOCKS_DEMO: done") }
}

/** A kernel subclass passes where its kernel superclass is expected; inherited members work. */
fun runShapeDemo() {
    val square = Square(3.0)
    println("SHAPE: ${describeShape(square)} name=${square.name} side=${square.side} area=${square.area()}")
}

/** Plugin callbacks passed to a kernel constructor and to a kernel method. */
fun runLambdaMemberDemo() {
    val seen = mutableListOf<Int>()
    val ticker = Ticker { n ->
        seen += n
        if (n == 3) println("LAMBDA_CTOR: ${seen.joinToString(",")}")
    }
    ticker.tick(3)
    ticker.each(listOf("a", "b")) { s -> println("LAMBDA_METHOD: $s") }
}

/**
 * Lambdas as values: plugin lambdas with a result called by the kernel (from the plugin's
 * thread and from a background thread), kernel lambdas handed to the plugin, lambda-typed
 * properties and the identity round trip.
 */
fun runLambdaValueDemo() {
    val box = LambdaBox { "#$it" }
    println("LAMBDA_RESULT: ${box.render(7)} twice=${applyTwice({ it * 3 }, 2)}")
    val add5 = box.adder(5)
    println("KERNEL_LAMBDA: ${add5(10)} ${makeGreeter("Hi")("Ann")}")
    val mine: (Int) -> String = { "x$it" }
    box.format = mine
    println("LAMBDA_PROP: ${box.render(1)} same=${box.format === mine} call=${box.format(2)}")
    box.onEvent = { msg -> println("LAMBDA_EVENT: $msg") }
    box.fire("ping")
    box.renderInBackground(9) { text -> println("LAMBDA_BG: $text") }
}

fun runMapMutationDemo() {
    val map = mutableMapOf("a" to "1", "b" to "2")
    echoStringMap(map)
    map["c"] = "3"
    map.remove("a")
    println("MAP_MUT: size=${map.size} b=${map["b"]}")
}

fun runMapNestingDemo() {
    val map = mapOf(1 to listOf(1, 2), 2 to listOf(3, 4))
    val echoed = echoIntListMap(map)
    val first = echoed.get(1)!!
    println("MAP_NEST: size=${echoed.size} inner0size=${first.size} inner00=${first.get(0)}")
}

fun runMapCrossRuntimeDemo() {
    val map = mutableMapOf("a" to "1")
    echoStringMap(map)
    map["b"] = "2"
    val v = mapValue(map, "b")
    println("MAP_XRT_READ: v=$v")

    val map2 = mutableMapOf("x" to "10")
    echoStringMap(map2)
    putMapValue(map2, "y", "20")
    println("MAP_XRT_WRITE: size=${map2.size} y=${map2["y"]}")

    val map3 = mutableMapOf("k" to "v")
    putMapValue(map3, "k2", "v2")
    println("MAP_XRT_K2J: size=${map3.size} k2=${map3["k2"]}")
}
