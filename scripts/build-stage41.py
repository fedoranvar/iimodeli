#!/usr/bin/env python3
"""Build an independent Discovery/API fixture, no consumer integration."""
import argparse,hashlib,subprocess,zipfile,json,shutil
from pathlib import Path
p=argparse.ArgumentParser(description=__doc__);p.add_argument('--sdk',type=Path,required=True);p.add_argument('--r8',type=Path,required=True);a=p.parse_args()
root=Path(__file__).resolve().parents[1];out=root/'.local/stage41/fixture';out.mkdir(parents=True,exist_ok=True)
def run(*args):subprocess.run(list(map(str,args)),check=True)
assert hashlib.file_digest(a.r8.open('rb'),'sha256').hexdigest()=='7712edbae6a71f35937ffc1bd5f4c202919ef2a5e58d3c3544015a868a3cf457'
android=a.sdk/'platforms/android-37.0/android.jar';bt=a.sdk/'build-tools/36.0.0'
jars=[root/'android-sdk/build/libs/android-sdk.jar',root/'core/build/libs/core.jar',*[f for f in (root/'android-sdk/build/runtime').glob('*.jar') if f.name!='core.jar']]
source=root/'stage41';classes=out/'classes';classes.mkdir(exist_ok=True)
run('javac','--release','17','-classpath',':'.join(map(str,[android,*jars])),'-d',classes,*source.glob('*.java'))
fixture=out/'fixture.jar';run('jar','cf',fixture,'-C',classes,'.')
dex=out/'dex';shutil.rmtree(dex,ignore_errors=True);dex.mkdir()
run('java','-cp',a.r8,'com.android.tools.r8.D8','--min-api','29','--lib',android,'--output',dex,*jars,fixture)
manifest='''<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="org.dom.iimodeli.stage41"><uses-sdk android:minSdkVersion="29" android:targetSdkVersion="37"/><uses-permission android:name="android.permission.INTERNET"/><uses-permission android:name="android.permission.ACCESS_NETWORK_STATE"/><application android:label="Stage41 Discovery fixture" android:debuggable="true" android:allowBackup="false" android:usesCleartextTraffic="false"/><instrumentation android:name="org.dom.iimodeli.stage41.Probe" android:targetPackage="org.dom.iimodeli.stage41"/></manifest>'''
(out/'AndroidManifest.xml').write_text(manifest);unsigned=out/'unsigned.apk';run(bt/'aapt2','link','--manifest',out/'AndroidManifest.xml','-I',android,'-o',unsigned)
with zipfile.ZipFile(unsigned,'a',compression=zipfile.ZIP_DEFLATED) as z:
 for f in dex.glob('*.dex'):z.write(f,f.name)
run(bt/'zipalign','-f','-p','4',unsigned,out/'aligned.apk')
key=out/'debug.p12'
if not key.exists():run('keytool','-genkeypair','-keystore',key,'-storepass','android','-keypass','android','-alias','fixture','-dname','CN=Independent Stage41 Discovery','-keyalg','RSA','-validity','3650')
run('bash',bt/'apksigner','sign','--ks',key,'--ks-key-alias','fixture','--ks-pass','pass:android','--out',out/'client.apk',out/'aligned.apk')
(out/'build.json').write_text(json.dumps({'apkSha256':hashlib.file_digest((out/'client.apk').open('rb'),'sha256').hexdigest()},indent=2)+'\n')
