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
# Limitations

What does not work yet, in one place. Each item names the workaround where there is one.

## Kernel API

- **No overloads** — overloaded functions and methods, secondary constructors and
  extension functions cannot be `@RDMA`. Use distinct names.
- **No generics** other than `List` and `Map`; no `Array`, no data classes without
  `@RDMA`. Make the type `@RDMA` or pass its fields.
- **Ordinary lambdas** have at most 3 parameters; `suspend` lambdas and lambdas in generic
  collection/state channels are not supported. Widgets additionally support
  `List<() -> Unit>` callbacks; their callbacks return `Unit`.
- **Composable content parameters** support `@Composable () -> Unit` and
  `@Composable (Int) -> Unit`. This is narrower than arbitrary Kotlin function types.
- **Widget parameters** have a separate conversion path: in particular, `Map` parameters
  are not implemented there even though ordinary function parameters and composable
  results support maps.
- **Direct `Flow` / `StateFlow` signatures** remain unsupported; explicit bridge adapters
  are a separate prototype.
- **Enums** cannot be elements of a `List`/`Map`; `values()`/`entries` are not available
  in plugins.
- **U+0000 in a `String` on iOS** — the iOS bridge passes strings as C strings, so a string
  containing U+0000 fails with an error instead of crossing (Android has no such limit).
- **Nullable primitive widget parameters** (`Double?`, `Int?` in a `@Composable @RDMA`
  function) cannot receive `null`; an omitted argument still takes its default.
- **`suspend` methods cannot be `open`.**

## Plugin code

- **`is`/`as` against kernel types** is a compile error (a kernel object is a proxy, not an
  instance of the plugin-side class). Compare by a property instead.
- **Overrides of `open` kernel methods** must have an expression body (`= expr`) and do not
  receive the method's arguments when the kernel calls them.
- **Compose** is limited to `remember`, state, the three effects,
  `rememberCoroutineScope` and kernel widgets (see
  [how_to_write_plugin.md](how_to_write_plugin.md#ui)).
- **Plugin objects as keys compare by identity**, not by `equals`: a new instance of a
  plugin `data class` equal to the previous one counts as changed (in `remember` keys,
  effect keys, composable parameters). Kernel objects compare by their `equals`, as in
  Compose. Keep the instance (`remember`) when skipping matters.
- **iOS state writes outside composition are currently queued to the UI thread.**
  An immediate read can still return the old value; consecutive `state.value++`
  operations can lose increments. This is an existing Kotlin-semantics gap, not a
  supported asynchronous state API. Android writes synchronously. See the current
  implementation contract in [compose_protocol.md](../internals/compose_protocol.md#state).

## Objects and memory

- **No identity across runtimes** — two crossings of one kernel object give two proxies;
  `===` between them is not guaranteed. `==` on collections is structural.
- **Cycles through both runtimes are not collected.** A plugin lambda handed to the kernel
  is kept alive by the kernel object that holds it; if the lambda (directly or through its
  closure) also holds that kernel object — e.g. a listener registered on the object
  itself — neither garbage collector can free the pair. Unsubscribe explicitly, as with any
  listener.
- **A kernel that keeps a plugin lambda past its composition** (a native delegate created
  once) calls a lambda the plugin already replaced, and the call does nothing. Read the
  lambda through `rememberUpdatedState` (see
  [how_to_write_kernel.md](how_to_write_kernel.md#widgets)).

## Hotfixes

Top-level ordinary and suspend `@RDMA` functions can be replaced without function-typed
parameters/results. Top-level `@Composable @RDMA` functions can also be replaced or added
as polyfills: supported widget parameters include callbacks/content, and results may be
`Unit` or supported bridge values, excluding function-typed results. Compose APIs outside
the guest allowlist remain native anchors. A composable's `floor` follows these anchors
and the host's bridge capabilities rather than its annotation alone.
Eligible classes use whole-class replacement, including suspend methods. Existing native
callers require slots in their baked binary; compiling with a new SDK cannot retrofit
those slots. Unsupported shapes need an app update.
See [hotfix_and_releases.md](hotfix_and_releases.md#what-a-hotfix-can-change).

## Threads

A hotfixed function or a plugin override called from a kernel background thread waits for
the plugin thread and times out after 5 s. See
[threads_and_performance.md](threads_and_performance.md).
