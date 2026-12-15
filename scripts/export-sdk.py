#!/usr/bin/env python3
"""Package the versioned SDK Maven repository. Run publication first; never publishes remotely."""
import hashlib
import io
import json
from pathlib import Path
import tarfile

root = Path(__file__).resolve().parents[1]
repository = root / '.local/sdk-repository'
files = sorted(p for p in repository.rglob('*') if p.is_file() and p.parent.name == '0.5.0')
assert any(p.name == 'android-sdk-0.5.0.jar' for p in files), 'Run :core:publish :android-sdk:publish first'
assert any(p.name == 'core-0.5.0.jar' for p in files)
assert any(p.name == 'android-sdk-0.5.0.aar' for p in files), 'Publish the Android AAR before exporting'
entries = [('LICENSE', (root / 'LICENSE').read_bytes())]
entries.extend((str(p.relative_to(repository)), p.read_bytes()) for p in files)
manifest = {name: hashlib.sha256(data).hexdigest() for name, data in entries}
out = root / '.local/artifacts/iimodeli-sdk-0.5.0.tar'
out.parent.mkdir(parents=True, exist_ok=True)
with tarfile.open(out, 'w', format=tarfile.USTAR_FORMAT) as tar:
    for name, data in [('SHA256.json', (json.dumps(manifest, indent=2, sort_keys=True)+'\n').encode()),
                       *entries]:
        info = tarfile.TarInfo(name)
        info.size = len(data)
        info.mode = 0o644
        info.mtime = 0
        tar.addfile(info, io.BytesIO(data))
print(json.dumps({'archive': str(out), 'sha256': hashlib.sha256(out.read_bytes()).hexdigest(), 'files': len(files)}))
