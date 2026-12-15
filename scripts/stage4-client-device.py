#!/usr/bin/env python3
"""Receipt-safe operations for the independent Stage4 test client; never installs real consumers."""
import argparse,hashlib,json,subprocess,shlex
from pathlib import Path
p=argparse.ArgumentParser(description=__doc__);p.add_argument('--serial',required=True);p.add_argument('--adb',default='adb');p.add_argument('action',choices=['install','probe','hold','release','cleanup']);p.add_argument('--mode',default='denied');a=p.parse_args()
out=Path('.local/stage4/client');record=out/'installed.json';package='org.dom.iimodeli.stage4.client';adb=[a.adb,'-s',a.serial]
def shell(*args):return subprocess.check_output(adb+['shell',shlex.join(args)]).decode().strip()
def installed():
 p=subprocess.run(adb+['shell','pm','path',package],capture_output=True).stdout.decode().strip()
 return shell('sha256sum',p.removeprefix('package:')).split()[0] if p else None
if a.action=='install':
 assert installed() is None,'Refuse replacing an existing client'
 apk=out/'client.apk';subprocess.run(adb+['install','--no-incremental',str(apk)],check=True)
 digest=hashlib.file_digest(apk.open('rb'),'sha256').hexdigest();assert installed()==digest
 record.write_text(json.dumps({'serial':a.serial,'sha256':digest})+'\n')
else:
 receipt=json.loads(record.read_text());assert receipt['serial']==a.serial and installed()==receipt['sha256']
 if a.action=='cleanup':
  print(shell('am','force-stop',package));print(subprocess.check_output(adb+['uninstall',package]).decode());assert installed() is None;record.unlink()
 elif a.action=='release':print(shell('run-as',package,'touch','files/release'))
 else:
  shell('am','broadcast','--user','0','-n',package+'/org.dom.iimodeli.stage4.Warmup')
  if a.action=='hold':shell('run-as',package,'rm','-f','files/release','files/lease-open.json')
  raw=shell('am','instrument','--user','0','--no-restart','-w','-e','mode','hold' if a.action=='hold' else a.mode,package+'/org.dom.iimodeli.stage4.Probe');print(raw)
  with (out/'reports.jsonl').open('a') as f:f.write(json.dumps({'mode':a.action,'output':raw})+'\n')
  assert 'INSTRUMENTATION_CODE: 0' in raw and '"error"' not in raw
