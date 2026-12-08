#!/usr/bin/env bash
set -euo pipefail

# After prepare-suspend-replacement.sh, bake V2 and keep the V1 plugin HBC unchanged.
# The output native-v2/ deliberately contains no dynamic replacement bundle.
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
PLATFORM="${1:?expected android, ios or both}"
WORK="$(cd "${2:?expected prepared work directory}" && pwd -P)"
case "$PLATFORM" in android|ios|both) ;; *) exit 2 ;; esac
cd "$ROOT"
source "$ROOT/scripts/android-sdk.sh"
ensure_android_sdk "$ROOT"
VERSIONS="$WORK/versions"
SOURCE="$ROOT/tests/stand/kernel/internal/src/commonMain/kotlin/com/example/kernel/internal/services/SuspendReplacementProbe.kt"
cp "$SOURCE" "$WORK/before-native-v2.kt"
trap 'cp "$WORK/before-native-v2.kt" "$SOURCE"' EXIT
python3 - "$SOURCE" "$WORK/original.kt" <<'PY'
from pathlib import Path
import sys
p=Path(sys.argv[1]); text=p.read_text()
assert text == Path(sys.argv[2]).read_text(), 'Fixture changed; prepare a fresh scenario'
text=text.replace('return n + 1', 'return n + 100').replace('): Int = n + 1', '): Int = n + 100')
text=text.replace('return nativeReplacementPrice(n) + 1', 'return nativeReplacementPrice(n) + 100')
text=text.replace('return value + 1L', 'return value + 100L').replace('return SuspendReplacementCounter(30)', 'return SuspendReplacementCounter(40)')
text=text.replace('listOf(1, 2)', 'listOf(100, 200)').replace('mapOf("version" to 1)', 'mapOf("version" to 2)')
text=text.replace('value += delta + 1', 'value += delta + 100').replace('suspend-native-v1', 'suspend-js-v2')
text=text.replace('suspend fun replacementUnit(token: String) { delay(5)', 'suspend fun replacementUnit(token: String) { delay(6)')
p.write_text(text)
PY
g() { ./gradlew --offline --console=plain --no-configuration-cache -PrdmaVersionsDir="$VERSIONS" "$@"; }
g :tests:stand:kernel:internal:compileAndroidMain
scripts/release.sh static-release \
    "$ROOT/tests/stand/kernel/internal/build/generated/rdma/kernel_manifest_android.json" \
    "$VERSIONS" "$WORK/static-v2-release"
OUT="$WORK/native-v2"
mkdir -p "$OUT"
if [ "$PLATFORM" != ios ]; then
    g :tests:stand:androidApp:assembleDebug
    python3 - "$ROOT" "$WORK" <<'PY'
from pathlib import Path
import os, shutil, subprocess, sys, zipfile
root, work = map(Path, sys.argv[1:]); out=work/'native-v2'
sdk=Path(os.environ.get('ANDROID_HOME') or os.environ.get('ANDROID_SDK_ROOT') or Path(shutil.which('adb')).resolve().parent.parent)
tools=sorted((sdk/'build-tools').iterdir())[-1]
unsigned=out/'unsigned.apk'; aligned=out/'aligned.apk'
new=root/'tests/stand/androidApp/build/outputs/apk/debug/androidApp-debug.apk'
with zipfile.ZipFile(work/'host.apk') as old, zipfile.ZipFile(new) as current, zipfile.ZipFile(unsigned,'w') as target:
    for entry in current.infolist():
        name=entry.filename
        if name.upper() == 'META-INF/MANIFEST.MF' or (name.startswith('META-INF/') and name.upper().endswith(('.SF','.RSA','.DSA','.EC'))): continue
        data=old.read(name) if name.startswith('assets/kotlin/') and name in old.namelist() else current.read(name)
        target.writestr(entry,data)
subprocess.run([str(tools/'zipalign'),'-P','16','-f','4',str(unsigned),str(aligned)],check=True)
subprocess.run([str(tools/'apksigner'),'sign','--ks',str(Path.home()/'.android/debug.keystore'),
    '--ks-key-alias','androiddebugkey','--ks-pass','pass:android','--key-pass','pass:android',
    '--out',str(out/'host.apk'),str(aligned)],check=True)
with zipfile.ZipFile(work/'host.apk') as old, zipfile.ZipFile(out/'host.apk') as new:
    for name in old.namelist():
        if name.startswith('assets/kotlin/') and name.endswith('.hbc'): assert old.read(name) == new.read(name),name
PY
fi
if [ "$PLATFORM" != android ]; then
    g :tests:stand:iosApp:linkDebugFrameworkIosSimulatorArm64
    python3 - "$ROOT" "$WORK" <<'PY'
from pathlib import Path
import shutil, subprocess, sys
root,work=map(Path,sys.argv[1:]); app=work/'native-v2/host.app'
if app.exists(): shutil.rmtree(app)
shutil.copytree(work/'host.app',app)
framework=app/'Frameworks/iosApp.framework'; shutil.rmtree(framework)
shutil.copytree(root/'tests/stand/iosApp/build/bin/iosSimulatorArm64/debugFramework/iosApp.framework',framework)
subprocess.run(['codesign','--force','--deep','--sign','-',str(app)],check=True)
for source in (work/'host.app').glob('*.hbc'): assert source.read_bytes() == (app/source.name).read_bytes()
PY
fi
