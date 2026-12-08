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
# Threads and performance

The mental model in three sentences:

1. **The plugin is single-threaded.** All plugin code runs on one thread, the *Hermes
   thread*, and no other thread ever runs plugin code.
2. **A synchronous call from the plugin into the kernel runs on that same thread.** There
   is no thread switch — that is what keeps a call at about 12 µs — so while the kernel
   function runs, the plugin waits.
3. **Slow work belongs in `suspend` functions or behind callbacks.** Then it runs on the
   kernel's own threads and the plugin stays responsive.

## What this means for kernel code

Kernel code called synchronously from the plugin shares the thread with all plugin code
and its composition. If it blocks — network, disk, waiting for a lock or another
thread — the whole plugin stands still.

- **Synchronous `@RDMA` functions must be fast and never block.**
- **Slow work is `suspend`** (switch to `Dispatchers.IO` inside the kernel; the plugin
  awaits the result) **or takes a callback.** Network requests then run on IO, the plugin
  thread stays free, and nothing can deadlock.

  ```kotlin
  @RDMA
  suspend fun loadProfile(id: String): Profile = withContext(Dispatchers.IO) { api.profile(id) }
  ```

- **Don't touch main-thread-only APIs** (Android `View`s, `Toast`, UIKit) from a
  synchronous `@RDMA` function, and don't wait for the main thread there
  (`runBlocking(Dispatchers.Main)`); post to it from a coroutine instead. Writing Compose
  state (`MutableState`) is fine.
- **Native widgets are the exception:** their native `@Composable @RDMA` bodies run on
  the UI thread. A dynamically replaced body runs on Hermes and uses the active native
  composition through the rendezvous. Native composable content is invoked synchronously
  on the UI thread while that composition is active; it is not a queued event.
- **Ordinary callbacks into the plugin** are synchronous, including `() -> Unit`. They
  may be called from any kernel thread, but the caller waits for the Hermes invocation
  and receives its failure. Framework event delivery, such as Compose clicks, can use
  the explicit queued path.

## Hotfixes and locks

A hotfixed kernel function (see [hotfix_and_releases.md](hotfix_and_releases.md)) runs
as plugin code — on the Hermes thread — even when kernel code calls it. A call from a
background thread therefore switches to the Hermes thread and waits: a warning is logged
after 1 s, and after 5 s the caller gets an `RdmaException` instead of hanging.

So **don't hold a lock while calling an `@RDMA` function that may be hotfixed**, unless
you are sure: if the hotfix calls back into kernel code that needs the same lock, the two
threads wait for each other. In a plain app the same code would run on one thread and
simply re-enter the lock. Prefer `suspend` and callbacks; use locks only when you have
verified them under these conditions.

The same holds for kernel code calling an `open` method that a plugin overrides.

## What this means for plugin code

- A `suspend` function in the plugin does not move work off the thread; use the kernel
  for parallelism ([how_to_write_plugin.md](how_to_write_plugin.md#coroutines)).
- Each access to a kernel object is a crossing. Read a property once into a local when you
  use it in a loop.
- Iterating a kernel `List` or `Map` reads it in one crossing, not one per element;
  `list[i]` in an index loop is one crossing per call.

## Costs at a glance

| Operation | Cost |
|---|---|
| a call or property access on a kernel object | one crossing (~12 µs) |
| `for`/`map`/`forEach` over a kernel collection | one crossing plus element conversion |
| an ordinary callback from the kernel | synchronous Hermes invocation; caller waits |
| a widget call | one crossing plus a switch to the UI thread |

How the threads work inside: [threading.md](../internals/threading.md).

## Recomposition tracer

Plugin content is composed on the plugin thread, and every Composer operation it does
(a group, a `changed` check, a widget call) is a round trip to the UI thread, which costs
far more than a crossing. A plugin composable that runs more often than it needs to is
therefore the first thing to look for when plugin UI is slow. The recomposition tracer
counts how often each plugin composable runs and why:

```kotlin
RdmaDiagnostics.traceRecompositions(true)   // main thread; clears what was collected
// ... use the screen ...
RdmaDiagnostics.logRecompositionReport()    // logcat tag `RdmaTrace` (iOS: `RdmaTrace: ` lines)
val text = RdmaDiagnostics.recompositionReport()
RdmaDiagnostics.traceRecompositions(false)
```

```
com.x.Feed (Feed.kt:12): runs=4 first=1 restarts=3 byParent=0 self=3.1ms total=41.0ms
  restarted by: state@1a2b3c<Integer>, read in com.x.Feed (Feed.kt:12) x3
com.x.Banner (Banner.kt:20): runs=4 first=1 restarts=0 byParent=3 self=2.0ms total=9.8ms
  called again by: com.x.Feed (Feed.kt:12) x3
  changed params: #0 x2; none x1
```

Each run of a composable is one of:

- `first`: the first run of its place in the composition.
- `restarts`: it ran again because something it read changed. `restarted by` names the
  cause: a state (`state@<id><value type>`, with the composables that read it), a
  `lambda update` (a content lambda got new captures, so the composables it ran in run it
  again), or `invalidate()` (a kernel invalidated the scope).
- `byParent`: its caller ran again and called it. `changed params` lists the argument
  positions (`#0` is the first) that changed; `none` means it was called with the same
  arguments and still ran, which is worth a look (an unstable argument, a non-skippable
  function).

`self` and `total` are wall time on the plugin thread, without and with the composables it
called; they include the round trips to the UI thread. Tracing itself slows composition
down, so compare counts and causes, not timings, with an untraced run.

While off, the tracer costs nothing: Compose's own trace hooks in plugin code see no
tracer, and no kernel composition has an observer. Plugins see the tracer through their
bridge, so a plugin built before the tracer existed is not counted until it is rebuilt.

## Spin-wait

**Experimental.** During composition the UI thread and the plugin thread hand work to each
other many times per composable: every Composer operation of plugin code and every widget
call is a round trip between them. Each hand-off normally puts the waiting thread to sleep
and wakes it again, and those wake-ups are most of the cost of a round trip.

```kotlin
RdmaBridge.setSpinWaitMicros(50) // 0 = off, the default
```

With spin-wait on, a thread waiting for the other side first spins for up to the given
number of microseconds, checking whether the answer has arrived, and only then sleeps. An
answer that comes within that time costs no sleep and no wake-up. It can be switched at any
time, from any thread.

Measured on the stand's composition benchmark (100 rows of two texts recomposed 20 times,
median per recomposition; an Android emulator and an iOS simulator, so check on devices):

| Spin | Android | iOS |
|---|---|---|
| 0 (off) | 277 ms | 25 ms |
| 20 µs | 185 ms | — |
| 50 µs | 31 ms | 8 ms |
| 100 µs | 25 ms | 8 ms |

The price is CPU: while a rendezvous is in progress, the waiting thread keeps a core busy
instead of sleeping, which costs battery. Outside composition nothing spins. Measure the
gain, the battery and the frame times on your own screens before turning it on in a release.

On the stand: `adb shell am start ... --ei rdmaSpinUs 50` (Android),
`SIMCTL_CHILD_RDMA_SPIN_US=50` (iOS); the benchmark is the `alice:counter/bench` component
(`--es rdmaScreen alice:counter/bench`, `SIMCTL_CHILD_RDMA_SCREEN`).

## Composable dispatch regression check (2026-12-08)

The stand's unchanged `alice:counter/bench` composes 100 rows of two texts over 20
updates. Builds are interleaved in alternating order; one warm-up pair is discarded,
then six pairs are measured. The table reports the median of each build's six launch
medians, in milliseconds. The stand prints integer milliseconds: half-millisecond
aggregate differences are not sub-millisecond timer precision or proof of a speedup.
These are composition timings on an Android emulator / iOS simulator, not frame-time
or physical-device guarantees.

| Comparison | Spin off, before → after | Spin 50 µs, before → after |
|---|---|---|
| Android Debug: SDK before composable replacement → corrected implementation | 187 → 187.5 ms | 11 → 11 ms |
| iOS Debug: SDK before composable replacement → corrected implementation | 20.5 → 17.5 ms | 5 → 5.5 ms |
| iOS Release control: same corrected SDK with composable slots disabled → enabled | 16 → 15.5 ms | 2 → 2 ms |

The Debug iOS difference was not dismissed as zero cost. Inspection found an
out-of-line slot getter with a function prologue and GC safepoint. In Release,
LLVM inlines it: the kernel `Text` has atomic `ldar` instructions and no getter
call; the control without composable slots has neither. Native's normal field
access rules remain intact; experimental IR access/inlining changes are not used.
The Release control changes only slot eligibility, retaining identical runtime,
UI sources and plugin HBC. This isolates dispatch support from other SDK changes.
An atomic read and branch are still additional work; these tests do not prove zero
cost for every workload.

Timing alone missed a correctness/performance regression: stable native function and
content arguments acquired fresh JS wrappers, and native changed masks were discarded.
The stable-child probe initially ran six bodies instead of one on both platforms.
It now requires one body over five parent updates, then a second after a scalar
change, with callback/content-keyed remember and effects retained. The inverse matrix
also exposed fresh iOS native widget closures for one plugin block id. iOS now uses
composition-owned remembered wrappers, as Android already did. These are semantic
assertions, independent of noisy timing thresholds.

Use saved stand app folders (`host.apk` / `host.app`), with no replacement F loaded:

```sh
ANDROID_SERIAL=emulator-5554 python3 tests/rdma-integration-tests/e2e/composition-performance.py android /tmp/before /tmp/after /tmp/android-perf
python3 tests/rdma-integration-tests/e2e/composition-performance.py ios /tmp/before /tmp/after /tmp/ios-perf
```

The runner clears the dedicated Android stand app and creates/removes a temporary
iOS simulator. It preserves per-launch logs, raw measurements and a summary. Use
`--pairs N` and `--spin 0 50` to repeat a specific comparison. It does not infer a
pass/fail threshold from emulator timings.

## Shared F/R compilation check (2026-12-08)

All F/R now use the plugin's typed stubs and source preparation. Bridge value helpers
initialize once at bundle load; ordinary stubs no longer call their lazy getter on
every invocation. Inspection of optimized HBC for the stand's `recordComposableProbe`
calls confirms direct package lookup and `Call2`, without the previous helper `Call1`.
This is an instruction check, not a new timing benchmark or a universal performance
guarantee. Native dispatch and the UI rendezvous are unchanged.

The shared helpers add bundle code to paths that previously did not include them
(gzip figures use level 9):

| Stand F bundle | Before | After | Before gzip | After gzip |
|---|---:|---:|---:|---:|
| Suspend replacement | 51,188 B | 70,147 B | 18,182 B | 26,703 B |
| Composable replacement | 52,383 B | 51,830 B | 24,706 B | 24,426 B |

These are complete fixture bundles, not a per-call byte cost. The Compose path already
included shared helpers. Kernel state placement, release compatibility rules and the
native bridge protocol are unaffected by this compilation change.

The stand also exposed an existing iOS limitation: outside composition state writes
are queued to the main thread. A read-after-write probe on the unchanged native host
and old plugin observed a stale value in 100/100 attempts. This is separate
from compilation. The skipping test assigns parent ticks explicitly and awaits each
recomposition, so it checks five real updates independently of state readback.
The subsequent iOS fix commits the write on Hermes and queues the apply notification
on the UI thread. The state probe checks immediate reads and recomposition separately.
See [compose_protocol.md](../internals/compose_protocol.md#state).

The state-write fix was also checked with the same stand HBC on two iOS Debug simulator
hosts. Over four alternating pairs after warm-up, the median recomposition time moved
from 21.5 to 20 ms with spin off and from 5.5 to 5 ms with spin at 50 µs. The launch
medians overlap. This workload showed no slowdown.
