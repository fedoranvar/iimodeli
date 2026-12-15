#!/usr/bin/env python3
"""Explicit isolated Stage2 device steps; always names a serial and records evidence. No settings changes."""
import argparse
import hashlib
import json
from pathlib import Path
import shlex
import subprocess
import time

p = argparse.ArgumentParser(description=__doc__)
p.add_argument('--serial', required=True)
p.add_argument('action', choices=['install', 'seed', 'probe', 'hold', 'command', 'kill', 'cleanup', 'inventory', 'consent', 'native-pair'])
p.add_argument('--role', choices=['host', 'a', 'b'])
p.add_argument('--mode', default='state')
p.add_argument('--value')
p.add_argument('--snapshot')
p.add_argument('--models', type=Path)
p.add_argument('--uri')
a = p.parse_args()
root = Path(__file__).resolve().parents[1]
out = root/'.local/stage2'
record = out/'device-evidence.json'
data = json.loads(record.read_text()) if record.exists() else {'serial': a.serial, 'steps': []}
assert data['serial'] == a.serial
receipts = out/'created.json'
created = json.loads(receipts.read_text()) if receipts.exists() else []
packages = {role: 'org.dom.iimodeli.stage2.'+role for role in ['host', 'a', 'b']}
if a.role and a.action not in ['install', 'inventory']: assert packages[a.role] in created, 'No own-install receipt'
def adb(*args, **kwargs):
    return subprocess.check_output(['adb', '-s', a.serial, *args], **kwargs).decode().strip()
def shell(*args): return adb('shell', shlex.join(str(x) for x in args))
def exists(package): return bool(subprocess.run(['adb', '-s', a.serial, 'shell', 'pm', 'path', package], capture_output=True).stdout.strip())
def save(step):
    data['steps'].append(step)
    record.write_text(json.dumps(data, ensure_ascii=False, indent=2)+'\n')
    print(json.dumps(step, ensure_ascii=False), flush=True)
def probe(role, mode, pairs=()):
    pkg = packages[role]
    assert pkg in created, 'No own-install receipt'
    shell('am', 'broadcast', '--user', '0', '-n', pkg+'/org.dom.iimodeli.stage2.Warmup')
    args = ['am', 'instrument', '--user', '0', '--no-restart', '-w', '-e', 'mode', mode]
    for key, value in pairs: args.extend(['-e', key, value])
    args.append(pkg+'/org.dom.iimodeli.stage2.Probe')
    result = shell(*args)
    (out/f'{role}-{mode}.log').write_text(result+'\n')
    report = json.loads(shell('run-as', pkg, 'cat', 'files/result.json'))
    save({'role': role, **report})
    assert report.get('result') == 'passed', result
    return report
if a.action == 'install':
    assert a.role
    package = packages[a.role]
    if exists(package): assert package in created, 'Refuse replacing a pre-existing app'
    result = adb('install', '--no-incremental', '-r', str(out/a.role/'app.apk'))
    assert 'Success' in result, result
    if package not in created: created.append(package)
    receipts.write_text(json.dumps(created)+'\n')
    save({'install': package, 'result': result, 'sha256': hashlib.file_digest((out/a.role/'app.apk').open('rb'), 'sha256').hexdigest()})
elif a.action == 'consent':
    import re
    import xml.etree.ElementTree as ET
    assert a.role in ('a', 'b') and a.value in ('allow', 'deny')
    pkg = packages[a.role]
    shell('am', 'start', '--user', '0', '-f', '0x10008000', '-n', pkg+'/org.dom.iimodeli.stage2.Launcher')
    label = 'Разрешить' if a.value == 'allow' else 'Отказать'
    deadline = time.monotonic()+15
    while time.monotonic()<deadline:
        shell('uiautomator', 'dump', '/data/local/tmp/iimodeli-stage2-ui.xml')
        xml = shell('cat', '/data/local/tmp/iimodeli-stage2-ui.xml')
        nodes = ET.fromstring(xml).iter('node')
        button = next((node for node in nodes if node.get('package') == packages['host'] and node.get('text', '').casefold() == label.casefold()), None)
        if button is not None:
            # Exercise only our fixture's consent UI, never an OEM/system permission dialog.
            (out/(a.role+'-consent.xml')).write_text(xml)
            coords = [int(x) for x in re.findall(r'\d+', button.get('bounds'))]
            shell('input', 'tap', str((coords[0]+coords[2])//2), str((coords[1]+coords[3])//2))
            save({'role':a.role, 'consentUiDecision':a.value}); break
        time.sleep(.2)
    else: raise RuntimeError('Fixture consent UI not visible; inspect device, do not bypass OEM prompts')
elif a.action == 'seed':
    assert a.models
    pkg = packages['host']
    assert pkg in created, 'No own-install receipt'
    shell('run-as', pkg, 'mkdir', '-p', 'files/input')
    for name in ['model.int8.onnx', 'tokens.txt']:
        f = a.models/name
        digest = hashlib.file_digest(f.open('rb'), 'sha256').hexdigest()
        found = shell('run-as', pkg, 'sh', '-c', f'sha256sum files/input/{name} 2>/dev/null || true')
        if not found.startswith(digest):
            with f.open('rb') as src: subprocess.run(['adb', '-s', a.serial, 'exec-in', shlex.join(['run-as', pkg, 'sh', '-c', 'cat > files/input/'+name])], stdin=src, check=True)
        assert shell('run-as', pkg, 'sha256sum', 'files/input/'+name).startswith(digest)
    report = probe('host', 'import')
    shell('run-as', pkg, 'rm', 'files/input/model.int8.onnx', 'files/input/tokens.txt')
    save({'seedInputFixturesRemoved': True, 'snapshot': report['snapshot']})
elif a.action == 'probe':
    assert a.role
    pairs = []
    if a.snapshot: pairs.append(('snapshot', a.snapshot))
    if a.uri: pairs.append(('uri', a.uri))
    if a.value: pairs.append(('package' if a.mode == 'revoke' else 'lease', a.value))
    probe(a.role, a.mode, pairs)
elif a.action == 'hold':
    assert a.role in ('a', 'b')
    pkg = packages[a.role]
    shell('run-as', pkg, 'rm', '-f', 'files/command', 'files/ready.json', 'files/result.json', 'files/native.json', 'files/revoke.json', 'files/restart.json')
    shell('am', 'broadcast', '--user', '0', '-n', pkg+'/org.dom.iimodeli.stage2.Warmup')
    log = (out/(a.role+'-hold.log')).open('wb')
    proc = subprocess.Popen(['adb', '-s', a.serial, 'shell', 'am', 'instrument', '--user', '0', '--no-restart', '-w', '-e', 'mode', 'hold', pkg+'/org.dom.iimodeli.stage2.Probe'], stdout=log, stderr=subprocess.STDOUT)
    deadline = time.monotonic()+30
    while time.monotonic()<deadline:
        attempt = subprocess.run(['adb', '-s', a.serial, 'shell', 'run-as', pkg, 'cat', 'files/ready.json'], capture_output=True)
        if attempt.returncode == 0:
            report = json.loads(attempt.stdout)
            assert report['sha256'] == 'd5fea8df94263c285e54b21e5774b707c707192d3bdbeffd7b1eb07fb6743b35'
            assert report['size'] == 224893661 and report['writeDenied'] and report['writeOpenDenied'] and report['providerCallDenied']
            save({'role': a.role, 'held': report}); break
        if proc.poll() is not None: raise RuntimeError((out/(a.role+'-hold.log')).read_text())
        time.sleep(.2)
    else: raise TimeoutError('No ready.json')
elif a.action == 'native-pair':
    assert all(packages[role] in created for role in ['a', 'b'])
    for role in ['a', 'b']:
        shell('run-as', packages[role], 'sh', '-c', "printf native > files/command")
    results = {}
    deadline = time.monotonic()+45
    while time.monotonic()<deadline:
        for role in ['a', 'b']:
            if role in results: continue
            attempt = subprocess.run(['adb', '-s', a.serial, 'shell', 'run-as', packages[role], 'cat', 'files/native.json'], capture_output=True)
            if attempt.returncode == 0: results[role] = json.loads(attempt.stdout)
        if len(results)==2: break
        time.sleep(.2)
    assert len(results)==2, results
    for result in results.values():
        assert result.get('ort') == '1.28.2' and result['heldHash'] == 'd5fea8df94263c285e54b21e5774b707c707192d3bdbeffd7b1eb07fb6743b35'
    held = {role: next(step['held'] for step in reversed(data['steps']) if step.get('role')==role and 'held' in step) for role in ['a','b']}
    assert (held['a']['dev'],held['a']['ino']) == (held['b']['dev'],held['b']['ino'])
    save({'concurrentNativeRequests':results})
elif a.action == 'command':
    assert a.role and a.value in ['native', 'revoke', 'restart', 'finish']
    pkg = packages[a.role]
    if a.value != 'finish': shell('run-as', pkg, 'rm', '-f', 'files/'+a.value+'.json')
    shell('run-as', pkg, 'sh', '-c', "printf '%s' "+shlex.quote(a.value)+' > files/command')
    if a.value != 'finish':
        deadline = time.monotonic()+45
        while time.monotonic()<deadline:
            attempt = subprocess.run(['adb', '-s', a.serial, 'shell', 'run-as', pkg, 'cat', 'files/'+a.value+'.json'], capture_output=True)
            if attempt.returncode == 0: save({'role': a.role, 'step': json.loads(attempt.stdout)}); break
            time.sleep(.2)
        else: raise TimeoutError('No command result')
    else:
        deadline = time.monotonic()+15
        while time.monotonic()<deadline:
            attempt = subprocess.run(['adb', '-s', a.serial, 'shell', 'run-as', pkg, 'cat', 'files/result.json'], capture_output=True)
            if attempt.returncode == 0:
                result = json.loads(attempt.stdout)
                if result.get('mode') == 'hold':
                    assert result.get('result')=='passed' and result.get('released'), result
                    save({'role':a.role,'finished':result}); break
            time.sleep(.2)
        else: raise TimeoutError('No successful hold release')
elif a.action == 'kill':
    assert a.role
    pkg = packages[a.role]
    assert pkg in created
    pid = shell('pidof', pkg)
    assert pid.isdecimal()
    shell('run-as', pkg, 'kill', '-9', pid)
    save({'killedFixture': pkg, 'pid': int(pid)})
elif a.action == 'inventory':
    result = {key: shell('getprop', key) for key in ['ro.product.model', 'ro.build.version.sdk', 'ro.build.fingerprint']}
    result['network'] = {key: shell('settings', 'get', 'global', key) for key in ['wifi_on', 'mobile_data']}
    result['packages'] = {role: exists(pkg) for role, pkg in packages.items()}
    save({'inventory': result})
elif a.action == 'cleanup':
    for pkg in created:
        assert pkg in packages.values()
        expected = next(step['sha256'] for step in reversed(data['steps']) if step.get('install') == pkg)
        installed = shell('pm', 'path', pkg).splitlines()
        assert len(installed)==1 and installed[0].startswith('package:')
        actual = shell('sha256sum', installed[0][len('package:'):]).split()[0]
        assert actual == expected, 'Installed APK changed; refuse uninstall'
        result = adb('uninstall', pkg)
        assert 'Success' in result and not exists(pkg)
        save({'uninstalledOwnFixture': pkg, 'result': result})
    receipts.write_text('[]\n')
    shell('rm', '-f', '/data/local/tmp/iimodeli-stage2-ui.xml')
