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
package io.github.dendygrobovshik.kardman.kernel

import io.github.dendygrobovshik.kardman.types.MethodInfo
import io.github.dendygrobovshik.kardman.types.RdmaBridgeNames
import io.github.dendygrobovshik.kardman.types.RdmaClassInfo

/** Async ABI wrappers share the same suspend body for plugin and native callers. */
internal object RdmaSuspendPolyfills {
    private const val launch = "io.github.kardman.polyfill.suspending.launchCall"

    fun registration(fqn: String, reference: String, arity: Int, slot: Boolean): String = buildString {
        val obj = RdmaBridgeNames.packageObject(fqn.substringBeforeLast('.', ""))
        val key = RdmaBridgeNames.async(fqn.substringAfterLast('.'))
        val args = (0 until arity).map { "rdmaArg$it" }
        val params = args.joinToString("") { ", $it: dynamic" }
        val type = "suspend (${args.joinToString { "dynamic" }}) -> dynamic"
        appendLine("    run {")
        appendLine("        val body = ($reference).unsafeCast<$type>()")
        appendLine("        global.$obj[\"$key\"] = fun(rdmaCompletion: Double$params) {")
        appendLine("            $launch(rdmaCompletion) { body(${args.joinToString()}) }")
        appendLine("        }")
        if (slot) appendLine("        global.RDMA.installSlot(\"$fqn\", global.$obj[\"$key\"])")
        appendLine("    }")
    }

    fun methodRegistration(api: RdmaClassInfo, method: MethodInfo, name: String, obj: String, self: String): String = buildString {
        val key = RdmaBridgeNames.async(method.name)
        val packageKey = RdmaBridgeNames.asyncMethod(name, method.name)
        val args = method.parameters.indices.map { "rdmaArg$it" }
        val params = args.joinToString("") { ", $it: dynamic" }
        appendLine("        proto[\"$key\"] = fun(rdmaCompletion: Double$params) {")
        // Capture JS `this` before launching a coroutine on the event loop.
        appendLine("            val receiver = $self")
        appendLine("            $launch(rdmaCompletion) {")
        appendLine("                with(receiver) {")
        method.parameters.forEachIndexed { i, param ->
            val value = if (param.hasDefault) "if (jsTypeOf(${args[i]}) == \"undefined\") (${param.defaultValue}) else ${args[i]}" else args[i]
            appendLine("                    val `${param.name}`: ${param.type}${if (param.nullable) "?" else ""} = $value")
        }
        appendLine("                    `${method.name}`(${method.parameters.joinToString { "`${it.name}`" }})")
        appendLine("                }")
        appendLine("            }")
        appendLine("        }")
        appendLine("        global.$obj[\"$packageKey\"] = fun(rdmaCompletion: Double, receiver: dynamic$params) {")
        appendLine("            receiver[\"$key\"](rdmaCompletion${args.joinToString("") { ", $it" }})")
        appendLine("        }")
    }

    fun runtime() = PolyfillSourceFile("PolyfillSuspend.kt", """
        package io.github.kardman.polyfill.suspending
        import kotlinx.coroutines.*

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        internal fun launchCall(id: Double, body: suspend () -> dynamic) {
            val host = js("RDMA")
            if (host.jsSuspendJobs == null) host.jsSuspendJobs = js("Object.create(null)")
            if (host.cancelJsSuspend == null) host.cancelJsSuspend = { key: Double ->
                val cancel = host.jsSuspendJobs[key]
                if (cancel != null) cancel()
            }
            var completed = false
            fun finish(value: dynamic, error: dynamic) {
                if (!completed) {
                    completed = true
                    js("delete host.jsSuspendJobs[id]")
                    host.completeSuspend(id, value, error, error is CancellationException)
                }
            }
            val job = scope.launch(start = CoroutineStart.LAZY) {
                try { finish(body(), null) }
                catch (error: Throwable) { finish(null, error) }
            }
            host.jsSuspendJobs[id] = { job.cancel() }
            job.invokeOnCompletion { error -> if (error != null) finish(null, error) }
            job.start()
        }
    """.trimIndent())
}
