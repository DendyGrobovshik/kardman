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
# Compose protocol

How a plugin composition drives the native Compose runtime.

## Model

There is one source of truth, in native: the slot table, the groups and the UI tree live in
the native Compose runtime (Jetpack Compose on Android, Compose Multiplatform on iOS).
Plugin composables run in JS, but every composer operation they perform
(`startRestartGroup`, `endRestartGroup`, `rememberedValue`, `changed`, …) is forwarded to
the native `Composer`. Kernel widgets compose natively. Values the plugin `remember`s live in
the native slot table as `JsValueHolder`s.

Dynamically replaced kernel composables use this same protocol. A native slot hands its
active Composer to the normalized JS implementation; package callers keep the existing
widget call form. There is no independent JS composition or state migration. Non-Unit
composable results are marshalled through ordinary typed bridge conversions. See
[hotfix_slots.md](hotfix_slots.md#composable-replacements) for defaults, thread ownership,
changed flags and activation limits.

The plugin therefore gets only the **base protocol** — the structural `Composer` methods
needed for `if`/`for`/`when`, `remember`, `changed`/skipping and state — plus kernel widgets
and the bridged effects. Everything else in `androidx.compose.*` is rejected by the plugin
compiler (`ComposeAllowlist`).

## The Composer proxy

The plugin's compose-generated code calls `$composer.<method>_<mangled>(…)` on a JS object.
That object is a proxy over a shared prototype ([proxies_and_handles.md](proxies_and_handles.md));
its host functions call the native `Composer`.

- The method list is `RdmaComposerProtocol.baseProtocol` (kernel compiler plugin). The
  proxy (`RdmaComposerProxy.cpp`) is generated from it and checked against the resolved
  `androidx.compose.runtime.Composer` at build time, so a Compose upgrade that changes the
  interface fails the build.
- The mangled names are learned once per runtime from `RDMA.protocolMethodNames()` in the
  guest bridge, which calls every protocol method on an ES6 `Proxy` cast to `Composer`
  (and `MutableState`, `ScopeUpdateScope`) and records the names the compiler emitted.
- Android passes the composer as a `jobject`; on iOS it never crosses — the shim keeps the
  current composer in a global ([bridges.md](bridges.md#the-composer)).

## Flow

```
plugin main(): registerComponent("main") { App() }
  → rdmaRegisterComponent → RDMA.registerComponent("alice:counter/main", descs, fn)  (Hermes)
  → host: RdmaComposeHost.Component("alice:counter/main")                         (UI)
  → nativeInvokeComponent → rdmaCallJs → fn(args…, composerProxy, 0)
  → App() runs in JS, composer ops forwarded to the native Composer
  → Text("x") → RDMA.composeText("x") → rdmaCallUi → compose<Text> entry → kernel Text()
  → Column { … } → the content lambda becomes a remembered block;
    the kernel widget calls it → nativeInvokeScopeBlock → JS
  → tap → nativeInvokeCallback (low queue) → JS lambda → state write → recomposition
```

A recompose scope's `updateScope` block is held by a `ComposerScopeBlock`; Compose calls it
to recompose just that part of the plugin tree.

## Components

A component is a plugin composable registered under `"<pluginId>/<name>"`:

- **Plugin**: `registerComponent(name) { a: A, b: B -> … }` (0–3 parameters). The JVM pass
  inserts the parameters' [descriptors](type_descriptors.md) after the name; the stub
  forwards to the guest bridge's `rdmaRegisterComponent`, which calls
  `RDMA.registerComponent(fullName, descs, fn, pluginId)`. The placeholders the JVM pass
  resolves against are declared in the kernel `internal` module.
- **Runtime**: the component is a block with its parameter descriptors; a registry maps the
  name to the latest block and holds it. Registering a name again releases the previous
  block from the registry, bumps `nativeContentVersion()` and notifies the host
  (`RdmaComposeHost.onComponentsChanged`).
- **Host**: `RdmaComposeHost.Component(name, args…)` reads the registry on every
  composition (a version state makes it recompose on any registration) and keys its group on
  the current block id, holding an `RdmaBlockRef` per place. A replaced block therefore
  recreates every place at once — registrations only happen at update points
  (`RdmaBridge.applyUpdates`, a cold start), so two versions of a plugin never run side by
  side ([compatibility.md §8.5](../design/compatibility.md)). A place waiting for an
  unregistered component composes as soon as it is registered. The call converts `args` by the block's
  descriptors and runs `fn(args…, composerProxy, 0)` through the rendezvous, exactly like a
  scope block.
- Each call site is its own group in the native composition, so plugin `remember`s are
  per place.

## Widget entries

Each widget gets a generated entry that converts plugin arguments (block ids into
remembered lambdas, raw values into parameters, defaults through a mask) and calls the
widget ([kernel_codegen.md](kernel_codegen.md#widget-entries)). Lambdas are remembered by
block id (`rdmaRememberContent*`, `rdmaRememberCallback*`, `rdmaRememberCallbackList`), so a
stable plugin lambda keeps the widget skippable ([blocks_and_lambdas.md](blocks_and_lambdas.md)).

A plugin entry module declares its ID before `main`, including when its new version has zero
components. During bundle evaluation both hosts stage registrations. A successful update replaces
the complete set for each participating plugin and notifies Compose once. An exception discards
the staged registrations. Already retained blocks live until their compositions release them.

The host checks the supplied argument count against the component's registered descriptors before
appending the Composer and changed mask. A mismatch reports an `IllegalArgumentException` to the
plugin exception handler and skips that invocation.

## State

`RDMA.mutableStateOf(v, desc)` creates a native `SnapshotMutableState` and returns a state
proxy carrying the value's [descriptor](type_descriptors.md).

- **Creation and reads** happen on the UI thread inside the active composition snapshot
  (`rdmaCallUi` during composition), so the read registers the dependency and a later write
  schedules a recomposition.
- **Writes** complete before returning on both platforms. Inside composition they use
  the active snapshot on the UI thread. Outside composition they run on Hermes against
  the global snapshot. On iOS the bridge posts a coalesced apply notification to the
  main queue so Compose can recompose. The notification carries no state handles.
- A state-backed list or map mutation also returns its Kotlin result synchronously,
  including the old value from `set` or `put`. Mutation failures reach the caller.
- A value that does not fit the descriptor throws `RdmaException`.
- `mutableStateListOf`/`mutableStateMapOf` create `SnapshotStateList`/`SnapshotStateMap`
  and return a state-backed collection proxy ([collections.md](collections.md)); its
  mutations recompose. A plain collection in `mutableStateOf` mutated in place does not.
- **`remember { mutableStateOf(…) }`** keeps the proxy itself in the slot (a
  `JsValueHolder`, like any JS object), so a recomposition gets the same proxy back: the
  same identity and the same descriptor. (Storing the bare native state and wrapping it
  again on every recomposition lost the descriptor — writes failed with `kotlin.Any` — and
  the identity; field report 5.)

## Derived states

`derivedStateOf { calc }` is rewritten to `rdmaDerivedStateOf("<desc>") { calc }`; the
descriptor is the result type's, by the state value rules. `RDMA.derivedStateOf(calc, desc,
pluginId)` registers `calc` as a block with that result descriptor and has the kernel create
a real `derivedStateOf { <call the block> }` (`RdmaDerivedStates`): in composition on the UI
thread, inside the composition snapshot; outside composition on the Hermes thread. The plugin
gets a read-only state proxy; reads work as for any state.

Compose records a derived state's dependencies with a read observer installed **on the
thread that runs the calculation**, so the plugin's reads inside `calc` must happen there:

| The value is read by | The calculation runs | Reads inside `calc` |
|---|---|---|
| plugin composition (through the rendezvous) | UI thread → `calc` through the rendezvous | rendezvous to the UI thread (it waits) |
| Compose itself, re-checking the result before recomposing a reader (`RecomposeScopeImpl.isInvalidFor`) | UI thread → `calc` through the rendezvous, often with no plugin code on the stack | rendezvous to the UI thread: the call sets the "UI waits" flag |
| plugin code outside composition (a callback, a coroutine) | Hermes thread, inline | direct, on the Hermes thread |

The block is held by an `RdmaBlockRef` captured by the calculation and released when the
derived state is collected (the proxy holds the state). A JS exception in `calc` reaches the
reader as `RdmaException`. Only the form without a mutation policy is supported (the result
is compared with `equals`); a policy argument, or a result type that is not a state value,
is a compile error.

## Object keys

Compose decides what to skip by comparing values with the previous composition:
`$composer.changed(x)` for every parameter of a skippable function, every `remember` key
and the wrappers the compiler caches (a content lambda passed to a kernel widget is cached
by `changed(lambda)`). The slot table is native, so the proxy converts `x` into a native key
(`rdmaBoxComposeKey`; effect keys go through the same function):

| JS value | Native key | Compared by |
|---|---|---|
| primitive (number, string, boolean) | boxed value | value |
| kernel object proxy | the kernel object | its `equals` |
| state proxy | the native `MutableState` | reference |
| wrapped native function/content | the native function object | its `equals` |
| any other JS object or function | `JsIdentityKey(id)` | the id: identity |

The identity id comes from a per-runtime JS `WeakMap` (`common/RdmaIdentity.cpp`): the same
object always gets the same id, ids are never reused, and an entry lives as long as its
object. The slot holds only the small key, not the JS object. A plugin object is therefore
compared by identity, not by its Kotlin `equals`.

On both platforms, native widget entries resolve plugin block ids inside the active
composition through `rdmaRememberContent*` / `rdmaRememberCallback*`. Repeating the same
block id therefore reuses its composition-owned native wrapper; changing it replaces
the holder. A wrapper is not shared globally between call sites.

## Effects

Effects are kernel-hosted for the same reason widgets are: the Compose runtime must drive
their lifecycle (`onRemembered`/`onForgotten`/`onAbandoned`), and a plugin `remember` value
is opaque to it. The plugin JVM pass rewrites each effect; the body stays in JS.

- `SideEffect { … }` → `rdmaSideEffect` → `RDMA.sideEffect(blockId)`: the kernel composes a
  real `SideEffect` that calls the block after every commit.
- `DisposableEffect(keys) { … }` → `rdmaDisposableEffect`: the guest wraps the body so its
  result is a plain JS object `{ dispose: fn }`; `RDMA.disposableEffect(keys, fn)` registers
  the block, converts the keys and composes `remember(keys) { RdmaDisposableEffectObserver(blockId) }`.
  `onRemembered` runs the body once, `onForgotten` calls `dispose`, `onAbandoned` releases the
  never-run block. Keys compare as described in [Object keys](#object-keys).
- `LaunchedEffect(keys) { … }` → `rdmaLaunchedEffect`: the same machinery; the body launches
  the `suspend` block on `Dispatchers.Main` and `dispose` cancels the job.
- `rememberCoroutineScope()` → `rdmaRememberCoroutineScope`: a remembered
  `CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)` cancelled by a
  `rdmaDisposableEffect` on a stable key.

## Exceptions in composition

A plugin `@Composable` that throws leaves its restart group open; Compose then fails with
`Start/end imbalance`, which a `try/catch` around `nativeInvokeComponent` cannot repair. The
`RdmaException` reaches the host and the app crashes with the plugin error in its `cause`
chain ([exceptions.md](exceptions.md)).
