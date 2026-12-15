#!/usr/bin/env python3
"""Build three disposable APKs using explicit local toolchain inputs, no downloads."""
import argparse
import hashlib
import os
from pathlib import Path
import subprocess
import zipfile

p = argparse.ArgumentParser(description=__doc__)
p.add_argument('--sdk', type=Path, required=True)
p.add_argument('--jdk', type=Path, required=True)
p.add_argument('--runtime', type=Path, required=True)
p.add_argument('--stdlib', type=Path, required=True)
p.add_argument('--ort-header', type=Path, required=True)
p.add_argument('--clang', type=Path, required=True)
p.add_argument('--linker', type=Path, required=True)
a = p.parse_args()
root = Path(__file__).resolve().parents[1]
out = root / '.local/poc'
out.mkdir(parents=True, exist_ok=True)
assert hashlib.file_digest(a.runtime.open('rb'), 'sha256').hexdigest() == 'e6d40c2ce0fd8f519e494b1f123642ccc37c7b103679359152347ce96039da9a', 'unverified AAR'
assert hashlib.file_digest(a.stdlib.open('rb'), 'sha256').hexdigest() == '35aeffbe2db5aa446072cee50fcee48b7fa9e2fc51ca37c0cc7d7d0bc39d952e', 'expected Kotlin stdlib 1.9.0'
assert hashlib.file_digest(a.ort_header.open('rb'), 'sha256').hexdigest() == '1e12ca259f96f6311bc7a4f66d8c61a7c158eeb1c341dd39be9dd1ebf1ef5b75', 'expected official ORT v1.18.1 C API'
env = dict(os.environ, JAVA_HOME=str(a.jdk), PATH=f'{a.jdk}/bin:' + os.environ['PATH'])
bt = a.sdk / 'build-tools/36.0.0'
android = a.sdk / 'platforms/android-37.0/android.jar'
def run(*cmd):
    argv = [str(x) for x in cmd]
    if Path(argv[0]).name in ('d8', 'apksigner'):
        argv.insert(0, 'bash')  # SDK scripts use /bin/bash, absent on NixOS.
    subprocess.run(argv, env=env, check=True)
with zipfile.ZipFile(a.runtime) as z:
    (out / 'sherpa.jar').write_bytes(z.read('classes.jar'))
    (out / 'libonnxruntime.so').write_bytes(z.read('jni/arm64-v8a/libonnxruntime.so'))
run(a.clang, '--target=aarch64-linux-android29', '-ffreestanding', '-fPIC', '-shared', '-nostdlib',
    f'--ld-path={a.linker}', '-Wl,-z,max-page-size=16384', '-Wl,-soname,libmodel-probe.so',
    '-I', root/'poc/native/freestanding', '-I', a.jdk/'include', '-I', a.jdk/'include/linux',
    '-I', a.ort_header.parent, root/'poc/native/bridge.c', '-L', out, '-lonnxruntime', '-o', out/'libmodel-probe.so')
key = out / 'debug.p12'
if not key.exists():
    run(a.jdk/'bin/keytool', '-genkeypair', '-keystore', key, '-storepass', 'android', '-keypass', 'android', '-alias', 'poc', '-dname', 'CN=Disposable IImodeli PoC', '-keyalg', 'RSA', '-validity', '3650')
classes = out / 'classes'
classes.mkdir(exist_ok=True)
run(a.jdk/'bin/javac', '--release', '17', '-classpath', f'{android}:{out}/sherpa.jar:{a.stdlib}', '-d', classes, *sorted((root/'poc/src').rglob('*.java')))
jar = out / 'probe.jar'
run(a.jdk/'bin/jar', 'cf', jar, '-C', classes, '.')
dex = out / 'dex'
dex.mkdir(exist_ok=True)
run(bt/'d8', '--min-api', '29', '--lib', android, '--output', dex, jar, out/'sherpa.jar', a.stdlib)
for role in ('owner', 'a', 'b'):
    package = 'org.dom.iimodeli.poc.' + role
    part = out / role
    part.mkdir(exist_ok=True)
    components = '<receiver android:name="org.dom.iimodeli.poc.Control" android:exported="true"/>'
    if role == 'owner':
        components += '<provider android:name="org.dom.iimodeli.poc.Store" android:authorities="org.dom.iimodeli.poc.owner.models" android:exported="false" android:grantUriPermissions="true"/>'
    visibility = '<package android:name="org.dom.iimodeli.poc.a"/><package android:name="org.dom.iimodeli.poc.b"/>' if role == 'owner' else ''
    manifest = f'''<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="{package}"><uses-sdk android:minSdkVersion="29" android:targetSdkVersion="37"/><queries><provider android:authorities="org.dom.iimodeli.poc.owner.models"/>{visibility}</queries><application android:label="ИИМодели PoC {role}" android:debuggable="true" android:allowBackup="false" android:extractNativeLibs="true">{components}</application><instrumentation android:name="org.dom.iimodeli.poc.Probe" android:targetPackage="{package}"/></manifest>'''
    (part/'AndroidManifest.xml').write_text(manifest)
    unsigned = part/'unsigned.apk'
    run(bt/'aapt2', 'link', '--manifest', part/'AndroidManifest.xml', '-I', android, '-o', unsigned)
    with zipfile.ZipFile(unsigned, 'a', compression=zipfile.ZIP_DEFLATED) as z:
        z.write(dex/'classes.dex', 'classes.dex')
        if role != 'owner':
            z.write(out/'libmodel-probe.so', 'lib/arm64-v8a/libmodel-probe.so')
            with zipfile.ZipFile(a.runtime) as aar:
                for name in aar.namelist():
                    if name.startswith('jni/arm64-v8a/') and name.endswith('.so'):
                        z.writestr(name.replace('jni/', 'lib/', 1), aar.read(name))
    aligned = part/'aligned.apk'
    run(bt/'zipalign', '-f', '-p', '4', unsigned, aligned)
    run(bt/'apksigner', 'sign', '--ks', key, '--ks-key-alias', 'poc', '--ks-pass', 'pass:android', '--out', part/'probe.apk', aligned)
    run(bt/'apksigner', 'verify', part/'probe.apk')
import json
inputs = {str(f): hashlib.file_digest(f.open('rb'), 'sha256').hexdigest() for f in (a.runtime, a.stdlib, a.ort_header, android)}
(out/'build-inputs.json').write_text(json.dumps(inputs, indent=2) + '\n')
print('Built owner, a, b under .local/poc; no files downloaded.')
