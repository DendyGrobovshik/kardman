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
# How to write a kernel

The kernel is the part of your code that ships inside the app. Plugins see only what you
mark `@RDMA`; that annotation *is* the boundary. Everything else in the kernel stays
private to native code.

```kotlin
@RDMA
class Person(val name: String, var age: Int) {
    fun greet(): String = "Hi, $name"
}

@RDMA
fun findPeople(query: String): List<Person> = repository.search(query)
```

The kernel compiler plugin generates the bridge for every `@RDMA` declaration; plugins get
typed declarations of the same names and use them as ordinary Kotlin.

## What can be `@RDMA`

| Declaration | The plugin can |
|---|---|
| class | construct it (primary constructor), read and write its properties, call its public methods |
| `open` class | additionally subclass it and override its `open` methods ([below](#open-classes)) |
| subclass of an `@RDMA` class | use it wherever the superclass is expected; inherited members are not repeated |
| `enum class` | use its entries, `.name`, `.ordinal`, `valueOf`, `when` |
| companion `val` | read it as a static (`Alignment.Center`) |
| companion function | call it as a static (`LoggerBridge.takeOrNull()`) |
| top-level function | call it; `suspend` functions are awaited |
| `@Composable` top-level function | call it as a **widget** from plugin composables |

Every type in an `@RDMA` signature must be a boundary type — primitives, `String`,
`@RDMA` classes and enums, `List`/`Map` of those, function types, `Unit`. The full table
and the semantics of each: [types.md](types.md). A violation is a compile error in the
kernel.

Use `@HostOnly` to omit a constructor or function from the live API while keeping it callable from
host code. For a class with a `@HostOnly` primary constructor, plugins can use instances returned by
an `@RDMA` function or exposed through a companion property.

Use `@Bridge` on a host service interface to generate that class. `@Bridge interface Logger`
produces `LoggerBridge`, which delegates to a host implementation, keeps the constructor
host-only, and publishes the bound instance as `LoggerBridge.current`. Live code reads the
service with `LoggerBridge.takeOrNull()`. `LoggerBridge.isBridged()` is true when
`LoggerBridge.current` is set. The host constructs the bridge and assigns
`LoggerBridge.current` before live code runs.

Not supported: overloaded functions and methods, secondary constructors, extension
functions, generics other than `List`/`Map`. See [limitations.md](limitations.md).

## Default parameters

`@RDMA` functions, methods and constructors may have default values, **trailing only**
(once a parameter has a default, all later ones need one too). The default is evaluated
in the kernel, so the plugin passes only what the caller wrote. Adding a new trailing
defaulted parameter is compatible in both directions; anything else that changes a
signature is a release error. Details: [types.md](types.md#default-parameter-values).

## Callbacks and `suspend`

A parameter (or property) of a function type receives a plugin lambda. Calling a lambda
that returns a value waits for the result, like a hotfixed function
([threads_and_performance.md](threads_and_performance.md#hotfixes-and-locks)). Calling a
`Unit` lambda **posts** the call to the plugin's thread and returns at once; the lambda runs
asynchronously and its errors go to the global uncaught-exception handler
([exceptions.md](exceptions.md)). You may call it from any thread.

```kotlin
@RDMA
fun httpGet(url: String, onSuccess: (Response) -> Unit, onError: (String) -> Unit)
```

A `suspend` function is the simpler alternative: the plugin awaits the result and gets
exceptions thrown into its coroutine.

```kotlin
@RDMA
suspend fun fetch(url: String): Response = withContext(Dispatchers.IO) { client.get(url) }
```

**Prefer these two for anything slow.** A synchronous `@RDMA` function runs on the
plugin's own thread; while it runs the plugin waits. The rules:
[threads_and_performance.md](threads_and_performance.md).

## Widgets

A `@Composable` `@RDMA` function is a widget: it renders natively, and the plugin calls it
from its composables.

```kotlin
@RDMA
@Composable
fun Button(label: String, onClick: () -> Unit) { M3Button(onClick) { M3Text(label) } }

@RDMA
@Composable
fun Column(content: @Composable () -> Unit) { M3Column { content() } }
```

- A `@Composable` lambda parameter (`content`) runs plugin code inside your layout.
- A plain lambda parameter (`onClick`) is a callback.
- Widgets run on the UI thread.
- A lambda the plugin passes in belongs to the current composition: when the plugin
  passes a new one, the old one is released. If your widget keeps a lambda beyond one
  composition (a native listener or delegate created once), read it through
  `rememberUpdatedState`, as for any Compose code:

  ```kotlin
  val currentActions by rememberUpdatedState(actions)
  val delegate = remember { Delegate { i -> currentActions[i]() } }
  ```

## Modifiers

The framework has no modifier type of its own: a kernel defines one as an ordinary
`@RDMA` class, and its widgets take it as a parameter. A complete implementation to copy and
extend is in the demo:
[`demo/kernel/internal/…/Modifier.kt`](../../demo/kernel/internal/src/commonMain/kotlin/com/example/kernel/internal/Modifier.kt).
The plugin writes:

```kotlin
Text("Hi", modifier = Modifier().padding(8.0).background(0xFFE3F2FD).clickable { count++ })
```

The shape that works well:

- **An immutable chain of elements.** Each method returns a new `Modifier` with one more
  element; elements are `data class`es, and `equals`/`hashCode` compare the element lists.
  Mark the class `@Immutable`: a widget that receives an equal chain is skipped. A plugin
  lambda in an element (`clickable`) compares equal while the plugin passes the same
  (memoized) lambda.
- **Applied inside the widget.** The widget turns the chain into a Compose `Modifier` in its
  own composition (`modifier.toComposeUi()`), so elements with state
  (`rememberScrollState()`, the click interaction) keep it across recompositions. Key each
  element by value (`key(element)`), not by index.
- **Scope elements through a `CompositionLocal`.** `weight` and `align` need `RowScope`,
  `ColumnScope` or `BoxScope`. The container widget provides its scope to its content; an
  element outside its container is ignored. Keep the provided value stable (a `data class`
  around the scope), or every reader recomposes with the container.
- **Primitive and enum arguments.** `Double` for dp, ARGB `Long` for colors, `@RDMA` enums
  for alignments. An `@RDMA` value class (`Dp`, `Color`) costs one more crossing per value.
- **Unique method names** — members cannot be overloaded (`padding`, `paddingSymmetric`,
  `paddingEach`); defaults are allowed.

Widgets take `modifier: Modifier = Modifier()` as the first optional parameter, as in
Compose. Defaulted parameters must be trailing, so give the trailing lambda a default too —
`content: @Composable () -> Unit = {}`, `onClick: () -> Unit = {}` — the trailing-lambda
call syntax still binds it.

Each chain call is one synchronous call into the kernel on the plugin's thread, and the
chain is rebuilt on every recomposition of the code that builds it.

## `open` classes

The plugin may subclass an `open` `@RDMA` class and override its `open` methods. The
override is called both from the plugin and from kernel code — from any kernel thread; it
runs on the plugin's thread and an exception it throws reaches the kernel caller. Today an
override must have an expression body (`= expr`) and does not receive the method's
arguments when the kernel calls it. `suspend` methods cannot be `open`.

## Public API of a kernel module

A kernel module's non-`@RDMA` **concrete classes** must be `internal` or `private`: a
public non-`@RDMA` class could otherwise leak into an `@RDMA` signature. Interfaces,
objects and top-level `val`s may stay public (for example a `KernelServiceProvider`
interface and a `KernelServices` registry the app implements), as may the entry point
`registerComponent` placeholders of the `internal` module.

## Referencing another kernel module

An `@RDMA` signature may use an `@RDMA` type from another kernel module (a widget in
`:kernel:user:alice` taking a `Color` from `:kernel:internal`), as long as the module
depends on the owner through Gradle. The only check is that the referenced type is itself
`@RDMA`.

## State

Kernel state that plugins or other `@RDMA` code also work with must have **one home**. Keep it
behind `@RDMA` functions or an `@RDMA` class — the usual `getX`/`setX` pattern — rather than
reading a private variable from several places:

```kotlin
private var token: String? = null

@RDMA fun currentToken(): String? = token
@RDMA fun login(user: String, password: String) { token = /* … */ }
```

Everything that is not `@RDMA` — a private top-level variable, an `object`, a `lazy` value — is
**runtime-local**: like a `ThreadLocal`, but per runtime. When a hotfix moves some code that
touches it into a JS polyfill, that polyfill gets **its own copy**, with no synchronization, and
native code keeps the original. With the pattern above this never happens: the hotfixed `login`
reaches `token` through `currentToken`'s home in the native.

A dynamic release detects such a split and fails, naming the variable and the code on each side.
If separate copies are fine (a cache, a counter for logs), mark the variable — or its `object` —
`@RuntimeLocal`; the annotation changes nothing, it records the decision. An unchanged `val` of a
primitive, `String` or enum type never needs it. The fix has to be in place *before* the app
version you want to hotfix was built: an accessor added later is itself a polyfill on those apps.

For the same reason a hotfix changes behaviour, not the structure of an object: a changed
constructor, `init` block or field initializer, or a method change that touches a non-`@RDMA`
field of an existing class, needs an app update. To keep construction logic hotfixable, create
objects through an `@RDMA` factory function and keep the constructor thin.

## Changing a released kernel

Kernel changes reach users in two ways: with an app update (a *static* release), or as a
**hotfix** delivered to installed apps (a *dynamic* release, where the changed functions
run as JS polyfills). Not every change can be a hotfix; the release rejects those that
cannot and names the reason. See [hotfix_and_releases.md](hotfix_and_releases.md).

Remove a public `@RDMA` symbol only after a `@Deprecated` period: older plugins may still
call it.
