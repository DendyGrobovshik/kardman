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
package io.github.dendygrobovshik.kardman.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.awaitCancellation
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/** Holds a dispatched body so cancellation before its first instruction is deterministic. */
class RdmaSuspendCallsTest {
    private class QueuedDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { queue.addLast(block) }
        fun drain() { while (queue.isNotEmpty()) queue.removeFirst().run() }
    }

    private class Fixture {
        val dispatcher = QueuedDispatcher()
        val results = mutableListOf<Pair<Long, Any?>>()
        val errors = mutableListOf<Pair<Long, Throwable>>()
        val calls = RdmaSuspendCalls(CoroutineScope(SupervisorJob() + dispatcher),
            { id, value -> results.add(id to value) }, { id, error -> errors.add(id to error) })
    }

    @Test
    fun cancellationBeforeBodyStillCompletesOnce() {
        val f = Fixture()
        var entered = false
        f.calls.launch(1) { entered = true; f.calls.completeResult(1, 42) }
        f.calls.cancel(1)
        f.calls.cancel(1)
        f.dispatcher.drain()
        assertEquals(false, entered)
        assertEquals(emptyList(), f.results)
        assertEquals(1, f.errors.size)
        assertIs<CancellationException>(f.errors.single().second)
    }

    @Test
    fun cancellationDuringSuspensionCompletesOnceAndRunsFinally() {
        val f = Fixture()
        var finalized = false
        f.calls.launch(2) {
            try { awaitCancellation() } finally { finalized = true }
        }
        f.dispatcher.drain()
        f.calls.cancel(2)
        f.dispatcher.drain()
        assertEquals(true, finalized)
        assertEquals(1, f.errors.size)
        assertIs<CancellationException>(f.errors.single().second)
    }

    @Test
    fun failureBeforeGeneratedTryStillCompletes() {
        val f = Fixture()
        val failure = IllegalArgumentException("default argument failed")
        f.calls.launch(3) { throw failure }
        f.dispatcher.drain()
        f.calls.cancel(3)
        assertSame(failure, f.errors.single().second)
    }

    @Test
    fun successAndCaughtFailureHaveNoDuplicateCompletion() {
        val f = Fixture()
        val failure = IllegalStateException("body failed")
        f.calls.launch(4) { f.calls.completeResult(4, "ok") }
        f.calls.launch(5) { f.calls.completeError(5, failure) }
        f.dispatcher.drain()
        f.calls.cancel(4)
        f.calls.cancel(5)
        f.dispatcher.drain()
        assertEquals(listOf<Pair<Long, Any?>>(4L to "ok"), f.results)
        assertSame(failure, f.errors.single().second)
    }

    @Test
    fun failureBeforeJobRegistrationIsReported() {
        val f = Fixture()
        val failure = IllegalArgumentException("iOS default argument failed")
        f.calls.completeError(6, failure)
        assertSame(failure, f.errors.single().second)
    }
}
