#!/usr/bin/env python3
"""Compare the same stand composition benchmark across two saved SDK builds.

Each input folder contains host.apk and/or host.app. Builds are interleaved,
first pairs are discarded, and each launch composes 100 rows over 20 updates.
Times come from ContentBench (integer milliseconds); this detects substantial
regressions, not nanosecond dispatch costs. No pass/fail threshold is inferred.
Android clears the stand test app; use a dedicated ANDROID_SERIAL=emulator-… .
iOS creates and removes a temporary simulator. No dynamic F is loaded.
"""
import argparse,json,os,re,statistics,subprocess,time
from pathlib import Path
p=argparse.ArgumentParser();p.add_argument('platform',choices=['android','ios']);p.add_argument('before',type=Path);p.add_argument('after',type=Path);p.add_argument('output',type=Path);p.add_argument('--pairs',type=int,default=6);p.add_argument('--spin',type=int,nargs='+',default=[0,50]);a=p.parse_args()
a.output.mkdir(parents=True,exist_ok=True)
folders={'before':a.before,'after':a.after};results=[];device=None;proc=None
pattern=re.compile(r'BENCH rows: first=(\d+)ms median=(\d+)ms min=(\d+)ms max=(\d+)ms')
def run(*argv,**kw):return subprocess.run(argv,check=kw.pop('check',True),timeout=kw.pop('timeout',90),capture_output=True,text=True,**kw)
def adb(*argv,**kw):return run('adb','-s',os.environ['ANDROID_SERIAL'],*argv,**kw)
def sim(*argv,**kw):return run('xcrun','simctl',*argv,**kw)
try:
 if a.platform=='ios':
  runtimes=json.loads(sim('list','devices','available','--json').stdout)['devices'];runtime=next(x for x in runtimes if '.iOS-' in x)
  device=sim('create','Kardman performance '+str(os.getpid()),'com.apple.CoreSimulator.SimDeviceType.iPhone-17',runtime).stdout.strip()
  sim('boot',device);sim('bootstatus',device,'-b',timeout=180)
 else:
  assert os.environ['ANDROID_SERIAL'].startswith('emulator-'), 'Use a dedicated test emulator'
  adb('wait-for-device')
  for _ in range(120):
   if adb('shell','getprop','sys.boot_completed').stdout.strip()=='1':break
   time.sleep(.5)
 for spin in a.spin:
  for pair in range(-1,a.pairs):
   order=['before','after'] if pair%2==0 else ['after','before']
   for version in order:
    name=f'{spin}-{pair}-{version}';log=a.output/(name+'.log');text=''
    if a.platform=='android':
     adb('install','-r',str(folders[version]/'host.apk'),timeout=120)
     adb('shell','am','force-stop','org.example');adb('shell','pm','clear','org.example');adb('logcat','-c')
     adb('shell','am','start','-W','-n','org.example/.MainActivity','--es','rdmaScreen','alice:counter/bench','--ei','rdmaSpinUs',str(spin))
     for _ in range(240):
      text=adb('logcat','-d','-s','RdmaRuntime','System.out','RDMA','AndroidRuntime','libc').stdout
      if pattern.search(text) or 'FATAL EXCEPTION:' in text or 'Fatal signal' in text:break
      time.sleep(.25)
     adb('shell','am','force-stop','org.example');log.write_text(text)
    else:
     app='com.example.rdmahermes.iosApp'
     sim('terminate',device,app,check=False);sim('uninstall',device,app,check=False)
     sim('install',device,str(folders[version]/'host.app'))
     with log.open('w') as out:
      proc=subprocess.Popen(['xcrun','simctl','launch','--console-pty',device,app],env=dict(os.environ,SIMCTL_CHILD_RDMA_SCREEN='alice:counter/bench',SIMCTL_CHILD_RDMA_SPIN_US=str(spin)),stdout=out,stderr=subprocess.STDOUT)
     for _ in range(240):
      text=log.read_text(errors='replace')
      if pattern.search(text) or proc.poll() is not None:break
      time.sleep(.25)
     sim('terminate',device,app,check=False);proc.wait(timeout=20);proc=None
    m=pattern.search(text);assert m,(name,text[-3000:])
    row=dict(spin=spin,pair=pair,version=version,first=int(m[1]),median=int(m[2]),min=int(m[3]),max=int(m[4]))
    results.append(row);(a.output/'raw.json').write_text(json.dumps(results,indent=2));print(row,flush=True)
 summary=[]
 for spin in a.spin:
  row={'spin':spin}
  for version in folders:
   data=[x['median'] for x in results if x['pair']>=0 and x['spin']==spin and x['version']==version]
   row[version]={'median_ms':statistics.median(data),'min_ms':min(data),'max_ms':max(data),'trials':data}
  row['change_percent']=(row['after']['median_ms']/row['before']['median_ms']-1)*100;summary.append(row)
 (a.output/'summary.json').write_text(json.dumps(summary,indent=2));print('SUMMARY',json.dumps(summary),flush=True)
finally:
 if device:
  sim('terminate',device,'com.example.rdmahermes.iosApp',check=False)
  if proc is not None:proc.wait(timeout=20)
  sim('shutdown',device,check=False);sim('delete',device,check=False)
