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
# Blocks and lambdas

How native code holds and calls plugin JS functions.

## Registration

A plugin function passed to the kernel is registered with `RDMA.registerBlock(fn, pluginId)`
and crosses as a numeric **block id**. The registry (`common/RdmaBlocks.cpp`) maps the id to
the `jsi::Function`, the plugin id (for error attribution) and, for typed callbacks, the
parameter [descriptors](type_descriptors.md). `registerBlock` returns the existing id if
`fn` already has one, so a lambda memoized by Compose keeps its id across recompositions.

## Holders

The kernel keeps a block alive through **holders**; each entry counts them.

| Block | Holder | Released |
|---|---|---|
| widget content lambda, widget callback, list of callbacks | `RdmaBlockRef` remembered in the widget's slot (`rdmaRemember*`) | `onForgotten`/`onAbandoned` (deterministic) |
| `updateScope` block | `ComposerScopeBlock` | finalization of the holder |
| `remember { jsValue }` | `JsValueHolder` | `onForgotten`/`onAbandoned` |
| effect body / dispose | effect observer | deterministic |
| callback passed to an `@RDMA` function or method | `RdmaFunctionN` | finalization of the holder |
| `derivedStateOf` calculation | the kernel derived state (`RdmaDerivedStates`) | finalization of the state |
| `suspend` continuation | the completion | on completion |

A holder retains its block when created, inside the JS task that registered the block; an
entry with no holder at the end of that task is freed. Generated widget entries are therefore
`@NonRestartableComposable`: a restartable entry could be paused by a pausable composition
(`LazyColumn` prefetch) before creating its holders, its blocks freed at the end of the task,
and the resumed widget would call blocks that no longer exist — an empty item, a dead
`onClick` (field report 5). The widget itself stays restartable. Widget lambdas are remembered by
block id: a stable plugin lambda yields the same Kotlin lambda (the widget can be
skipped); a replaced one is released at once — so a kernel that keeps a lambda past its
composition must read it through `rememberUpdatedState`. A call to a released block does
nothing (a diagnostic is in the backlog).

`RdmaFunctionN` wrappers of one block are equal (`equals`/`hashCode` by block id). A plugin
lambda passed to a method creates a new wrapper on every call; with a memoized lambda the
wrappers still compare equal, so a value holding it (an element of a kernel `Modifier`)
is equal across recompositions and Compose can skip.

## Release

A release never touches the JS runtime: it enqueues the id on the FIFO low-priority
queue. The holder stays reachable through a synchronous invocation; a background call
already queued before release runs first. Only Hermes removes entries and destroys
`jsi::Function`s. Ids are
monotonic and never reused. Finalization: Android uses a `PhantomReference` queue drained
by a daemon thread (`minSdk` 24 has no `Cleaner`); iOS uses `createCleaner`.

## Calling a block

A block registers its parameter descriptors and, for a lambda with a result, its result
descriptor. The kernel holds it as an `RdmaFunctionN` (Android: created by the bridge; iOS:
generated glue). Every ordinary `invoke` is synchronous, including `() -> Unit` and widget
event callbacks: `rdmaCallJsBlocking`, routed like a hotfix slot (inline on Hermes,
rendezvous from UI, low queue with a 5 s timeout from other threads). A JS exception is
rethrown to the native caller as `RdmaException`. A widened `() -> Any?` still receives the
Kotlin `Unit` singleton from a Unit callback.

Asynchronous event production must be scheduled explicitly by its producer; a Unit return
type never implies fire-and-forget. Timers, coroutine completion and block release keep
their low-priority scheduling. Waiting for an ordinary callback does not pump unrelated
low-priority work during a composition. As with other synchronous cross-runtime calls,
callers must avoid holding locks that the called code needs.

## Kernel lambdas in JS

A lambda-typed property getter, method result or function result crosses through
`rdmaWrapNativeFunction` (Android) / `rdmaWrapNativeFunctionCAbi` (iOS):

- an `RdmaFunctionN` (a plugin lambda that went through the kernel) returns the plugin's own
  function from the block registry, so identity holds;
- any other lambda becomes a JS host function owning a global ref / `StableRef` to it,
  released when Hermes collects the function. A call converts the arguments by the parameter
  descriptors, invokes the lambda on the Hermes thread (Android: `FunctionN.invoke` through
  JNI; iOS: `rdma_invokeFunction`), converts the result by the result descriptor and turns a
  kernel exception into a JS error. Content and scope blocks are called synchronously through
the rendezvous ([threading.md](threading.md)).
