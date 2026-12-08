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
# Hotfixes and slots

A hotfix replaces a kernel symbol's behaviour on installed apps: a dynamic release ships the
changed symbols as **polyfills** — JS implementations in an `F` bundle. Invariant: **a
hotfixed symbol runs its new version everywhere** — for plugins, other polyfills and native
call sites alike ([runtime_rework.md §2.7](../design/runtime_rework.md#27-hotfix-invariant)).
The versioning model: [compatibility.md §6](../design/compatibility.md).

## Polyfills

The release CLI computes the dirty subgraph of a change (the symbol plus its private
closure) and `RdmaPolyfillMaterializer` emits it as Kotlin/JS, compiled into an `F` bundle
keyed by the host version. For a function such as `com.shop.catalog.price`, the
bundle acquires or creates the package object and registers the implementation.

```js
RDMA_com_shop_catalog.price = fn;
RDMA.installSlot?.("com.shop.catalog.price", fn);
```

An already loaded plugin reads the current `price` on its package object on
each call. The slot registration updates the target of existing native callers.

## Slots

Every slotted kernel function gets, from `RdmaSlotTransformer`, a private static slot cell
(created from its FQN and its parameter/result [descriptors](type_descriptors.md)) and a
prologue:

```kotlin
if (cell.blockId != 0L) {
    val r = rdmaSlotInvoke(cell, arrayOf(p0, p1, …))
    if (rdmaSlotHandled(r)) return r as T
}
// original body
```

Not hotfixed, that is a static load, a volatile load and a predictable branch.
`RdmaSlotCell`, `rdmaSlotInvoke` and `rdmaSlotHandled` are generated into each kernel
module's package by the kernel Gradle plugin (`RdmaSlots.kt`; the native actuals in
`RdmaSlotsNative.kt` call the app's generated JNI exports on Android and the runtime's
`RdmaSlots` on iOS), so a kernel module needs no runtime dependency.

- A cell registers itself with the runtime by FQN (C++ registry on Android, `RdmaSlots` on
  iOS); `RDMA.installSlot(fqn, fn)` registers `fn` as a block and writes the cell's
  `blockId`. Either may happen first.
- `rdmaSlotInvoke` runs the JS function through `rdmaCallJsBlocking`: directly on the Hermes
  thread, through the rendezvous on the UI thread, through the low queue with a 5 s timeout
  on any other thread ([threading.md](threading.md#background-threads--js)). Arguments and
  the result are converted by the cell's descriptors; a JS exception is rethrown as
  `RdmaException`.

Slotted today: top-level `@RDMA` functions (including suspend) that are not `@Composable` and
have no function-typed parameter or result.

A suspend slot tail-calls an asynchronous runtime helper. The calling coroutine suspends,
its thread is released, and its continuation resumes on its dispatcher after JS finishes.
The package async entry points directly to the JS wrapper for plugin callers. Both paths
run the same implementation. See [suspend.md](suspend.md#dynamic-implementations).

## Class replacement

`RdmaClassTransformer` gives eligible native classes a `<FQN>#new` constructor slot,
a retained dispatcher id and a native holder. Once the class polyfill is loaded, a native
constructor creates a shell and skips the native initializers. Public/internal methods
and property accessors forward to the JS instance; suspend methods use the asynchronous
member path. Private helpers and all instance state
remain in the replacement class in Hermes. A plugin-created JS instance acquires a shell
when native code needs its declared Kotlin type; returning a shell unwraps its JS instance.
No native reference is attached back onto the JS object.

Class constructor slot installation wraps the JS factory to return a retained dispatcher
id. The existing per-module F registry also clears/restores this slot when a cumulative F
withdraws a class replacement or fails during installation. Existing instances are outside
the activation contract of this change; load replacements before constructing them.
See [the supported subset and compatibility rules](../design/compatibility.md#67-whole-class-dynamic-updates).

## Release gate

So that no hotfix is partial, `RdmaSymbolIndexer` records a `hotfixBlocker` for every
declaration that cannot be slotted yet (`@Composable`, function types,
top-level properties). Class entries instead check whole-class bridge eligibility and
availability in each target native H. A dynamic release whose polyfills **modify** such a symbol is rejected
with the symbol and the reason (`RdmaReleaseCli.hotfixErrors`); the change needs a static
release. **Added** symbols are not affected: older hosts have no native callers of them.
The gate relaxes as coverage grows.

Suspend implementations additionally require runtime completion support and, for existing
functions, the native slot in every targeted H. Current compiler support cannot supply a
trampoline missing from an older native binary.

## Not covered yet

Slots for functions with function types
(kernel → JS lambda marshalling), for widgets (a JS composable inside a kernel-driven
composition), and class shapes beyond the initial whole-class subset —
[runtime_rework.md §6.5](../design/runtime_rework.md#65-dynamic-class-updates--agreed-semantics).
Each needs its own design; see the backlog
([runtime_rework.md §11](../design/runtime_rework.md#11-backlog)).

Native default dispatch is also outside this change: `$default` computes the old argument
expression before entering the function, so its evaluation and side effects are already
complete when JS receives the argument. Updating this behaviour needs a separate design.
