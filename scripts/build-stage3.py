#!/usr/bin/env python3
"""Build isolated Stage3 host/solo APKs; explicit local inputs, no installation/download."""
import argparse
import hashlib
import importlib.util
import json
from pathlib import Path
import shutil
import subprocess
import zipfile

p=argparse.ArgumentParser(description=__doc__)
p.add_argument('--sdk',type=Path,required=True)
p.add_argument('--r8',type=Path,required=True)
p.add_argument('--port',type=int,default=18763)
a=p.parse_args()
root=Path(__file__).resolve().parents[1]
out=root/'.local/stage3'
out.mkdir(parents=True,exist_ok=True)
android=a.sdk.resolve()/'platforms/android-37.0/android.jar'
bt=a.sdk.resolve()/'build-tools/36.0.0'
def sha(f): return hashlib.file_digest(f.open('rb'),'sha256').hexdigest()
assert sha(a.r8)=='7712edbae6a71f35937ffc1bd5f4c202919ef2a5e58d3c3544015a868a3cf457'
def run(*args): subprocess.run([str(x) for x in args],check=True)
run('./gradlew','--offline','--no-daemon',f'-PandroidJar={android}',':android-provider:jar',':android-sdk:jar',':android-sdk:runtimeJars')
jars=[root/'android-provider/build/libs/android-provider.jar',root/'android-sdk/build/libs/android-sdk.jar',*sorted((root/'android-sdk/build/runtime').glob('*.jar'))]
# runtimeClasspath includes core and dependencies, never Android's framework classes.
assert all(f.is_file() for f in jars)
spec=importlib.util.spec_from_file_location('server',root/'scripts/stage3-server.py')
server=importlib.util.module_from_spec(spec); spec.loader.exec_module(server)
plan=json.dumps(server.plan(a.port)).encode()
receipts={'inputs':{str(f):sha(f) for f in [android,a.r8,*jars]},'apks':{}}
for role in ('host','solo'):
    package='org.dom.iimodeli.stage3.'+role
    part=out/role; part.mkdir(exist_ok=True)
    manifest=(root/'android-provider/src/main/AndroidManifest.xml').read_text() if role=='host' else '''<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="org.dom.iimodeli"><uses-sdk android:minSdkVersion="29" android:targetSdkVersion="37"/><uses-permission android:name="android.permission.INTERNET"/><uses-permission android:name="android.permission.FOREGROUND_SERVICE"/><uses-permission android:name="android.permission.FOREGROUND_SERVICE_DATA_SYNC"/><uses-permission android:name="android.permission.POST_NOTIFICATIONS"/><application android:allowBackup="false" android:usesCleartextTraffic="false" android:theme="@android:style/Theme.Material.Light.NoActionBar"><service android:name="org.dom.iimodeli.sdk.DownloadService" android:exported="false" android:foregroundServiceType="dataSync"/><activity android:name="org.dom.iimodeli.sdk.DownloadControlsActivity" android:exported="false"/></application></manifest>'''
    manifest=manifest.replace('package="org.dom.iimodeli"',f'package="{package}"').replace('org.dom.iimodeli.models',package+'.models').replace('android:name="org.dom.iimodeli.provider.ProviderApplication"','').replace('<application ', '<application android:name="org.dom.iimodeli.stage3.App" android:debuggable="true" ').replace('android:usesCleartextTraffic="false"','android:usesCleartextTraffic="true"')
    manifest=manifest.replace('</application>','<activity android:name="org.dom.iimodeli.stage3.Launcher" android:exported="true"/><activity android:name="org.dom.iimodeli.stage3.RemoteLauncher" android:exported="true"/><receiver android:name="org.dom.iimodeli.stage3.Warmup" android:exported="true"/></application>').replace('</manifest>',f'<queries><package android:name="org.dom.iimodeli.stage3.host"/><package android:name="org.dom.iimodeli.stage3.solo"/><provider android:authorities="org.dom.iimodeli.stage3.host.models"/></queries><instrumentation android:name="org.dom.iimodeli.stage3.Probe" android:targetPackage="{package}"/></manifest>')
    (part/'AndroidManifest.xml').write_text(manifest)
    classes=part/'classes'; classes.mkdir(exist_ok=True)
    run('javac','--release','17','-classpath',':'.join(map(str,[android,*jars])),'-d',classes,*sorted((root/'stage3/src').rglob('*.java')))
    fixture=part/'fixture.jar'; run('jar','cf',fixture,'-C',classes,'.')
    dex=part/'dex'
    if dex.exists(): shutil.rmtree(dex)
    dex.mkdir()
    run('java','-cp',a.r8,'com.android.tools.r8.D8','--min-api','29','--lib',android,'--output',dex,*jars,fixture)
    unsigned=part/'unsigned.apk'
    run(bt/'aapt2','link','--manifest',part/'AndroidManifest.xml','-I',android,'-o',unsigned)
    with zipfile.ZipFile(unsigned,'a',compression=zipfile.ZIP_DEFLATED) as z:
        for f in sorted(dex.glob('*.dex')): z.write(f,f.name)
        z.writestr('assets/plan.json',plan)
        # Host key already exists after first build; only public certificate digest is packaged.
        host_key=out/'host/debug.p12'
        if host_key.exists():
            cert=subprocess.check_output(['keytool','-exportcert','-keystore',str(host_key),'-storepass','android','-alias','stage3'])
            z.writestr('assets/host-signer.txt',hashlib.sha256(cert).hexdigest())
        for f in (root/'core/src/main/resources/catalog').glob('*.json'): z.write(f,'catalog/'+f.name)
    aligned=part/'aligned.apk'; run(bt/'zipalign','-f','-p','4',unsigned,aligned)
    key=part/'debug.p12'
    if not key.exists(): run('keytool','-genkeypair','-keystore',key,'-storepass','android','-keypass','android','-alias','stage3','-dname',f'CN=Stage3 {role}','-keyalg','RSA','-validity','3650')
    apk=part/'app.apk'
    run('bash',bt/'apksigner','sign','--ks',key,'--ks-key-alias','stage3','--ks-pass','pass:android','--out',apk,aligned)
    run('bash',bt/'apksigner','verify',apk)
    receipts['apks'][package]=dict(path=str(apk.relative_to(root)),sha256=sha(apk))
(out/'build-inputs.json').write_text(json.dumps(receipts,indent=2)+'\n')
