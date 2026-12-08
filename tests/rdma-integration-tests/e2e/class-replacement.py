#!/usr/bin/env python3
"""Verify native and plugin callers use V2 on either platform.

Use a V1 host with replacement.hbc or a V2 native host without that bundle.

Android requires ANDROID_SERIAL pointing to a dedicated booted test emulator.
iOS creates and removes its own temporary simulator. Run prepare-class-replacement.sh
first. Artifacts and logs stay in the supplied work directory.
"""
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time

platform, folder = sys.argv[1:3]
scenario = sys.argv[3] if len(sys.argv) > 3 else "class"
work = Path(folder).resolve()
bundle = work / 'replacement.hbc'
if scenario == "suspend":
    markers = ('SUSPEND_REPLACEMENT_NATIVE: OK', 'SUSPEND_REPLACEMENT_PLUGIN: OK',
               'SUSPEND_CLASS_INIT: suspend-js-v2')
    screen = 'bob:services/suspend-replacement'
    forbidden = 'SUSPEND_CLASS_INIT: suspend-native-v1'
elif scenario == "composable":
    markers = ('COMPOSABLE_REPLACEMENT_NATIVE: OK', 'COMPOSABLE_REPLACEMENT_PLUGIN: OK')
    screen = 'bob:services/composable-replacement'
    forbidden = None
else:
    assert scenario == "class"
    markers = ('CLASS_REPLACEMENT_UI: OK', 'CLASS_REPLACEMENT: OK',
               'CLASS_REPLACEMENT_INIT: class-hermes-v2')
    screen = 'bob:services/class-replacement'
    forbidden = 'CLASS_REPLACEMENT_INIT: class-native-v1'

def run(*args, **kwargs):
    return subprocess.run(args, check=kwargs.pop('check', True), timeout=kwargs.pop('timeout', 60), **kwargs)

def assert_log(text):
    failures = [line for line in text.splitlines() if ("JS(error):" in line and "suspend plugin:" in line) or ('COMPOSABLE_REPLACEMENT_' in line and '_FAILED:' in line)]
    assert not failures, "\n".join(failures)
    for marker in markers:
        assert marker in text, 'Missing ' + marker
    if forbidden is not None: assert forbidden not in text, 'Old native initializer ran'

if platform == 'android':
    serial = os.environ['ANDROID_SERIAL']
    assert serial.startswith('emulator-'), 'Use a dedicated test emulator'
    def adb(*args, **kwargs):
        return run('adb', '-s', serial, *args, **kwargs)
    adb('install', '-r', str(work / 'host.apk'), timeout=120)
    adb('shell', 'am', 'force-stop', 'org.example')
    # This is the stand test app; reset its dev bundles before the cold-start test.
    adb('shell', 'pm', 'clear', 'org.example')
    if bundle.exists():
        adb('push', str(bundle), '/data/local/tmp/rdma-class-replacement.hbc')
        adb('shell', 'run-as', 'org.example', 'mkdir', '-p', 'files/rdma')
        adb('shell', 'run-as', 'org.example', 'cp', '/data/local/tmp/rdma-class-replacement.hbc', 'files/rdma/replacement.hbc')
    adb('logcat', '-c')
    adb('shell', 'am', 'start', '-W', '-n', 'org.example/.MainActivity', '--es', 'rdmaScreen', screen)
    text = ''
    for _ in range(120):
        text = adb('logcat', '-d', capture_output=True, text=True).stdout
        if all(marker in text for marker in markers) or 'FATAL EXCEPTION:' in text or 'Fatal signal' in text or 'JS(error): IllegalStateException: suspend plugin:' in text or '_FAILED:' in text:
            break
        time.sleep(.5)
    (work / 'android.log').write_text(text)
    assert_log(text)
elif platform == 'ios':
    def sim(*args, **kwargs):
        return run('xcrun', 'simctl', *args, **kwargs)
    devices = json.loads(sim('list', 'devices', 'available', '--json', capture_output=True).stdout)['devices']
    runtime = next(key for key in devices if '.iOS-' in key)
    device = sim('create', 'Kardman Class Replacement ' + str(os.getpid()),
                 'com.apple.CoreSimulator.SimDeviceType.iPhone-17', runtime, capture_output=True, text=True).stdout.strip()
    app_id = 'com.example.rdmahermes.iosApp'
    proc = None
    try:
        sim('boot', device)
        sim('bootstatus', device, '-b', timeout=180, stdout=subprocess.DEVNULL)
        sim('install', device, str(work / 'host.app'))
        data = Path(sim('get_app_container', device, app_id, 'data', capture_output=True, text=True).stdout.strip())
        target = data / 'Documents/rdma'
        target.mkdir(parents=True, exist_ok=True)
        if bundle.exists(): shutil.copy2(bundle, target / 'replacement.hbc')
        log = work / 'ios.log'
        with log.open('w') as output:
            proc = subprocess.Popen(['xcrun', 'simctl', 'launch', '--console-pty', device, app_id],
                env=dict(os.environ, SIMCTL_CHILD_RDMA_SCREEN=screen),
                stdout=output, stderr=subprocess.STDOUT)
        for _ in range(120):
            time.sleep(.5)
            text = log.read_text(errors='replace')
            if all(marker in text for marker in markers) or proc.poll() is not None or 'JS(error): IllegalStateException: suspend plugin:' in text or '_FAILED:' in text:
                break
        assert_log(text)
    finally:
        sim('terminate', device, app_id, check=False, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        if proc is not None:
            proc.wait(timeout=15)
        sim('shutdown', device, check=False, stdout=subprocess.DEVNULL)
        sim('delete', device)
else:
    raise ValueError('Expected android or ios')
print('PASS ' + platform + ' ' + scenario + ' replacement')
