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
package io.github.dendygrobovshik.kardman.types

/** Cancellation is coroutine control flow, independently of ordinary remote error types. */
object RdmaSuspendAbi {
    const val CANCELLATION_PROPERTY = "__rdmaCancellation"

    fun failure(expression: String): String = """run {
        val rdmaFailure = $expression.unsafeCast<kotlin.Throwable>()
        if ($expression.$CANCELLATION_PROPERTY == true && rdmaFailure !is kotlinx.coroutines.CancellationException)
            kotlinx.coroutines.CancellationException(rdmaFailure.message, rdmaFailure)
        else rdmaFailure
    }""".trimIndent()
}
