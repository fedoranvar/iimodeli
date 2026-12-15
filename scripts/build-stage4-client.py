#!/usr/bin/env python3
"""Build an independent tiny GUI permission/lease fixture, no real consumer integration."""
import argparse,hashlib,subprocess,zipfile,json,shutil
from pathlib import Path
p=argparse.ArgumentParser(description=__doc__);p.add_argument('--sdk',type=Path,required=True);p.add_argument('--r8',type=Path,required=True);a=p.parse_args()
root=Path(__file__).resolve().parents[1];out=root/'.local/stage4/client';out.mkdir(parents=True,exist_ok=True)
def run(*args):subprocess.run(list(map(str,args)),check=True)
assert hashlib.file_digest(a.r8.open('rb'),'sha256').hexdigest()=='7712edbae6a71f35937ffc1bd5f4c202919ef2a5e58d3c3544015a868a3cf457'
android=a.sdk/'platforms/android-37.0/android.jar';bt=a.sdk/'build-tools/36.0.0'
jars=[root/'android-sdk/build/libs/android-sdk.jar',root/'core/build/libs/core.jar',*[f for f in (root/'android-sdk/build/runtime').glob('*.jar') if f.name!='core.jar']]
source=root/'stage4/client';classes=out/'classes';classes.mkdir(exist_ok=True)
run('javac','--release','17','-classpath',':'.join(map(str,[android,*jars])),'-d',classes,*source.glob('*.java'))
fixture=out/'fixture.jar';run('jar','cf',fixture,'-C',classes,'.')
dex=out/'dex';shutil.rmtree(dex,ignore_errors=True);dex.mkdir()
run('java','-cp',a.r8,'com.android.tools.r8.D8','--min-api','29','--lib',android,'--output',dex,*jars,fixture)
manifest='''<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="org.dom.iimodeli.stage4.client"><uses-sdk android:minSdkVersion="29" android:targetSdkVersion="37"/><queries><package android:name="org.dom.iimodeli"/><provider android:authorities="org.dom.iimodeli.models"/></queries><application android:label="Stage4 fixture client" android:debuggable="true" android:allowBackup="false" android:theme="@android:style/Theme.Material.Light.NoActionBar"><activity android:name="org.dom.iimodeli.stage4.Client" android:exported="true"/><receiver android:name="org.dom.iimodeli.stage4.Warmup" android:exported="true"/><provider android:name="org.dom.iimodeli.stage4.FixtureDocuments" android:authorities="org.dom.iimodeli.stage4.client.documents" android:permission="android.permission.MANAGE_DOCUMENTS" android:exported="true" android:grantUriPermissions="true"><intent-filter><action android:name="android.content.action.DOCUMENTS_PROVIDER"/></intent-filter></provider></application><instrumentation android:name="org.dom.iimodeli.stage4.Probe" android:targetPackage="org.dom.iimodeli.stage4.client"/></manifest>'''
(out/'AndroidManifest.xml').write_text(manifest);unsigned=out/'unsigned.apk';run(bt/'aapt2','link','--manifest',out/'AndroidManifest.xml','-I',android,'-o',unsigned)
cert=subprocess.check_output(['keytool','-exportcert','-keystore',str(root/'.local/keys/gui-debug.p12'),'-storepass','android','-alias','androiddebugkey'])
with zipfile.ZipFile(unsigned,'a',compression=zipfile.ZIP_DEFLATED) as z:
 for f in dex.glob('*.dex'):z.write(f,f.name)
 for name in ['stage4-catalog.json','stage4-manifest.json','stage4-data.bin','stage4-data.zip']:z.write(root/'.local/stage4'/name,'assets/'+name)
 z.writestr('assets/host-signer.txt',hashlib.sha256(cert).hexdigest())
 z.writestr('assets/expected-sha.txt',json.loads((root/'.local/stage4/fixture-hashes.json').read_text())['stage4-data.bin'])
run(bt/'zipalign','-f','-p','4',unsigned,out/'aligned.apk')
key=out/'debug.p12'
if not key.exists():run('keytool','-genkeypair','-keystore',key,'-storepass','android','-keypass','android','-alias','fixture','-dname','CN=Independent Stage4 Client','-keyalg','RSA','-validity','3650')
run('bash',bt/'apksigner','sign','--ks',key,'--ks-key-alias','fixture','--ks-pass','pass:android','--out',out/'client.apk',out/'aligned.apk')
(out/'build.json').write_text(json.dumps({'apkSha256':hashlib.file_digest((out/'client.apk').open('rb'),'sha256').hexdigest(),'hostSignerSha256':hashlib.sha256(cert).hexdigest()},indent=2)+'\n')
