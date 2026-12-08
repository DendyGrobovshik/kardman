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

Without a replacement, the optimized path is a static load, a volatile load and a
predictable branch. These are logical operations: Native Debug can retain a getter
with its own function prologue and GC safepoint. In the measured Release framework,
LLVM inlines it into an atomic `ldar` and branch.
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

Slotted today: top-level ordinary and suspend `@RDMA` functions without function-typed
parameters/results, and `@Composable @RDMA` functions and eligible class methods with
supported widget parameters and no function-typed result. A composable may return `Unit`
or a supported bridge value.

A suspend slot tail-calls an asynchronous runtime helper. The calling coroutine suspends,
its thread is released, and its continuation resumes on its dispatcher after JS finishes.
The package async entry points directly to the JS wrapper for plugin callers. Both paths
run the same implementation. See [suspend.md](suspend.md#dynamic-implementations).

## Composable replacements

Composable F/R use the same typed stubs, state/effect rewrites and Compose compiler as
plugins. The materializer emits a typed lambda around the original function: it avoids
unsupported composable callable references and supplies the actual return type. The
package widget entry preserves the existing call form (including content block ids and
omitted defaults); its separate slot implementation accepts the argument array and an
active Composer proxy. Failed installation restores both entries.

The native prologue runs before the original Compose groups and default handling. It
normalizes the hidden default masks, skips omitted argument conversion and passes the
current Composer to Hermes. Appended trailing defaulted parameters are filled by the
new implementation, including calls from unchanged old native code and plugin HBC.
Native changed masks are forwarded to the generated composable lambda, preserving
already computed parameter knowledge and restart flags. The existing package widget
call form carries no changed masks, so that boundary uses unknown flags as before.
Native function/content wrappers expose their underlying native value to Compose key
comparison: creating a fresh JS wrapper must not restart `remember` or an effect keyed
by the same native callback. Their callable and NativeState share one root; this does not
canonicalize JS wrappers or create cross-runtime object identity.
The native path without a replacement executes a load/load/branch prologue. Before
composable replacement support it had no slot at all, so this is additional dispatch
work. End-to-end benchmarks cannot prove that its cost is literally zero.

There is no second Recomposer. Groups, remembered slots, observable state and effect
lifetimes remain in the native composition. JS objects stored by `remember` use the
existing JS value holders. Composer operations and native composable content execute
on the UI thread through the rendezvous. Ordinary native callbacks keep the existing
general callback thread contract. The Composer proxy is reused within a nested call;
Android roots its native Composer with a global JNI reference while UI work uses it.
For a replaced class, the instance and its fields live in Hermes. The native method
slot unwraps its receiver before calling the typed body with the active Composer.
The native slot puts the receiver at the end of the argument array and the plugin
widget entry takes it first. This keeps the receiver available to old callers when a
release appends a defaulted parameter. The slot uses unknown change flags if the
old and new argument counts differ.
F initializes its own bridge helpers and `Composer.Empty` before any plugin registration.
The guest restrictions on native type identity (`is`/`as`, reified checks and enum
operations) also apply to materialized bodies; native proxies do not become JS instances.
This does not activate updates inside a live composition: load F/R at a cold update point.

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
declaration that cannot be slotted yet (ordinary function-typed parameters,
function-typed results and top-level properties). Class entries instead check whole-class bridge eligibility and
availability in each target native H. A dynamic release whose polyfills **modify** such a symbol is rejected
with the symbol and the reason (`RdmaReleaseCli.hotfixErrors`); the change needs a static
release. **Added** symbols are not affected: older hosts have no native callers of them.
The gate relaxes as coverage grows.

Suspend implementations additionally require runtime completion support; composables
require their normalized Composer bridge. For existing functions the native slot must
also be present in every targeted H. Release history records these capabilities even
when a static SDK upgrade leaves the function's source unchanged. Current compiler
support cannot supply a trampoline missing from an older native binary.

The framework has no published builds yet. These historical-capability checks do not
exclude any real released host: the first release is built with the complete bridge.
They protect a hypothetical SDK history, and prerelease prototypes can be rebuilt.
Adding or removing `@Composable` on an already published callable is an ABI change and
is rejected, like changing its parameter or result type.

A dynamic release fails if a required host cannot run it. A static release may bake the
change and omit F for an incapable older host; affected APIs and their transitive callers
then receive an availability floor. A plugin cannot claim a `minHost` below that floor.
Merged Android/iOS analyses retain their typed bridge API and require matching public
signatures and suspend/composable mode. Different platform bodies cannot silently pick
one platform's JS implementation: supply one portable manual polyfill or use native code.

## Not covered yet

Slots for ordinary functions with function-typed parameters, function-typed results,
and class shapes beyond the initial whole-class subset —
[runtime_rework.md §6.5](../design/runtime_rework.md#65-dynamic-class-updates--agreed-semantics).
Each needs its own design; see the backlog
([runtime_rework.md §11](../design/runtime_rework.md#11-backlog)).

Native default dispatch is also outside this change: `$default` computes the old argument
expression before entering the function, so its evaluation and side effects are already
complete when JS receives the argument. Updating this behaviour needs a separate design.

## Verification

`RdmaComposableReplacementTest` compiles real composable F/R, checks historical bridge
capabilities, same-source SDK upgrades, availability floors and merged platform inputs.
A Node probe checks retained JS callers and rollback; it is not a native Compose test.

The native probe exercises `Unit`, String, nullable values, exact Long, List, Map and
`@RDMA` object results, native UI leaves and composable content. Both unchanged native
callers and plugin callers verify remember retention, state-driven recomposition,
effect key changes, cancellation and disposal. A stable-child probe forces five parent
updates, requires one child body execution, then changes a scalar and requires a second
execution without rerunning callback/content-keyed remember or restarting the effect. A static callback-valued result also
checks the native widget result bridge; dynamic callback-valued results remain blocked.

With locally published SDK artifacts and the stand's built Swift launcher:

```sh
bash tests/rdma-integration-tests/e2e/prepare-composable-replacement.sh both /tmp/kardman-compose
ANDROID_SERIAL=emulator-5554 python3 tests/rdma-integration-tests/e2e/class-replacement.py android /tmp/kardman-compose composable
python3 tests/rdma-integration-tests/e2e/class-replacement.py ios /tmp/kardman-compose composable
bash tests/rdma-integration-tests/e2e/prepare-composable-static.sh both /tmp/kardman-compose
ANDROID_SERIAL=emulator-5554 python3 tests/rdma-integration-tests/e2e/class-replacement.py android /tmp/kardman-compose/native-v2 composable
python3 tests/rdma-integration-tests/e2e/class-replacement.py ios /tmp/kardman-compose/native-v2 composable
```

Use a fresh directory and a dedicated Android emulator: its stand app data is cleared.
iOS uses a temporary simulator. Preparation restores the source fixture on failure.
The reverse check retains byte-for-byte the old plugin HBC and loads no replacement F.

The stable-child probe also runs with a native V2 host and the exact old plugin HBC.
It previously exposed fresh callback/content closures in the iOS C-ABI entry on each
call. The C entry now forwards raw arguments to a non-restartable source trampoline,
which resolves defaults and uses the same remembered runtime wrappers as Android.
The public widget call form and C entry signatures are unchanged.
