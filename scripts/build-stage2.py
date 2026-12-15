#!/usr/bin/env python3
"""Package provider APK and isolated test APKs with explicit SDK. No downloads or installation."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import zipfile

p = argparse.ArgumentParser(description=__doc__)
p.add_argument('--sdk', type=Path, required=True)
p.add_argument('--fixtures', action='store_true')
p.add_argument('--r8', type=Path, required=True)
p.add_argument('--runtime', type=Path)
p.add_argument('--libc', type=Path, help='Poco fixture link input, public /apex/com.android.runtime/lib64/bionic/libc.so')
a = p.parse_args()
root = Path(__file__).resolve().parents[1]
out = root / '.local/stage2'
out.mkdir(parents=True, exist_ok=True)
sdk = a.sdk.resolve()
assert hashlib.file_digest(a.r8.open('rb'), 'sha256').hexdigest() == '7712edbae6a71f35937ffc1bd5f4c202919ef2a5e58d3c3544015a868a3cf457', 'expected R8 8.13.19'
android = sdk/'platforms/android-37.0/android.jar'
bt = sdk/'build-tools/36.0.0'
def run(*args):
    cmd = [str(x) for x in args]
    if Path(cmd[0]).name in ('d8', 'apksigner'):
        cmd.insert(0, 'bash')
    subprocess.run(cmd, check=True)
run('./gradlew', '--offline', '--no-daemon', f'-PandroidJar={android}', ':android-provider:jar', ':android-sdk:aar', ':android-sdk:runtimeJars')
jars = [root/'android-sdk/build/libs/android-sdk.jar', *sorted((root/'android-sdk/build/runtime').glob('*.jar'))]
provider = root/'android-provider/build/libs/android-provider.jar'
key = out/'debug.p12'
if not key.exists():
    run('keytool', '-genkeypair', '-keystore', key, '-storepass', 'android', '-keypass', 'android', '-alias', 'stage2', '-dname', 'CN=Local IImodeli Stage2', '-keyalg', 'RSA', '-validity', '3650')
inputs = {str(f.relative_to(root)) if f.is_relative_to(root) else str(f): hashlib.file_digest(f.open('rb'), 'sha256').hexdigest() for f in [android, a.r8.resolve(), provider, *jars]}
(out/'build-inputs.json').write_text(json.dumps(inputs, indent=2)+'\n')

if a.fixtures:
    assert a.libc and a.libc.is_file(), '--fixtures requires explicit --libc link input'
    inputs['fixtureLibcSha256'] = hashlib.file_digest(a.libc.open('rb'), 'sha256').hexdigest()
    jdk = Path(os.environ['JAVA_HOME'])
    run('clang', '--target=aarch64-linux-android29', '-ffreestanding', '-fPIC', '-shared', '-nostdlib',
        '-fuse-ld=lld', '-Wl,-z,max-page-size=16384', '-Wl,-soname,libstage2-map.so',
        '-I', root/'poc/native/freestanding', '-I', jdk/'include', '-I', jdk/'include/linux',
        root/'stage2/native/mapping.c', a.libc, '-o', out/'libstage2-map.so')
    inputs['mappingSourceSha256'] = hashlib.file_digest((root/'stage2/native/mapping.c').open('rb'), 'sha256').hexdigest()
    inputs['mappingLibrarySha256'] = hashlib.file_digest((out/'libstage2-map.so').open('rb'), 'sha256').hexdigest()

certificate = subprocess.check_output(['keytool', '-exportcert', '-keystore', str(key), '-storepass', 'android', '-alias', 'stage2'])
host_signer = hashlib.sha256(certificate).hexdigest()

def build(role, manifest, compile_jars, sources=(), native=False):
    part = out/role
    part.mkdir(exist_ok=True)
    (part/'AndroidManifest.xml').write_text(manifest)
    dex = part/'dex'
    if dex.exists(): shutil.rmtree(dex)
    dex.mkdir()
    all_jars = list(compile_jars)
    if sources and role not in ('a', 'b'):
        classes = part/'classes'
        classes.mkdir(exist_ok=True)
        run('javac', '--release', '17', '-classpath', ':'.join(str(x) for x in [android, *compile_jars]), '-d', classes, *sources)
        fixture = part/'fixture.jar'
        run('jar', 'cf', fixture, '-C', classes, '.')
        all_jars.append(fixture)
    if role in ('a', 'b'):
        for f in (out/'host/dex').glob('*.dex'): shutil.copyfile(f, dex/f.name)
    else:
        run('java', '-cp', a.r8, 'com.android.tools.r8.D8', '--min-api', '29', '--lib', android, '--output', dex, *all_jars)
    unsigned = part/'unsigned.apk'
    run(bt/'aapt2', 'link', '--manifest', part/'AndroidManifest.xml', '-I', android, '-o', unsigned)
    with zipfile.ZipFile(unsigned, 'a', compression=zipfile.ZIP_DEFLATED) as z:
        for f in sorted(dex.glob('*.dex')): z.write(f, f.name)
        # JVM JAR resources are packaged as assets for host-side initialization/test import.
        z.write(root/'core/src/main/resources/catalog/bundled-v1.json', 'assets/bundled-v1.json')
        if a.fixtures: z.writestr('assets/host-signer.txt', host_signer)
        for f in (root/'core/src/main/resources/catalog').glob('*.json'): z.write(f, 'catalog/'+f.name)
        if native:
            assert a.runtime and hashlib.file_digest(a.runtime.open('rb'), 'sha256').hexdigest() == 'e6d40c2ce0fd8f519e494b1f123642ccc37c7b103679359152347ce96039da9a'
            with zipfile.ZipFile(a.runtime) as aar:
                for name in aar.namelist():
                    if name.startswith('jni/arm64-v8a/') and name.endswith('.so'):
                        z.writestr(name.replace('jni/', 'lib/', 1), aar.read(name))
            z.write(root/'.local/poc/libmodel-probe.so', 'lib/arm64-v8a/libmodel-probe.so')
            z.write(out/'libstage2-map.so', 'lib/arm64-v8a/libstage2-map.so')
            inputs['nativeBridgeSha256'] = hashlib.file_digest((root/'.local/poc/libmodel-probe.so').open('rb'), 'sha256').hexdigest()
            inputs['runtimeAarSha256'] = hashlib.file_digest(a.runtime.open('rb'), 'sha256').hexdigest()
    aligned = part/'aligned.apk'
    run(bt/'zipalign', '-f', '-p', '4', unsigned, aligned)
    signing_key = key
    if role in ('a', 'b'):
        signing_key = part/'debug.p12'
        if not signing_key.exists():
            run('keytool', '-genkeypair', '-keystore', signing_key, '-storepass', 'android', '-keypass', 'android', '-alias', 'stage2', '-dname', 'CN=Independent Stage2 '+role, '-keyalg', 'RSA', '-validity', '3650')
    run(bt/'apksigner', 'sign', '--ks', signing_key, '--ks-key-alias', 'stage2', '--ks-pass', 'pass:android', '--out', part/'app.apk', aligned)
    run(bt/'apksigner', 'verify', part/'app.apk')
    inputs[f'{role}/app.apk'] = hashlib.file_digest((part/'app.apk').open('rb'), 'sha256').hexdigest()

manifest = (root/'android-provider/src/main/AndroidManifest.xml').read_text()
build('provider', manifest, [provider, *jars])
if a.fixtures:
    instrument = '<instrumentation android:name="org.dom.iimodeli.stage2.Probe" android:targetPackage="{}"/>'
    # Separate test provider package/authority/service are supplied through manifest placeholders below.
    test_manifest = manifest.replace('package="org.dom.iimodeli"', 'package="org.dom.iimodeli.stage2.host"').replace('android:authorities="org.dom.iimodeli.models"', 'android:authorities="org.dom.iimodeli.stage2.host.models"').replace('<application ', '<application android:debuggable="true" ')
    test_manifest = test_manifest.replace('</application>', '<receiver android:name="org.dom.iimodeli.stage2.Warmup" android:exported="true"/></application>')
    test_manifest = test_manifest.replace('</manifest>', instrument.format('org.dom.iimodeli.stage2.host')+'</manifest>')
    sources = sorted((root/'stage2/src').rglob('*.java'))
    build('host', test_manifest, [provider, *jars], sources, True)
    for role in ('a', 'b'):
        package = 'org.dom.iimodeli.stage2.'+role
        m = f'''<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="{package}"><uses-sdk android:minSdkVersion="29" android:targetSdkVersion="37"/><queries><package android:name="org.dom.iimodeli.stage2.host"/><provider android:authorities="org.dom.iimodeli.stage2.host.models"/></queries><application android:label="Stage2 {role}" android:debuggable="true" android:allowBackup="false" android:extractNativeLibs="true"><activity android:name="org.dom.iimodeli.stage2.Launcher" android:exported="true"/><receiver android:name="org.dom.iimodeli.stage2.Warmup" android:exported="true"/></application>{instrument.format(package)}</manifest>'''
        build(role, m, [provider, *jars], sources, True)
(out/'build-inputs.json').write_text(json.dumps(inputs, indent=2)+'\n')
print('Built in .local/stage2; production provider is not debuggable; fixtures are separate packages.')
