#!/usr/bin/env python3
"""Check a freshly built stand host (host.apk/host.app in work) on either platform.

Android needs ANDROID_SERIAL pointing to a dedicated emulator. iOS creates its own
temporary simulator. The injected HBC reproduces the async ABI of an older stub that
enters native after cancellation; normal Kotlin probes test callbacks and suspend.
"""
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time

platform, folder = sys.argv[1:]
work = Path(folder).resolve()
root = Path(__file__).resolve().parents[3]
markers = (
    'UNIT_CALLBACK_HERMES: OK', 'UNIT_CALLBACK_UI: OK', 'UNIT_CALLBACK_BACKGROUND: OK',
    'SUSPEND_ALREADY_CANCELLED: OK', 'SUSPEND_CANCEL_BEFORE_REGISTRATION: OK',
    'SUSPEND_DEFAULT_ERROR: OK', 'SUSPEND_KERNEL_CANCEL: cancelled=true',
    'SUSPEND_FN: sum=5', 'SUSPEND_METHOD: v=value-7', 'SUSPEND_ERR: caught=suspend boom',
    'SUSPEND_LIST: size=3 first=1', 'SUSPEND_MAP: size=2 b=2', 'SUSPEND_UNIT: ok',
    'SUSPEND_TIMEOUT_OK: result=null', 'SUSPEND_TIMEOUT_DONE: result=done',
)


def run(*args, **kwargs):
    return subprocess.run(args, check=kwargs.pop('check', True), timeout=kwargs.pop('timeout', 60), **kwargs)


def assert_log(text):
    for marker in markers:
        assert marker in text, 'Missing ' + marker
    assert 'FATAL EXCEPTION:' not in text and 'Fatal signal' not in text


source = work / ('cancelled-stub-' + platform + '.js')
bundle = work / ('cancelled-stub-' + platform + '.hbc')
source.write_text('''(function () {
    var abi = RDMA_com_example_kernel_internal_services;
    var counter = abi.rdmaZnew_CallbackCounter(0);
    for (var i = 0; i < 256; i++) {
        var fail = function () { throw new Error("cancelled continuation was delivered"); };
        var id = RDMA.registerContinuation(fail, fail);
        RDMA.cancelContinuation(id);
        abi.rdmaZasync_recordSuspendEntry(id, counter);
    }
    setTimeout(function () {
        if (counter.rdmaZget_value() !== 0) throw new Error("cancelled native body started");
        console.log("SUSPEND_CANCEL_BEFORE_REGISTRATION: OK");
    }, 100);
})();
''')
run(str(root / 'third_party/bin/hermesc'), '-O', '-emit-binary', '-out', str(bundle), str(source))

if platform == 'android':
    serial = os.environ['ANDROID_SERIAL']
    assert serial.startswith('emulator-'), 'Use a dedicated test emulator'

    def adb(*args, **kwargs):
        return run('adb', '-s', serial, *args, **kwargs)

    adb('install', '-r', str(work / 'host.apk'), timeout=120)
    adb('shell', 'am', 'force-stop', 'org.example')
    adb('shell', 'pm', 'clear', 'org.example')
    adb('push', str(bundle), '/data/local/tmp/rdma-cancelled-stub.hbc')
    adb('shell', 'run-as', 'org.example', 'mkdir', '-p', 'files/rdma')
    adb('shell', 'run-as', 'org.example', 'cp', '/data/local/tmp/rdma-cancelled-stub.hbc', 'files/rdma/cancelled-stub.hbc')
    adb('logcat', '-c')
    adb('shell', 'am', 'start', '-W', '-n', 'org.example/.MainActivity', '--es', 'rdmaScreen', 'bob:services/callback-semantics')
    text = ''
    for _ in range(120):
        text = adb('logcat', '-d', capture_output=True, text=True).stdout
        if all(marker in text for marker in markers) or 'FATAL EXCEPTION:' in text or 'Fatal signal' in text:
            break
        time.sleep(.5)
    (work / 'android.log').write_text(text)
    assert_log(text)
elif platform == 'ios':
    def sim(*args, **kwargs):
        return run('xcrun', 'simctl', *args, **kwargs)

    devices = json.loads(sim('list', 'devices', 'available', '--json', capture_output=True).stdout)['devices']
    runtime = next(key for key in devices if '.iOS-' in key)
    device = sim('create', 'Kardman Callback Semantics ' + str(os.getpid()),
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
        shutil.copy2(bundle, target / bundle.name)
        log = work / 'ios.log'
        with log.open('w') as output:
            proc = subprocess.Popen(['xcrun', 'simctl', 'launch', '--console-pty', device, app_id],
                env=dict(os.environ, SIMCTL_CHILD_RDMA_SCREEN='bob:services/callback-semantics'),
                stdout=output, stderr=subprocess.STDOUT)
        for _ in range(120):
            time.sleep(.5)
            text = log.read_text(errors='replace')
            if all(marker in text for marker in markers) or proc.poll() is not None:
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
print('PASS ' + platform + ' synchronous callbacks and suspend cancellation')
