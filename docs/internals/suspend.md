<!--
Copyright 2026 DendyGrobovshik

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
-->
# `suspend`

A kernel `@RDMA suspend fun` (top-level or a method) is called from the plugin as an
ordinary `suspend` function. Why it is built this way:
[design/suspend.md](../design/suspend.md).

```
plugin: fetch(url)                       (suspend inline stub)
  → suspendCancellableCoroutine { cont -> RDMA._fetchAsync(RDMA.registerContinuation(cont), url) }
  → kernel: _fetchAsync launches fetch(url), then completeResult / completeError
  → nativeInvokeContinuation(id, result) → low queue → cont.resume(result)   (Hermes)
```

## Kernel side

The kernel compiler records the function with its logical result type (the `Continuation`
parameter stripped) and generates a plain wrapper per function or method
(`widget-kotlin/RdmaSuspendBridge.kt`):

```kotlin
fun _fetchAsync(completionId: Long, url: String) {
    RdmaSuspend.launch(completionId) {
        try { completeResult(completionId, fetch(url)) }
        catch (t: Throwable) { completeError(completionId, t) }
    }
}
```

`RdmaSuspend` owns the scope (`SupervisorJob() + Dispatchers.Default`); the body
chooses its real dispatcher with `withContext`. The bridge exposes it as
`RDMA._<name>Async` (methods: `RDMA._<Class>_<m>Async(id, self, …)`).

## Completion

- `RDMA.registerContinuation(cont)` registers the continuation as a block and returns its
  id; `_<name>Async` registers the result [descriptor](type_descriptors.md) for that id.
- `completeResult` / `completeError` call `nativeInvokeContinuation` /
  `nativeInvokeContinuationError`, which post to the **low** queue, so a resume never runs
  in the middle of a composition.
- The result is converted by the registered descriptor (primitives, `@RDMA`, `List`/`Map`,
  nested). After the resume the block and the descriptor are freed.
- An error is serialized like any exception ([exceptions.md](exceptions.md)) and resumes the
  continuation with it.

## Cancellation

The stub waits in `suspendCancellableCoroutine`. When the plugin coroutine is cancelled,
`invokeOnCancellation` calls `RDMA.cancelContinuation(id)`. The runtime immediately removes
the JS callbacks and descriptor, then calls `RdmaSuspend.cancel(id)` to cancel the recorded
native `Job`. Cancellation before the body starts still reports native termination and
releases the job. A late native result/error is discarded, including its native handle.

An already-cancelled stub does not enter the native async export. The export also rejects
an id removed by cancellation, and the Kotlin wrapper checks again after argument/default
evaluation, before registering the job. This covers reentrant cancellation during argument
preparation without retaining cancellation tombstones. Synchronous startup errors release
the JS entry before propagating. A host without `cancelContinuation` lets a started call
finish.

## Dynamic implementations

Top-level suspend functions use the same FQN slot cells as ordinary functions. A nonzero
cell tail-calls `rdmaSlotInvokeSuspend<T>`; the original body runs when the cell is empty.
Arguments are allocated only in the replacement branch. The generic tail call avoids an
extra caller coroutine frame for a function that otherwise returns immediately.

The runtime waits in `suspendCancellableCoroutine`, retaining the native continuation on
the native side. A low-priority Hermes task invokes the installed async wrapper. Kotlin/JS
launches the actual suspend body and reports its outcome through `RDMA.completeSuspend`.
The caller's native dispatcher resumes its continuation; no native thread waits for JS.
Ordinary errors become `RdmaException`, with the remote stack and cause chain. Cancellation
is an explicit control flag and becomes a local `CancellationException` in either runtime.

Completion IDs have disjoint ownership: positive IDs identify waiting JS continuations;
negative IDs identify waiting native continuations. Each terminal result/error or caller
cancellation removes the native record once. A queued start holds a weak reference, so
cancellation before dispatch releases its callback and native argument roots immediately.
Late results are discarded before marshalling.

The F/R bundle also installs a wrapper under the existing package-level async entry, so
plugins call the JS implementation directly. There is no JS → native → JS detour. External
suspend dependencies in a polyfill read their current package entry at each call.

Suspend methods preserve whole-class replacement: their object and instance state belong
to the replacement class in Hermes. Native shells forward asynchronously through the
instance dispatcher and retain their holder while suspended. Methods/properties that were
not changed still use that same replacement instance.

Cancellation is forwarded to the executing runtime. **The caller does not wait for remote
`finally` blocks.** Hermes processes a cancellation request on its event loop; cancellation
remains cooperative. Remote cleanup may finish after the local coroutine has ended. This
is the same rule as the existing JS → native channel.

The release history records both SDK suspend support and per-function native slot support.
Dynamic replacement is rejected for supported hosts lacking either. Hosts with identical
source hashes but different bridge capabilities are different native states for F planning.
Changing a published callable between ordinary and suspend form is an incompatible ABI
change. Adding a supported trailing defaulted parameter remains compatible.

## Limits

- `suspend` methods cannot be `open`; the plugin cannot pass its own `suspend` functions to
  the kernel.
- Native slots retain the existing restrictions on function-valued parameters/results and
  class shapes; source still has to compile against the shared JS runtime.
- Changes to existing native default-argument expressions are a separate design issue:
  the baked `$default` dispatcher evaluates them before entering the slot, including any
  side effects. This work does not change that dispatch or its release policy.
