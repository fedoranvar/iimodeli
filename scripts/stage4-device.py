#!/usr/bin/env python3
"""Install the reviewable GUI APK and record ownership/hash. Leaves it installed by design."""
import argparse,hashlib,json,subprocess
from pathlib import Path
p=argparse.ArgumentParser(description=__doc__);p.add_argument('--serial',required=True);p.add_argument('--adb',default='adb');p.add_argument('--apk',type=Path,default=Path('.local/artifacts/iimodeli-stage4.apk'));a=p.parse_args()
out=Path('.local/stage4');receipt=out/'installed.json';adb=[a.adb,'-s',a.serial];package='org.dom.iimodeli'
found=subprocess.run(adb+['shell','pm','path',package],capture_output=True);paths=found.stdout.decode().strip()
if paths:
 assert receipt.exists(),'Refuse replacing a pre-existing app without own receipt'
 old=json.loads(receipt.read_text());assert old['serial']==a.serial
 installed=subprocess.check_output(adb+['shell','sha256sum',paths.removeprefix('package:')]).decode().split()[0]
 assert installed==old['sha256'],'Installed APK changed'
subprocess.run(adb+['install','--no-incremental',*(['-r'] if paths else []),str(a.apk)],check=True)
path=subprocess.check_output(adb+['shell','pm','path',package]).decode().strip().removeprefix('package:')
digest=hashlib.file_digest(a.apk.open('rb'),'sha256').hexdigest();assert subprocess.check_output(adb+['shell','sha256sum',path]).decode().split()[0]==digest
receipt.write_text(json.dumps({'serial':a.serial,'package':package,'sha256':digest,'apk':str(a.apk),'keepInstalled':True},indent=2)+'\n')
print(receipt.read_text())
