#!/usr/bin/env bash
set -euo pipefail

# Build a V1 native host/plugin and a V2 dynamic release, without applying updates
# to a live runtime. Published framework artifacts and hermesc must be available.
# Usage: prepare-suspend-replacement.sh <android|ios|both> <fresh-work-directory>
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
PLATFORM="${1:?expected android, ios or both}"
WORK="${2:?expected a fresh work directory}"
case "$PLATFORM" in android|ios|both) ;; *) exit 2 ;; esac
mkdir -p "$WORK"
WORK="$(cd "$WORK" && pwd -P)"
VERSIONS="$WORK/versions"
[ ! -e "$VERSIONS" ] || { echo "Use a fresh work directory" >&2; exit 2; }
cd "$ROOT"
g() { ./gradlew --offline --console=plain --no-configuration-cache -PrdmaVersionsDir="$VERSIONS" "$@"; }
g :rdma-kernel-compiler-plugin:generationRelease -Pgeneration=g1 -PversionsDir="$VERSIONS" \
    -Palias=legacy-single-generation -PrdmaPolicyFile="$ROOT/rdma.toml"
g :tests:stand:kernel:internal:compileAndroidMain :tests:stand:kernel:user:alice:compileAndroidMain :tests:stand:kernel:user:itest:compileAndroidMain
for module in internal user/alice user/itest; do
    plan="$WORK/static-${module##*/}"
    g :rdma-kernel-compiler-plugin:staticRelease \
        -PanalysisJson="$ROOT/tests/stand/kernel/$module/build/generated/rdma/kernel_manifest_android.json" \
        -PpolyfillOutDir="$plan" -PversionsDir="$VERSIONS"
    g :rdma-kernel-compiler-plugin:commitRelease -PworkDir="$plan" -PversionsDir="$VERSIONS"
done
if [ "$PLATFORM" != ios ]; then
    g :tests:stand:androidApp:assembleDebug
    cp tests/stand/androidApp/build/outputs/apk/debug/androidApp-debug.apk "$WORK/host.apk"
fi
if [ "$PLATFORM" != android ]; then
    g :tests:stand:iosApp:linkDebugFrameworkIosSimulatorArm64 :tests:stand:iosApp:aotCompileJsCAbi
    # Reuse the stand's Swift launcher, replacing the complete framework and HBC set.
    python3 - "$ROOT" "$WORK" <<'PY'
from pathlib import Path
import shutil, subprocess, sys
root, work = map(Path, sys.argv[1:])
base = root / 'tests/stand/iosApp/build/ios-e2e-derived/Build/Products/Debug-iphonesimulator/KardmanDemo.app'
app = work / 'host.app'
shutil.copytree(base, app)
framework = app / 'Frameworks/iosApp.framework'
shutil.rmtree(framework)
shutil.copytree(root / 'tests/stand/iosApp/build/bin/iosSimulatorArm64/debugFramework/iosApp.framework', framework)
for old in app.glob('*.hbc'): old.unlink()
for source in (root / 'tests/stand/iosApp/build/generated/rdma/hbc').iterdir():
    if source.suffix == '.hbc' or source.name == 'rdma-modules.json': shutil.copy2(source, app / source.name)
subprocess.run(['codesign', '--force', '--deep', '--sign', '-', str(app)], check=True)
PY
fi
SOURCE="$ROOT/tests/stand/kernel/internal/src/commonMain/kotlin/com/example/kernel/internal/services/SuspendReplacementProbe.kt"
cp "$SOURCE" "$WORK/original.kt"
trap 'cp "$WORK/original.kt" "$SOURCE"' EXIT
python3 - "$SOURCE" <<'PY'
from pathlib import Path
import sys
p=Path(sys.argv[1]); text=p.read_text()
assert 'suspend-native-v1' in text and 'return n + 1' in text
text=text.replace('return n + 1', 'return n + 100').replace('): Int = n + 1', '): Int = n + 100')
text=text.replace('return nativeReplacementPrice(n) + 1', 'return nativeReplacementPrice(n) + 100')
text=text.replace('return value + 1L', 'return value + 100L').replace('return SuspendReplacementCounter(30)', 'return SuspendReplacementCounter(40)')
text=text.replace('listOf(1, 2)', 'listOf(100, 200)').replace('mapOf("version" to 1)', 'mapOf("version" to 2)')
text=text.replace('value += delta + 1', 'value += delta + 100').replace('suspend-native-v1', 'suspend-js-v2')
text=text.replace('suspend fun replacementUnit(token: String) { delay(5)', 'suspend fun replacementUnit(token: String) { delay(6)')
p.write_text(text)
PY
g :tests:stand:kernel:internal:compileAndroidMain
scripts/release.sh dynamic-release \
    "$ROOT/tests/stand/kernel/internal/build/generated/rdma/kernel_manifest_android.json" \
    "$VERSIONS" "$WORK/dynamic"
python3 - "$WORK" <<'PY'
from pathlib import Path
import json, shutil, sys
work=Path(sys.argv[1]); plan=json.loads((work/'dynamic/plan.json').read_text())
assert len(plan['f']) == 1, plan
shutil.copy2(Path(plan['f'][0]['dir'])/'g1.hbc', work/'replacement.hbc')
PY
