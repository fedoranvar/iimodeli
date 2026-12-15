#!/usr/bin/env python3
"""Build GUI with an explicit SDK. APKs/tooling remain in ignored .local. Never installs."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
p=argparse.ArgumentParser(description=__doc__)
p.add_argument('--sdk',type=Path,required=True)
p.add_argument('--fixtures',action='store_true')
a=p.parse_args()
root=Path(__file__).resolve().parents[1]
sdk=a.sdk.resolve(); android=sdk/'platforms/android-37.0/android.jar'
assert android.is_file()
env=os.environ.copy();env.update(ANDROID_HOME=str(sdk),GRADLE_USER_HOME=str(root/'.local/gradle'),ORG_GRADLE_PROJECT_androidJar=str(android))
config=root/'.local/gradle/gradle.properties';config.parent.mkdir(parents=True,exist_ok=True)
lines=config.read_text().splitlines() if config.exists() else []
lines=[line for line in lines if not line.startswith('android.aapt2FromMavenOverride=')]
config.write_text('\n'.join([*lines,'android.aapt2FromMavenOverride='+str(sdk/'build-tools/36.0.0/aapt2')])+'\n')
cmd=['./gradlew','--no-daemon',':app:assembleDebug']
if a.fixtures:cmd.insert(2,'-Pstage4Fixtures=true')
subprocess.run(cmd,cwd=root,env=env,check=True)
out=root/'.local/artifacts';out.mkdir(parents=True,exist_ok=True)
apk=root/'.local/app-build/outputs/apk/debug/app-debug.apk';target=out/'iimodeli-stage4.apk';target.write_bytes(apk.read_bytes())
report={'apk':str(target.relative_to(root)),'sha256':hashlib.file_digest(target.open('rb'),'sha256').hexdigest(),'sdkAndroidJarSha256':hashlib.file_digest(android.open('rb'),'sha256').hexdigest(),'fixtures':a.fixtures}
(out/'iimodeli-stage4.json').write_text(json.dumps(report,indent=2)+'\n')
print(json.dumps(report))
