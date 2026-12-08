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
import com.example.kernel.internal.services.NativeSuspendReplacementProbe
import com.example.kernel.internal.services.SuspendReplacementCounter
import com.example.kernel.internal.services.replacementPrice
import com.example.kernel.internal.services.replacementNested
import com.example.kernel.internal.services.replacementNestedCancellation
import com.example.kernel.internal.services.replacementLong
import com.example.kernel.internal.services.replacementCounter
import com.example.kernel.internal.services.replacementImmediate
import com.example.kernel.internal.services.replacementList
import com.example.kernel.internal.services.replacementMap
import com.example.kernel.internal.services.replacementNullable
import com.example.kernel.internal.services.replacementUnit
import com.example.kernel.internal.services.replacementFailure
import com.example.kernel.internal.services.replacementCancellable
import com.example.kernel.internal.services.nativeReplacementPrice
import com.example.kernel.internal.services.nativeReplacementCounterCancel
import com.example.kernel.internal.services.nativeReplacementCounterAdd
import com.example.kernel.internal.services.nativeReplacementFailure
import com.example.kernel.internal.services.nativeReplacementCancellation
import com.example.kernel.internal.services.wasSuspendCancelled
import com.example.kernel.internal.services.replacementSelfCancellation
import com.example.kernel.internal.services.nativeReplacementSelfCancellation
import kotlinx.coroutines.*

@Composable
fun SuspendReplacementProbe() {
    NativeSuspendReplacementProbe()
    LaunchedEffect(Unit) {
        check(replacementPrice() == 105) { "suspend plugin: replacementPrice() == 105" }
        check(replacementImmediate(2) == 102) { "suspend plugin: replacementImmediate(2) == 102" }
        check(replacementLong(9007199254740993L) == 9007199254741093L) { "suspend plugin: replacementLong(9007199254740993L) == 9007199254741093L" }
        val returned = replacementCounter()
        check(returned.initial == 40) { "suspend plugin: returned.initial == 40" }
        check(nativeReplacementCounterAdd(returned, 1) == 141) { "suspend plugin: nativeReplacementCounterAdd(returned, 1) == 141" }
        check(returned.state == 141) { "suspend plugin: returned.state == 141" }
        check(nativeReplacementPrice(7) == 107) { "suspend plugin: nativeReplacementPrice(7) == 107" }
        check(replacementList() == listOf(100, 200)) { "suspend plugin: replacementList() == listOf(100, 200)" }
        check(replacementMap()["version"] == 2) { "suspend plugin: replacementMap()[\"version\"] == 2" }
        check(replacementNullable(true) == "suspend-js-v2") { "suspend plugin: replacementNullable(true) == \"suspend-js-v2\"" }
        check(replacementNullable(false) == null) { "suspend plugin: replacementNullable(false) == null" }
        replacementUnit("plugin-unit")
        check(wasSuspendCancelled("plugin-unit")) { "suspend plugin: wasSuspendCancelled(\"plugin-unit\")" }
        val counter = SuspendReplacementCounter(20)
        check(counter.add() == 122) { "suspend plugin: counter.add() == 122" }
        check(counter.state == 122) { "suspend plugin: counter.state == 122" }
        check(nativeReplacementCounterAdd(counter, 4) == 226) { "suspend plugin: nativeReplacementCounterAdd(counter, 4) == 226" }
        check(counter.state == 226) { "suspend plugin: counter.state == 226" }
        check(nativeReplacementCounterCancel(counter, "via-native-class")) { "suspend plugin: nativeReplacementCounterCancel(counter, \"via-native-class\")" }
        withTimeoutOrNull(100) { counter.waitLong("direct-js-class") }
        withTimeout(2000) { while (!wasSuspendCancelled("direct-js-class")) delay(5) }
        check(nativeReplacementFailure().contains("suspend-js-v2-error")) { "suspend plugin: nativeReplacementFailure().contains(\"suspend-js-v2-error\")" }
        check(nativeReplacementSelfCancellation()) { "suspend plugin: nativeReplacementSelfCancellation()" }
        val selfCancelled = try { replacementSelfCancellation(); false } catch (error: CancellationException) {
            error.message == "suspend-js-v2-cancel"
        }
        check(selfCancelled) { "suspend plugin: selfCancelled" }
        val failure = try { replacementFailure(); "did not throw" } catch (error: Throwable) {
            val causes = generateSequence(error) { it.cause }.map { it.message }.toList()
            check(causes.last() == "inner-suspend-cause") { "suspend plugin: causes=$causes" }
            error.message ?: "missing message"
        }
        check(failure == "suspend-js-v2-error") { "suspend plugin: failure == \"suspend-js-v2-error\"" }
        check(nativeReplacementCancellation("via-native")) { "suspend plugin: nativeReplacementCancellation(\"via-native\")" }
        withTimeoutOrNull(100) { replacementCancellable("direct-js") }
        withTimeout(2000) { while (!wasSuspendCancelled("direct-js")) delay(5) }
        check(replacementNested(3) == 203) { "suspend plugin: replacementNested(3) == 203" }
        withTimeoutOrNull(100) { replacementNestedCancellation("nested-js") }
        withTimeout(2000) { while (!wasSuspendCancelled("nested-js")) delay(5) }
        coroutineScope {
            val direct = (1..20).map { n -> async { replacementPrice(n) } }
            val native = (1..20).map { n -> async { nativeReplacementPrice(n) } }
            check(direct.awaitAll() == (101..120).toList()) { "suspend plugin: direct.awaitAll() == (101..120).toList()" }
            check(native.awaitAll() == (101..120).toList()) { "suspend plugin: native.awaitAll() == (101..120).toList()" }
        }
        println("SUSPEND_REPLACEMENT_PLUGIN: OK")
    }
}
