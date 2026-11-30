#!/usr/bin/env bash
set -euo pipefail

# End-to-end integration test for the plugin lifecycle (§7, §8, §9 of
# docs/compatibility.md), driven against the in-repo demo on an Android emulator.
#
# The 9 steps are each a `step_N_*` function; `main` runs them in order and any
# failure stops the whole run (fail-fast via `set -e` + `fail`).
#
#   ./tests/rdma-integration-tests/e2e/plugin-lifecycle.sh
#
# Requirements: a booted emulator (adb devices), the framework published to
# mavenLocal (done in step 1), and the Hermes compiler (third_party/bin/hermesc).

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
GRADLE="$ROOT_DIR/gradlew"
HERMESC="$ROOT_DIR/third_party/bin/hermesc"

STORE_URL="http://10.0.2.2:8080"   # emulator loopback to host
STORE_PORT=8080
APP_ID="org.example"
RESYNC_ACTION="org.example.rdma.RESYNC"

# Scratch state: the versioning directory lives under a fresh `mktemp` dir, so the
# repo is never mutated and every run starts from an empty changelog (idempotent).
IT_DIR="$(mktemp -d)"
VERSIONS_DIR="$IT_DIR/versions"
BUNDLES_DIR="$VERSIONS_DIR/bundles"
STORE_PID=""

# The plugin/user-module fixtures are in-repo modules (bake-in-app disabled for the plugin).
NEWPLUG=":tests:stand:plugin:itest:newplug"
NEWPLUG_SRC="$ROOT_DIR/tests/stand/plugin/itest/newplug/src/kotlin/com/example/plugin/itest/NewPlug.kt"
USER_ITEST_SRC="$ROOT_DIR/tests/stand/kernel/user/itest/src/commonMain/kotlin/com/example/kernel/user/itest/Itest.kt"
ALICE_TAGLINE_SRC="$ROOT_DIR/tests/stand/kernel/user/alice/src/commonMain/kotlin/com/example/kernel/user/alice/Tagline.kt"
HOTFIX_SRC="$ROOT_DIR/tests/stand/kernel/internal/src/commonMain/kotlin/com/example/kernel/internal/services/Hotfix.kt"


# ---------------------------------------------------------------------------
# helpers
# ---------------------------------------------------------------------------

fail() { echo "FAIL: $*" >&2; exit 1; }
step() { echo; echo "==== $* ===="; }

# Bundles are signed with the e2e test key; the stand app trusts its public key (rdma.toml).
RDMA_SIGNING_KEY="$(grep -v '^#' "$ROOT_DIR/tests/rdma-integration-tests/signing/test-signing-key.txt")"
export RDMA_SIGNING_KEY

run_gradle() { "$GRADLE" -p "$ROOT_DIR" --console=plain -PrdmaVersionsDir="$VERSIONS_DIR" "$@"; }

adb_dev() { adb devices | grep -q 'emulator-.*\sdevice' || fail "no emulator attached"; }

wait_logcat() { # wait_logcat <tag> <substring>
    local tag="$1" needle="$2" tries=0
    while [ $tries -lt 120 ]; do
        if adb logcat -d -s "$tag" 2>/dev/null | grep -q "$needle"; then return 0; fi
        sleep 0.5; tries=$((tries+1))
    done
    fail "timed out waiting for logcat $tag/$needle"
}

broadcast_resync() { # broadcast_resync <pluginId> <version> [builtAgainst]
    local id="$1" version="$2" builtAgainst="${3:-2}"
    adb shell am broadcast -a "$RESYNC_ACTION" --es pluginId "$id" --ei version "$version" --ei builtAgainst "$builtAgainst" >/dev/null
}

# Steps 4/8 rewrite fixture kernel sources in-place (Itest/Tagline/NewPlug) to stage
# store deliveries; un-restore they poison every later build in the repo. Save their
# working-tree content first and put it back on exit, so this script keeps its "the repo is
# never mutated" promise without discarding uncommitted edits.
FIXTURE_SOURCES=(
    tests/stand/kernel/user/alice/src/commonMain/kotlin/com/example/kernel/user/alice/Tagline.kt
    tests/stand/kernel/user/itest/src/commonMain/kotlin/com/example/kernel/user/itest/Itest.kt
    tests/stand/plugin/itest/newplug/src/kotlin/com/example/plugin/itest/NewPlug.kt
)
save_fixture_sources() {
    local i
    for i in "${!FIXTURE_SOURCES[@]}"; do
        cp "$ROOT_DIR/${FIXTURE_SOURCES[$i]}" "$IT_DIR/fixture-$i.orig"
    done
}
restore_fixture_sources() {
    [ -f "$IT_DIR/Hotfix.kt.orig" ] && cp "$IT_DIR/Hotfix.kt.orig" "$HOTFIX_SRC"
    local i
    for i in "${!FIXTURE_SOURCES[@]}"; do
        [ -f "$IT_DIR/fixture-$i.orig" ] && cp "$IT_DIR/fixture-$i.orig" "$ROOT_DIR/${FIXTURE_SOURCES[$i]}"
    done
}

store_start() {
    mkdir -p "$BUNDLES_DIR"
    (cd "$ROOT_DIR" && VERSIONS_DIR="$VERSIONS_DIR" PORT=$STORE_PORT \
        "$GRADLE" -p "$ROOT_DIR" :rdma-store:run --console=plain >"$IT_DIR/store.log" 2>&1) &
    STORE_PID=$!
    local tries=0
    while [ $tries -lt 120 ]; do
        curl -fsS "http://localhost:$STORE_PORT/health" >/dev/null 2>&1 && return 0
        sleep 0.5; tries=$((tries+1))
    done
    fail "store did not start (see $IT_DIR/store.log)"
}

store_stop() {
    [ -n "$STORE_PID" ] && kill "$STORE_PID" 2>/dev/null || true
    # The `:rdma-store:run` wrapper spawns a detached Java process; kill it directly.
    pkill -f "io.github.dendygrobovshik.kardman.store.MainKt" 2>/dev/null || true
}

store_reload() { # re-read changelog + releases + bundles after a release/step
    curl -fsS "http://localhost:$STORE_PORT/reload" >/dev/null
}

# Publishes a bundle into the store the way a release does: the bundle plus its gzip copy.
seed_bundle() {
    run_gradle :rdma-kernel-compiler-plugin:publishBundle -PversionsDir="$VERSIONS_DIR" -PbundleKey="$1" -PbundleFile="$2"
}

# Asserts the release published a signed polyfill of <kind> (f|r) for <module> into the store.
assert_polyfill() { # assert_polyfill <f|r> <module>
    python3 - "$VERSIONS_DIR" "$1" "$2" <<'PY' || fail "no published $2 polyfill ($1) in polyfills.json"
import json, os, sys
versions, kind, module = sys.argv[1:4]
index = json.load(open(os.path.join(versions, "polyfills.json")))
entries = index.get(kind, {}).get(module)
assert entries, f"no {kind} entry for {module}"
def refs(x):
    if isinstance(x, list): return x
    if isinstance(x, dict) and "hash" in x: return [x]
    return [r for v in x.values() for r in refs(v)]
for ref in refs(entries):
    for suffix in ("", ".gz", ".sig"):
        path = os.path.join(versions, "bundles", ref["hash"] + suffix)
        assert os.path.isfile(path), f"missing {path}"
print(f"published {kind} polyfill(s) for {module}: " + ", ".join(r["hash"][:12] for r in refs(entries)))
PY
}

# Runs a kernel release via scripts/release.sh (changelog write + polyfill bundle compilation).
release() { # release <command> <analysisJson> <polyfillOutDir>
    "$ROOT_DIR/scripts/release.sh" "$1" "$2" "$VERSIONS_DIR" "$3" "internal" ""
}

generation_release() { # generation_release <g> [alias]
    run_gradle ":rdma-kernel-compiler-plugin:generationRelease" \
        -Pgeneration="$1" -PversionsDir="$VERSIONS_DIR" -Palias="${2:-}" \
        -PrdmaPolicyFile="$IT_DIR/rdma.toml"
}

plugin_release() { # plugin_release <pluginJson> <bundlePath>  → prints "hash version" on one line
    local pluginJson="$1" bundle="$2"
    local out hash version
    out=$(run_gradle ":rdma-kernel-compiler-plugin:pluginRelease" \
        -PpluginJson="$pluginJson" -PversionsDir="$VERSIONS_DIR" -PgenerationBundles="g1=$bundle" \
        -PrdmaPolicyFile="$IT_DIR/rdma.toml")
    hash=$(echo "$out" | grep -oE "bundle [0-9a-f]{64}" | awk '{print $2}')
    version=$(echo "$out" | grep -oE "v[0-9]+" | head -1 | tr -d 'v')
    echo "$hash $version"
}

build_plugin_bundle() { # build_plugin_bundle <outHbc>  → compiles NEWPLUG js to hbc
    local out="$1"
    run_gradle "$NEWPLUG:jsProductionExecutableCompileSync"
    local js
    # The plugin's own module is the only JS not matching a shared dependency prefix.
    js=$(find "$ROOT_DIR/tests/stand/plugin/itest/newplug/build/compileSync" -name '*.js' \
        | grep -Ev '/(kotlin-|androidx-|compose-|kotlinx-|kotlin_)' | head -1)
    [ -n "$js" ] || fail "no plugin JS produced"
    "$HERMESC" -O -emit-binary -out "$out" "$js"
}

# ---------------------------------------------------------------------------
# steps
# ---------------------------------------------------------------------------

# 0) Static-release the kernel from an empty versions dir, so the app/plugin builds
# below have a changelog to read (`builtAgainstVersion()` fails without one).
step_0_static_release() {
    step "0: static release the kernel from empty versions"
    generation_release "g1" "legacy-single-generation"
    run_gradle :tests:stand:kernel:internal:compileAndroidMain
    release "static-release" "$ROOT_DIR/tests/stand/kernel/internal/build/generated/rdma/kernel_manifest_android.json" "$IT_DIR/polyfill-0"
    run_gradle :tests:stand:kernel:user:alice:compileAndroidMain
    release "static-release" "$ROOT_DIR/tests/stand/kernel/user/alice/build/generated/rdma/kernel_manifest_android.json" "$IT_DIR/polyfill-0"
}

# 1) Compile + launch the app (with the built-in kernel + plugins baked in).
step_1_build_and_launch_app() {
    step "1: build and launch app"
    "$ROOT_DIR/scripts/publish.sh"
    run_gradle :tests:stand:androidApp:assembleDebug
    adb install -r "$ROOT_DIR/tests/stand/androidApp/build/outputs/apk/debug/androidApp-debug.apk"
    adb logcat -c
    adb shell am force-stop "$APP_ID"
    adb shell am start -n "$APP_ID/.MainActivity" >/dev/null
    wait_logcat "RDMA" "Runtime ready"
    register_baked_plugin "alice:counter" "$ROOT_DIR/tests/stand/androidApp/src/main/assets/kotlin/RDMAHermes-tests-stand-plugin-alice-counter.hbc"
    register_baked_plugin "bob:services" "$ROOT_DIR/tests/stand/androidApp/src/main/assets/kotlin/RDMAHermes-tests-stand-plugin-bob-services.hbc"
}

register_baked_plugin() { # register_baked_plugin <pluginId> <hbc>
    local id="$1" hbc="$2"
    local json
    case "$id" in
        "alice:counter") json="$ROOT_DIR/tests/stand/plugin/alice/counter/build/generated/rdma/plugin.json" ;;
        "bob:services")  json="$ROOT_DIR/tests/stand/plugin/bob/services/build/generated/rdma/plugin.json" ;;
        *) fail "unknown baked plugin $id" ;;
    esac
    local hash version
    read -r hash version <<<"$(plugin_release "$json" "$hbc")"
    seed_bundle "$hash" "$hbc"
}

# 2) Add a new plugin (store-only; not baked into the app).
step_2_add_plugin() {
    step "2: add a store-delivered plugin"
    cat > "$NEWPLUG_SRC" <<'EOF'
package com.example.plugin.itest

import androidx.compose.runtime.Composable
import com.example.kernel.internal.Column
import com.example.kernel.internal.Text
import com.example.kernel.internal.registerComponent

@Composable
fun NewPlugContent() {
    Column {
        Text("NEWPLUG v1")
    }
}

fun main() {
    registerComponent("main") { NewPlugContent() }
}
EOF
    local hbc="$IT_DIR/newplug.hbc"
    build_plugin_bundle "$hbc"
    local hash version
    read -r hash version <<<"$(plugin_release "$ROOT_DIR/tests/stand/plugin/itest/newplug/build/generated/rdma/plugin.json" "$hbc")"
    seed_bundle "$hash" "$hbc"
    echo "released $NEWPLUG v$version ($hash)"
}

# 3) Load the new plugin into the already-running app via re-sync.
step_3_load_plugin_in_running_app() {
    step "3: re-sync loads the new plugin in the running app"
    store_reload
    broadcast_resync "itest:newplug" 0
    wait_logcat "RDMA" "updated itest:newplug -> v1"
    sleep 2
    adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
    adb shell cat /sdcard/ui.xml | grep -q "NEWPLUG v1" || fail "NEWPLUG v1 not rendered"
    # The bundle travelled gzip-compressed (the platform HTTP client asks for it and unpacks it).
    grep -q "served bundle .*, gzip)" "$IT_DIR/store.log" || fail "the store did not serve the bundle gzip-compressed"
}

# 4) Add a user kernel module + update the plugin to use it (dynamic release → F polyfill).
step_4_add_user_module_and_update_plugin() {
    step "4: add user kernel module + update plugin"
    cat > "$USER_ITEST_SRC" <<'EOF'
package com.example.kernel.user.itest

import io.github.dendygrobovshik.kardman.RDMA

@RDMA
fun itestPlaceholder(): String = "placeholder"

@RDMA
fun itestGreeting(): String = "hello-from-itest-kernel"
EOF
    run_gradle :tests:stand:kernel:user:itest:compileAndroidMain
    local analysis="$ROOT_DIR/tests/stand/kernel/user/itest/build/generated/rdma/kernel_manifest_android.json"
    local polyfillOut="$IT_DIR/polyfill-f"
    release "dynamic-release" "$analysis" "$polyfillOut"
    # The release itself built F for the running app's host and published it (polyfills.json).
    assert_polyfill f user_itest
    cat > "$NEWPLUG_SRC" <<'EOF'
package com.example.plugin.itest

import androidx.compose.runtime.Composable
import com.example.kernel.internal.Column
import com.example.kernel.internal.Text
import com.example.kernel.internal.registerComponent
import com.example.kernel.user.itest.itestGreeting

@Composable
fun NewPlugContent() {
    Column {
        Text("NEWPLUG v2: ${itestGreeting()}")
    }
}

fun main() {
    registerComponent("main") { NewPlugContent() }
}
EOF
    local hbc="$IT_DIR/newplug-v2.hbc"
    build_plugin_bundle "$hbc"
    local hash version
    read -r hash version <<<"$(plugin_release "$ROOT_DIR/tests/stand/plugin/itest/newplug/build/generated/rdma/plugin.json" "$hbc")"
    seed_bundle "$hash" "$hbc"
    echo "released $NEWPLUG v$version"
}

# 5) Load the updated bundles (plugin v2 + F polyfill) into the running app.
step_5_load_updated_bundles() {
    step "5: re-sync downloads updated plugin + F polyfill"
    store_reload
    broadcast_resync "itest:newplug" 1
    wait_logcat "RDMA" "updated itest:newplug -> v2"
    sleep 2
    adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
    adb shell cat /sdcard/ui.xml | grep -q "hello-from-itest-kernel" || fail "new kernel symbol not rendered"
}

# 6) Static release: bake the accumulated kernel into native, rebuild + relaunch.
step_6_static_release_new_app() {
    step "6: static release (bump H, bake native)"
    local analysis="$ROOT_DIR/tests/stand/kernel/user/itest/build/generated/rdma/kernel_manifest_android.json"
    release "static-release" "$analysis" "$IT_DIR/polyfill-s"
    run_gradle :tests:stand:androidApp:assembleDebug
    adb install -r "$ROOT_DIR/tests/stand/androidApp/build/outputs/apk/debug/androidApp-debug.apk"
    adb shell am force-stop "$APP_ID"
    # The buffer must be cleared before launch: `wait_logcat` matches the buffer, and
    # a stale "Runtime ready" from an earlier process would let the steps race ahead of
    # the freshly started app (whose re-sync may not have drained its one-shot
    # BundleLoadException yet).
    adb logcat -c
    adb shell am start -n "$APP_ID/.MainActivity" >/dev/null
    wait_logcat "RDMA" "Runtime ready"
}

# 7) Old plugin still works; the new kernel is now native (no F needed).
step_7_old_bundle_works_and_native_baked() {
    step "7: old bundle works, kernel baked in native"
    store_reload
    broadcast_resync "alice:counter" 1
    wait_logcat "RDMA" "current alice:counter v1"
    broadcast_resync "itest:newplug" 0
    sleep 2
    adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
    adb shell cat /sdcard/ui.xml | grep -q "hello-from-itest-kernel" || fail "native-baked symbol not rendered"
}

# 8) Remove a function present since step 1 (aliceTagline) and replace with a manual polyfill.
step_8_remove_native_function_add_manual_polyfill() {
    step "8: remove aliceTagline + manual polyfill (R)"
    cat > "$ALICE_TAGLINE_SRC" <<'EOF'
package com.example.kernel.user.alice

import io.github.dendygrobovshik.kardman.Polyfill

@Polyfill(`for` = "com.example.kernel.user.alice.aliceTagline")
internal fun aliceTagline_polyfill(): String = "alice-polyfill"
EOF
    run_gradle :tests:stand:kernel:user:alice:compileAndroidMain
    local analysis="$ROOT_DIR/tests/stand/kernel/user/alice/build/generated/rdma/kernel_manifest_android.json"
    local polyfillOut="$IT_DIR/polyfill-r"
    release "dynamic-release" "$analysis" "$polyfillOut"
    assert_polyfill r user_alice
}

# 9) The manual polyfill reaches the app and is evaluated (dispatch re-wiring).
step_9_manual_polyfill_delivered() {
    step "9: manual polyfill delivered and dispatched"
    store_reload
    broadcast_resync "alice:counter" 1
    # The R bundle (manual polyfill) is downloaded + evaluated by the client; the
    # registration on `RDMA_com_example_kernel_user_alice.aliceTagline` re-wires the call.
    local r_hash
    r_hash=$(python3 -c "import json;print(json.load(open('$VERSIONS_DIR/polyfills.json'))['r']['user_alice']['g1'][-1]['hash'])")
    wait_logcat "RDMA" "polyfill $r_hash evaluated"
}

# 10) Hotfix a native function (docs/design/runtime_rework.md §6): change only the body
# of `hotfixTarget` (internal module, baked natively since step 0; untouched by the steps above). The F polyfill carries just that
# function; its callers stay native. The plugin calls the native `callHotfixTarget`
# (Hermes thread) and composes the kernel widget `HotfixProbe` (UI thread); both
# native callers must run the hotfix through its slot.
step_10_hotfix_native_function() {
    step "10: hotfix a natively-called function (slot)"
    cp "$HOTFIX_SRC" "$IT_DIR/Hotfix.kt.orig"
    python3 - "$HOTFIX_SRC" <<'PY'
import sys
p = sys.argv[1]
s = open(p).read()
old = 'fun hotfixTarget(tag: String): String = "native-v1:$tag"'
assert old in s, "fixture changed"
open(p, "w").write(s.replace(old, 'fun hotfixTarget(tag: String): String = "hotfix-v2:$tag"'))
PY
    run_gradle :tests:stand:kernel:internal:compileAndroidMain
    local analysis="$ROOT_DIR/tests/stand/kernel/internal/build/generated/rdma/kernel_manifest_android.json"
    local polyfillOut="$IT_DIR/polyfill-hotfix"
    release "dynamic-release" "$analysis" "$polyfillOut"
    assert_polyfill f internal
    cat > "$NEWPLUG_SRC" <<'EOF'
package com.example.plugin.itest

import androidx.compose.runtime.Composable
import com.example.kernel.internal.Column
import com.example.kernel.internal.Text
import com.example.kernel.internal.registerComponent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.example.kernel.internal.services.HotfixProbe
import com.example.kernel.internal.services.callHotfixTarget
import com.example.kernel.internal.services.callHotfixTargetInBackground
import com.example.kernel.internal.services.holdPluginThread

@Composable
fun NewPlugContent() {
    var io by remember { mutableStateOf("pending") }
    var timeout by remember { mutableStateOf("pending") }
    LaunchedEffect(Unit) {
        // A background thread calls the hotfix: switches to the plugin thread and waits.
        callHotfixTargetInBackground("io") { result ->
            io = result
            // Now keep the plugin thread busy past the 5 s timeout: the second background
            // call must fail loudly instead of hanging.
            callHotfixTargetInBackground("timeout") { t -> timeout = t }
            holdPluginThread(6500)
        }
    }
    Column {
        Text("HOTFIX_HERMES " + callHotfixTarget())
        HotfixProbe()
        Text("IO_HOTFIX " + io)
        Text("IO_TIMEOUT " + timeout)
    }
}

fun main() {
    registerComponent("main") { NewPlugContent() }
}
EOF
    local hbc="$IT_DIR/newplug-v3.hbc"
    build_plugin_bundle "$hbc"
    local hash version
    read -r hash version <<<"$(plugin_release "$ROOT_DIR/tests/stand/plugin/itest/newplug/build/generated/rdma/plugin.json" "$hbc")"
    seed_bundle "$hash" "$hbc"
    echo "released $NEWPLUG v$version"
}

# 11) Both native callers observe the hotfix (without slots they render native-v1).
step_11_native_callers_run_hotfix() {
    step "11: native callers run the hotfix"
    store_reload
    broadcast_resync "itest:newplug" 2
    wait_logcat "RDMA" "updated itest:newplug -> v3"
    # The plugin deliberately keeps its thread busy past the 5 s timeout; meanwhile the UI
    # thread waits for it on recomposition and the screen cannot be dumped. Poll until the
    # timed-out background call has reported (the last marker to appear).
    local ui="" tries=0
    while [ $tries -lt 40 ]; do
        adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || true
        ui=$(adb shell cat /sdcard/ui.xml 2>/dev/null || true)
        echo "$ui" | grep -q "IO_TIMEOUT error:" && break
        sleep 1; tries=$((tries+1))
    done
    echo "$ui" | grep -q "HOTFIX_HERMES via-native(hotfix-v2:hermes)" \
        || fail "Hermes-thread native caller did not run the hotfix: $(echo "$ui" | grep -o 'HOTFIX_HERMES[^"]*')"
    echo "$ui" | grep -q "UI_HOTFIX hotfix-v2:ui" \
        || fail "UI-thread native caller did not run the hotfix: $(echo "$ui" | grep -o 'UI_HOTFIX[^"]*')"
    # Background thread (D5 = B): the call switches to the plugin thread and waits.
    echo "$ui" | grep -q "IO_HOTFIX hotfix-v2:io" \
        || fail "background-thread native caller did not run the hotfix: $(echo "$ui" | grep -o 'IO_HOTFIX[^"]*')"
    echo "$ui" | grep -q "IO_TIMEOUT error:.*timed out" \
        || fail "a background call blocked past the timeout did not fail loudly: $(echo "$ui" | grep -o 'IO_TIMEOUT[^"]*')"
}

# The plugin stays at v3 while the next cumulative F drops the override. Both native
# callers must go through their compiled implementations again, without restarting the app.
step_11b_revert_native_function() {
    step "11b: withdraw a kernel hotfix without publishing a plugin"
    cp "$IT_DIR/Hotfix.kt.orig" "$HOTFIX_SRC"
    run_gradle :tests:stand:kernel:internal:compileAndroidMain
    local analysis="$ROOT_DIR/tests/stand/kernel/internal/build/generated/rdma/kernel_manifest_android.json"
    release "dynamic-release" "$analysis" "$IT_DIR/polyfill-revert"
    store_reload
    broadcast_resync "itest:newplug" 3
    local ui="" tries=0
    while [ $tries -lt 40 ]; do
        adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || true
        ui=$(adb shell cat /sdcard/ui.xml 2>/dev/null || true)
        if echo "$ui" | grep -q "HOTFIX_HERMES via-native(native-v1:hermes)" &&
           echo "$ui" | grep -q "UI_HOTFIX native-v1:ui"; then
            return
        fi
        sleep 1; tries=$((tries+1))
    done
    fail "reverted kernel function did not switch back to native on both callers"
}

# 12) Release gate (runtime_rework §6.8): a change to a `suspend` callable cannot be
# hotfixed yet (its native call sites have no slot), so a dynamic release is refused.
step_12_release_gate_refuses_partial_hotfix() {
    step "12: release gate refuses a partial hotfix"
    python3 - "$HOTFIX_SRC" <<'PY'
import sys
p = sys.argv[1]
s = open(p).read()
old = 'suspend fun hotfixSuspendTarget(): String = "native-v1"'
assert old in s, "fixture changed"
open(p, "w").write(s.replace(old, 'suspend fun hotfixSuspendTarget(): String = "native-v2"'))
PY
    run_gradle :tests:stand:kernel:internal:compileAndroidMain
    local analysis="$ROOT_DIR/tests/stand/kernel/internal/build/generated/rdma/kernel_manifest_android.json"
    local out="$IT_DIR/gate.log"
    if release "dynamic-release" "$analysis" "$IT_DIR/polyfill-gate" >"$out" 2>&1; then
        fail "dynamic release of a suspend change was accepted"
    fi
    grep -q "hotfixSuspendTarget changed, but it is a suspend function" "$out" \
        || { tail -20 "$out" >&2; fail "release gate message missing"; }
}

# ---------------------------------------------------------------------------
# main
# ---------------------------------------------------------------------------

cleanup() {
    store_stop
    restore_fixture_sources
    rm -rf "$IT_DIR"
}
save_fixture_sources
trap cleanup EXIT

main() {
    adb_dev
    mkdir -p "$VERSIONS_DIR"

    store_start

    step_0_static_release
    step_1_build_and_launch_app
    step_2_add_plugin
    step_3_load_plugin_in_running_app
    step_4_add_user_module_and_update_plugin
    step_5_load_updated_bundles
    step_6_static_release_new_app
    step_7_old_bundle_works_and_native_baked
    step_8_remove_native_function_add_manual_polyfill
    step_9_manual_polyfill_delivered
    step_10_hotfix_native_function
    step_11_native_callers_run_hotfix
    step_11b_revert_native_function
    step_12_release_gate_refuses_partial_hotfix

    echo
    echo "ALL STEPS PASSED"
}

main "$@"
