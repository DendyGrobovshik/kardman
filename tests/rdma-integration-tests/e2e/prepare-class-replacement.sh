#!/usr/bin/env bash
set -euo pipefail

# Builds a V1 host and plugin, then a V2 class-only dynamic release. No live objects
# are migrated. Requires framework artifacts published to mavenLocal and hermesc.
# Usage: prepare-class-replacement.sh <android|ios|both> <fresh-work-directory>
# Then: python3 class-replacement.py <android|ios> <work-directory>
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
PLATFORM="${1:?expected android, ios or both}"
WORK_DIR="${2:?expected a fresh work directory}"
case "$PLATFORM" in android|ios|both) ;; *) exit 2 ;; esac
mkdir -p "$WORK_DIR"
WORK_DIR="$(cd "$WORK_DIR" && pwd)"
VERSIONS_DIR="$WORK_DIR/versions"
[ ! -e "$VERSIONS_DIR" ] || { echo "Use a fresh work directory" >&2; exit 2; }
cd "$ROOT_DIR"
g() { ./gradlew --console=plain --no-configuration-cache -PrdmaVersionsDir="$VERSIONS_DIR" "$@"; }
g :rdma-kernel-compiler-plugin:generationRelease -Pgeneration=g1 -PversionsDir="$VERSIONS_DIR" \
    -Palias=legacy-single-generation -PrdmaPolicyFile="$ROOT_DIR/rdma.toml"
g :tests:stand:kernel:internal:compileAndroidMain :tests:stand:kernel:user:alice:compileAndroidMain :tests:stand:kernel:user:itest:compileAndroidMain
for module in internal user/alice user/itest; do
    internal=""; [ "$module" != internal ] || internal=internal
    plan="$WORK_DIR/static-${module##*/}"
    g :rdma-kernel-compiler-plugin:staticRelease \
        -PanalysisJson="$ROOT_DIR/tests/stand/kernel/$module/build/generated/rdma/kernel_manifest_android.json" \
        -PpolyfillOutDir="$plan" -PversionsDir="$VERSIONS_DIR" -PinternalModules="$internal"
    g :rdma-kernel-compiler-plugin:commitRelease -PworkDir="$plan" -PversionsDir="$VERSIONS_DIR"
done
if [ "$PLATFORM" != ios ]; then
    g :tests:stand:androidApp:assembleDebug
    cp tests/stand/androidApp/build/outputs/apk/debug/androidApp-debug.apk "$WORK_DIR/host.apk"
fi
if [ "$PLATFORM" != android ]; then
    ORG_GRADLE_PROJECT_rdmaVersionsDir="$VERSIONS_DIR" xcodebuild \
        -project tests/stand/iosApp/iosApp.xcodeproj -scheme iosApp -sdk iphonesimulator \
        -destination 'generic/platform=iOS Simulator' -derivedDataPath "$WORK_DIR/xcode" build
    cp -R "$WORK_DIR/xcode/Build/Products/Debug-iphonesimulator/KardmanDemo.app" "$WORK_DIR/host.app"
fi
CLASS_SOURCE="$ROOT_DIR/tests/stand/kernel/internal/src/commonMain/kotlin/com/example/kernel/internal/services/ReplacementCounter.kt"
cp "$CLASS_SOURCE" "$WORK_DIR/original.kt"
trap 'cp "$WORK_DIR/original.kt" "$CLASS_SOURCE"' EXIT
python3 - "$CLASS_SOURCE" <<'PY'
from pathlib import Path
import sys
p = Path(sys.argv[1])
s = p.read_text()
assert 'class-native-v1' in s and 'private var increments' not in s
s = s.replace('private var operations: Int = 0', 'private var operations: Int = 0\n    private var increments: Int = 0')
s = s.replace('value + adjustment + operations', 'value + adjustment + increments')
s = s.replace('operations++', 'increments++').replace('class-native-v1', 'class-hermes-v2')
p.write_text(s)
PY
# Separate invocations: release materialization must see the freshly compiled V2
# manifest AND the unchanged V2 source until all polyfill sources are captured.
g :tests:stand:kernel:internal:compileAndroidMain
scripts/release.sh dynamic-release \
    "$ROOT_DIR/tests/stand/kernel/internal/build/generated/rdma/kernel_manifest_android.json" \
    "$VERSIONS_DIR" "$WORK_DIR/dynamic" internal
python3 - "$WORK_DIR" <<'PY'
from pathlib import Path
import json, shutil, sys
work = Path(sys.argv[1])
plan = json.loads((work / 'dynamic/plan.json').read_text())
assert len(plan['f']) == 1, plan
shutil.copy2(Path(plan['f'][0]['dir']) / 'g1.hbc', work / 'replacement.hbc')
PY
