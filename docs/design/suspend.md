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
# Design: `suspend` across the boundary

How it works: [internals/suspend.md](../internals/suspend.md).

## Problem

A kernel `suspend` function must be callable from the plugin as a `suspend` function — the
plugin awaits the result instead of passing a callback, and exceptions resume its coroutine.

## Decisions

- **A kernel-side wrapper, not a raw `Continuation`.** A JVM `suspend fun` lowers to
  `foo(a, Continuation<R>)`; constructing a `Continuation` from C++ is not stable, especially
  on Kotlin/Native. The kernel compiler generates a plain `_<name>Async(completionId, args…)`
  that launches the call in a framework scope and completes the plugin's continuation. CPS is
  left to the Kotlin compiler on both sides; the only callback is in generated code.
- **A dedicated, typed completion channel.** The generic callback path is type-erased and
  could not return `List`/`Map`/`@RDMA` values exactly like a synchronous return; the
  completion carries the result's [descriptor](type_descriptors.md).
- **Completion on the low-priority queue**, so a resume never runs in the middle of a
  composition.
- **Cancellation follows the plugin.** The plugin waits in a cancellable coroutine; when it
  is cancelled, the runtime cancels the kernel's `Job` for that completion. Kotlin
  cancellation is cooperative, so the kernel call stops at its next suspension point. A
  host without the cancel entry lets the call finish and the plugin ignores the result, so
  the call form stays compatible.
- **The kernel picks the dispatcher.** The framework only owns the launching scope; the body
  moves to IO with `withContext`, as in any Kotlin code.
- **Native callers await JS through a slot.** A replaced suspend function suspends the
  native caller instead of blocking its thread. Continuations stay in their owning runtime;
  typed values, errors and completion IDs cross the bridge. Plugin callers use the same JS
  body through the existing async entry without returning through native.
- **Whole-class state ownership stays intact.** A suspend method on a native shell awaits
  the corresponding method of the JS-owned replacement instance.
- **Cancellation is a request, without joining remote cleanup.** The caller can complete
  cancellation before the remote `finally`. An explicit cancellation flag preserves
  `CancellationException` as coroutine control flow in both directions.

## Deferred

- Overriding `open suspend` methods; plugin `suspend` functions passed to the kernel.
- Updating existing native default-argument expressions, including their side effects,
  before entering a replacement implementation.
