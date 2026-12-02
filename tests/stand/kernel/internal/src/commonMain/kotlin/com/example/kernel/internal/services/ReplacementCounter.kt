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

import io.github.dendygrobovshik.kardman.RDMA

@RDMA
class ReplacementCounter(val initial: Int = 2) {
    var value: Int = initial
    internal var adjustment: Int = 3
    private var operations: Int = 0

    init {
        println("CLASS_REPLACEMENT_INIT: class-native-v1")
    }

    private fun result(): Int = value + adjustment + operations

    internal fun advance(delta: Int): Int {
        value += delta
        operations++
        return result()
    }

    fun next(): Int = advance(1)
    fun implementation(): String = "class-native-v1"
}
