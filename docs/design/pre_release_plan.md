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
# Pre-release roadmap

Updated: 2026-12-08. Proposed execution order for discussion; this document does not
introduce new compatibility or lifecycle decisions. It is the single place to track
the proposed work queue.
The backlog and audit in [runtime_rework.md](runtime_rework.md) retain historical
context; an old unchecked item there is not evidence that the issue still exists.

**Current focus:** KardmanHost session ownership (stage 3) and release preparation (stage 4).
**Verified:** state-write ordering, recomposition, Composable class methods and widget
Map/nullable primitive arguments on Android and iOS.
**Paused:** direct Flow/StateFlow and presentation creation.

## Destination

A developer can ship a static kernel, dynamically update its emulatable implementation,
and run supported old and new plugins on Android and iOS with predictable Kotlin
semantics. The first release has an explicit supported surface, a tested compatibility
window, and a defined way to activate updates in an embedded application.

## Agreed foundations

- A dynamic release is not a separate semantic category called “hotfix”. Every caller
  must reach the selected eligible `@RDMA` implementation, including native-only callers.
- F supplies forward implementations; R retains removed emulatable API for supported
  old plugins. Breaking type/signature changes must fail release validation.
- A changed eligible `@RDMA` class moves as a whole, including its own instance state,
  to Hermes. This is currently implemented for a restricted class subset, not every class.
- Updates must not replace a live object graph. The agreed direction is a fresh Kardman
  session, without migrating live state; the complete activation mechanism is pending.
- All user-kernel state belongs to the session, including native top-level state,
  Kotlin objects and companions. Recreating Hermes alone is insufficient.
- Screens in one session share Hermes and a common kernel API. Different
  `builtAgainstKernel` values do not give plugins separate kernel copies. Each
  composition uses its native Recomposer; there is no additional Hermes Recomposer,
  and no promise of one global Recomposer for the entire embedding application.
- `H` is the baked native kernel version; toolchain generation `G` is a separate
  binary compatibility axis. The common F/R plan must fit all selected plugins.
- Proxies do not promise cross-runtime `===`; no canonical identity registry is planned.

The detailed contract is in [compatibility.md](compatibility.md), especially §6.7 and
the session-restart direction in §8.5. Earlier descriptions of live `applyUpdates()`
must not be taken as a completed activation contract for whole-class replacement.

## Completed baseline

| Work | Evidence / remaining boundary |
|---|---|
| Package globals and distinct synthetic bridge names | Collision and arriving-replacement fixtures exist. |
| Ordinary Unit callbacks are synchronous; suspend native → Hermes dispatch works | Android/iOS coverage; cancellation forwards without joining remote `finally`. |
| Eligible whole-class replacement and retained R across kernel modules | Restricted class subset; session reset is still pending. |
| Composable dynamic implementations, Unit and value results | Native/plugin probes cover functions and eligible final methods, own state, remember, effects, recomposition and skipping. |
| Shared typed compilation for plugins and all F/R | `e184495`; 276 JVM/compiler/release tests. Native platform probes cover the selected cases, not a complete store-delivery rehearsal. |

## Execution order

| Stage | Scope | Exit criterion |
|---|---|---|
| **1. State semantics — verified** | Complete iOS writes outside composition on Hermes and send coalesced apply notifications on the main queue. | One HBC fails on the old iOS host and passes on the fixed host. Android also passes the write-order, collection mutation and recomposition probes. |
| **2. Finish the agreed bridge surface** | Composable methods of `@RDMA` classes; widget Map/nullable primitive gaps; targeted collection/component audits; separate default-argument design. | The agreed forms work on both platforms with old/new callers. Unsupported forms fail clearly. The supported API matrix and default rules are explicit. |
| **3. KardmanHost and session lifetime** | Define and implement stop/start inside an embedding app, including native kernel state. | Two successive sessions have fresh kernel/plugin state, no surviving Kardman work or callbacks into the old runtime, and no disruption to the embedding app's own UI/state. |
| **4. End-to-end release proof** | Exercise selection, delivery, activation and recovery as one system. | The compatibility/delivery matrix below passes on both platforms; no partial release becomes active. |
| **5. Direct Flow / StateFlow — paused** | Resume only after the state, class and lifecycle model is clear and the pause is lifted. | Both directions preserve collection/cancellation and immediate native `.value` reads, with release-compatibility tests. Decide whether this is in the first public API before freezing it. |
| **6. Release preparation and developer explanation** | Consolidate docs, performance evidence and a minimal example; then agree the presentation outline. | Docs match implemented guarantees and named limitations; the developer example runs on both platforms. Presentation creation starts only after outline agreement. |

### Stage 1 boundary

A queued iOS setter used to leave state unchanged when the caller immediately read it.
The setter and snapshot collection mutators now complete on Hermes outside composition.
Compose receives a coalesced apply notification on the UI thread. The probe runs 100
sequential increments, checks old values and errors returned by collection mutations, and
waits for recomposition. See [the state contract](../internals/compose_protocol.md#state).

### Stage 2 work items, taken one at a time

1. Verified Unit/value Composable methods on Android and iOS. The same V1 plugin HBC
   works with the V1 host and dynamic F, and with V2 baked in the host. Both native
   and plugin callers see the new body, access the receiver's state, and can omit
   a newly appended defaulted parameter. JVM checks also exercise the retained R.
2. Verified Map and nullable primitive widget arguments in the V1 host + F and V2
   native host scenarios on Android and iOS. Both callers distinguish explicit null
   from omission, with the same old plugin HBC. The probe crosses a nested Map and a
   Long beyond the exact range of JS numbers. Nonnullable scalars keep the unboxed
   call form.
3. Collection spot checks passed on Android and iOS during stage 1. The stand verified
   exact entry removal with duplicate map values, equality/hash interoperability, paired
   entries and recomposition from a nested state-backed sublist. Keep the batched
   iteration path and isolate any remaining failing case before changing it.
4. The iOS component registry fixture passed registration, replacement, rollback,
   unregistration and wrong-arity checks. Ordinary registration rendered on Android
   and iOS. The reported `TypeError: undefined is not a function` still needs a matching
   reproducer.
5. Design changes to existing default expressions separately. An old native `$default`
   may evaluate the old expression, including side effects, before dispatch. Appending
   trailing defaults and changing an existing expression are different scenarios.

For ordinary and suspend calls, selecting the implementation before evaluating defaults
would require the baked default-entry path to forward the original arguments and the
omission mask. The selected implementation would evaluate its defaults once, in order,
using the receiver and preceding arguments. A caller-supplied `null` would remain
distinct from an omission. Composable slots already receive a mask before Compose
evaluates its defaults. A host whose native entry has already computed the old default
cannot recover the omission from the value it sends. This is a design item. The release
gate and default dispatch policy have not changed.

For other shapes (richer class APIs, ordinary function-valued dispatch slots, open-class
override redesign), explicitly decide first-release scope. They must not enter the
current task incidentally.

### Stage 3 decisions and checks

Define the host/session API and ownership before coding. A stop must dispose Kardman-owned
composition subtrees, effects, background work, callbacks and native user-kernel state.
It must not stop a Recomposer or services owned by the embedding app. Object/companion/
top-level storage needs explicit compiler/runtime treatment. No live-state migration.

The Android entry currently starts Hermes through `std::call_once`. Both platforms
evaluate a staged batch in the existing runtime. A restart needs a separate process-level
bridge installation and a session-level runtime. It needs to stop accepting new calls,
dispose the UI and cancel session work while Hermes can still handle cleanup, then
release JS references and destroy the runtime on its own thread. The next session may
start after native kernel state is released. The public shape of resettable Kotlin
state and the ownership of kernel-launched background work still need a decision.

Test several screens and plugins compiled against different H in the same session,
then stop/start with a new coherent bundle plan. Simultaneous independent sessions are
not assumed to be a first-release requirement.

### Stage 4 compatibility and delivery matrix

- Exact retained old plugin HBC on newer native hosts, including actually executed R.
- New plugins on eligible old native hosts with F, with native and plugin callers.
- A kernel dynamic release with unchanged plugins and with zero plugins; changes called
  exclusively from native must arrive too. Retiring F must restore the baked version.
- Function/class/member signature validation, nullable/nested types and calling modes;
  removed API and its retained dependencies throughout the support window.
- First install, staged update, offline restart, missing/failed bundle and interrupted
  publication. Preparation/commit inputs and recovery must remain consistent.
- One shared F/R selection for concurrent plugins built against different H.
- Distinct toolchain generation handling with genuinely different pinned toolchains
  when testing cross-generation support; two labels for one compiler are insufficient.

Re-audit older store/client findings instead of assuming they remain broken. Define
which delivery/cache responsibilities ship in the SDK and which belong to the embedding
app; production store deployment is a separate deliverable, not an incidental runtime fix.

The store unit tests already cover host-only F selection, generation filtering and
transitive R dependencies. The host integration still needs to exercise those paths with
downloaded bytecode. Release preparation captures an analysis hash, but commit currently
reads the source snapshot for future R from the live tree after writing the index and
changelog. The snapshot must match the inputs used to prepare the release.

## Working discipline

- One active item. Before implementation, state the contract, boundaries and acceptance
  checks in a short paragraph; discuss genuinely unresolved semantics.
- Finish the item with relevant tests, Android/iOS verification, performance/size evidence
  where affected, documentation and a commit. Do not broaden testing without a reason.
- New findings go into this plan with evidence and status. Change priority only when
  they invalidate the active work or threaten an agreed semantic/compatibility guarantee.
- Keep **implemented**, **confirmed defect**, **needs reproduction**, **open design** and
  **deliberately unsupported** distinct. A passed fixture does not establish every case.
- Use representative workloads for timing, allocation, bridge-call and bundle-size
  checks. Emulator/simulator results do not establish physical-device performance.
- Direct Flow/StateFlow and presentation work remain paused as specified above. The
  separate application being rewritten on Kardman remains out of scope.

**Immediate next action:** settle how native kernel code declares state owned by
KardmanHost, and finish the release-source snapshot checks.
