#!/usr/bin/env python3
"""Receipt-checked Stage3 device operations. No settings or system permission grants."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import shlex
import subprocess

p=argparse.ArgumentParser(description=__doc__)
p.add_argument('--serial',required=True)
p.add_argument('--adb',default='adb')
p.add_argument('--role',choices=['host','solo'],required=True)
p.add_argument('action',choices=['install','update','probe','launch','kill','cleanup'])
p.add_argument('--mode',default='state')
a=p.parse_args()
root=Path(__file__).resolve().parents[1]; out=root/'.local/stage3'
pkg='org.dom.iimodeli.stage3.'+a.role
receipt=out/'created.json'
created=json.loads(receipt.read_text()) if receipt.exists() else {}
def adb(*args): return subprocess.check_output([a.adb,'-s',a.serial,*map(str,args)]).decode().strip()
def shell(*args): return adb('shell',shlex.join(map(str,args)))
def installed_sha():
    found=subprocess.run([a.adb,'-s',a.serial,'shell','pm','path',pkg],capture_output=True,check=False)
    assert found.returncode in (0,1) and not found.stderr, found.stderr
    paths=found.stdout.decode().strip().splitlines()
    if not paths: return None
    assert len(paths)==1 and paths[0].startswith('package:')
    return shell('sha256sum',paths[0][8:]).split()[0]
if a.action in ('install','update'):
    if a.action=='install':
        assert installed_sha() is None, 'Refuse replacing existing package'
    else:
        assert pkg in created and created[pkg]['serial']==a.serial and installed_sha()==created[pkg]['sha256'], 'Refuse updating without matching own receipt'
    apk=out/a.role/'app.apk'
    digest=hashlib.file_digest(apk.open('rb'),'sha256').hexdigest()
    print(adb('install','--no-incremental',*(['-r'] if a.action=='update' else []),apk))
    assert installed_sha()==digest
    created[pkg]={'serial':a.serial,'sha256':digest}
    receipt.write_text(json.dumps(created,indent=2)+'\n')
else:
    assert pkg in created and created[pkg]['serial']==a.serial, 'No own-install receipt'
    assert installed_sha()==created[pkg]['sha256'], 'Installed APK changed'
    if a.action=='probe':
        shell('am','broadcast','--user','0','-n',pkg+'/org.dom.iimodeli.stage3.Warmup')
        raw=shell('am','instrument','--user','0','--no-restart','-w','-e','mode',a.mode,pkg+'/org.dom.iimodeli.stage3.Probe')
        print(raw)
        with (out/'device.jsonl').open('a') as f: f.write(json.dumps({'serial':a.serial,'role':a.role,'mode':a.mode,'output':raw})+'\n')
        report=json.loads(next(line.split('result=',1)[1] for line in raw.splitlines() if line.startswith('INSTRUMENTATION_RESULT: result=')))
        assert 'INSTRUMENTATION_CODE: 0' in raw and 'error' not in report
    elif a.action=='launch': print(shell('am','start','--user','0','-n',pkg+'/org.dom.iimodeli.stage3.Launcher'))
    elif a.action=='kill':
        pid=shell('pidof',pkg)
        assert re.fullmatch(r'\d+',pid),pid
        print(shell('run-as',pkg,'kill','-9',pid))
    elif a.action=='cleanup':
        print(adb('uninstall',pkg))
        assert installed_sha() is None
        del created[pkg]; receipt.write_text(json.dumps(created,indent=2)+'\n')
