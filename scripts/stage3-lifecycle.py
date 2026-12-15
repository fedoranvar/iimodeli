#!/usr/bin/env python3
"""Run receipt-checked fixture lifecycle tests after manual installation/notification approval."""
import argparse
import json
from pathlib import Path
import subprocess
import time
p=argparse.ArgumentParser(description=__doc__)
p.add_argument('--serial',required=True)
p.add_argument('--adb',default='adb')
p.add_argument('--role',choices=['host','solo'],required=True)
p.add_argument('--fresh',action='store_true',help='No installed fixture model yet')
a=p.parse_args()
root=Path(__file__).resolve().parents[1]; out=root/'.local/stage3'
pkg='org.dom.iimodeli.stage3.'+a.role
adb=[a.adb,'-s',a.serial,'shell']
runner=['python3',str(root/'scripts/run-stage3.py'),'--serial',a.serial,'--adb',a.adb,'--role',a.role]
events=[]
def save(kind,**data):
    event=dict(role=a.role,kind=kind,**data); events.append(event)
    with (out/'lifecycle.jsonl').open('a') as f: f.write(json.dumps(event)+'\n')
    print(json.dumps(event),flush=True)
def shell(*args): return subprocess.check_output(adb+list(args)).decode().strip()
def run(action,mode='state'):
    raw=subprocess.check_output(runner+[action,'--mode',mode]).decode(); print(raw,flush=True)
    return raw

def state():
    return json.loads(shell('run-as',pkg,'cat','no_backup/downloads/queue.json'))['jobs'][-1]
def wait(predicate,seconds=50):
    end=time.monotonic()+seconds
    while time.monotonic()<end:
        v=state()
        if predicate(v): return v
        time.sleep(.25)
    raise AssertionError('Timeout: '+str(state()))
def start():
    run('launch')
    subprocess.run(['python3',str(root/'scripts/stage3-ui.py'),'--serial',a.serial,'--adb',a.adb,'--role',a.role,'--text','Начать / продолжить'],check=True)
    shell('input','keyevent','KEYCODE_HOME')

if a.role=='solo':
    host=subprocess.run(adb+['pm','path','org.dom.iimodeli.stage3.host'],capture_output=True).stdout.strip()
    assert not host,'Standalone test must have no fixture host installed'
if not a.fresh: run('probe','reset')
run('probe','enqueue'); start()
running=wait(lambda v:v['status']=='RUNNING' and v['artifacts'][0]['bytes']>0)
service=shell('dumpsys','activity','services',pkg)
assert 'isForeground=true' in service and 'foregroundId=3101' in service,service
(out/(a.role+'-foreground.txt')).write_text(service+'\n')
save('foregroundHome',bytes=running['artifacts'][0]['bytes'])
run('probe','pause')
paused=wait(lambda v:v['status']=='PAUSED')
assert paused['artifacts'][0]['bytes']>0
save('paused',bytes=paused['artifacts'][0]['bytes'])
start(); wait(lambda v:v['status']=='RUNNING')
resumed_service=shell('dumpsys','activity','services',pkg)
assert 'isForeground=true' in resumed_service, 'Foreground service absent after resume: '+resumed_service
(out/(a.role+'-resumed-foreground.txt')).write_text(resumed_service+'\n')
old=shell('pidof',pkg); run('kill'); save('ownProcessKilled',pid=old)
end=time.monotonic()+40; restarted=None
while time.monotonic()<end:
    found=subprocess.run(adb+['pidof',pkg],capture_output=True).stdout.decode().strip()
    if found and found!=old:
        restarted=found; break
    time.sleep(.5)
save('automaticProcessRestart',observed=restarted is not None,pid=restarted)
if restarted is None:
    start(); save('manualForegroundRecovery')
complete=wait(lambda v:v['status'] in ('SUCCEEDED','FAILED'))
assert complete['status']=='SUCCEEDED',complete
save('recoveredComplete',attempts=complete['attempts'])
run('probe','verify')
run('probe','reset'); run('probe','enqueue'); start()
wait(lambda v:v['status']=='RUNNING' and v['artifacts'][0]['bytes']>0)
run('probe','cancel'); wait(lambda v:v['status']=='CANCELLED')
assert not shell('run-as',pkg,'ls','no_backup/downloads/parts')
assert not shell('run-as',pkg,'ls','no_backup/downloads/unpack')
save('cancelCleanup',passed=True)
if a.role=='solo':
    run('probe','enqueue'); start(); assert wait(lambda v:v['status'] in ('SUCCEEDED','FAILED'))['status']=='SUCCEEDED'
    run('probe','verify'); run('probe','credentials'); run('probe','gc')
save('suiteComplete',passed=True)
