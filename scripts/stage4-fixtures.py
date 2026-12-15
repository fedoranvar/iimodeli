#!/usr/bin/env python3
"""Small synthetic GUI acceptance data + loopback TLS. No real model or system settings."""
import argparse
import base64
import hashlib
from http.server import BaseHTTPRequestHandler,ThreadingHTTPServer
import json
from pathlib import Path
import random
import ssl
import subprocess
import time
import zipfile
p=argparse.ArgumentParser(description=__doc__)
p.add_argument('--serve',action='store_true')
p.add_argument('--v2',action='store_true',help='Publish sequence2 and a second measured synthetic variant')
a=p.parse_args()
root=Path(__file__).resolve().parents[1]; out=root/'.local/stage4'; out.mkdir(parents=True,exist_ok=True)
rng=random.Random(44); payload=rng.randbytes(1024*1024)
digest=hashlib.sha256(payload).hexdigest()
model=dict(schemaVersion=1,key=dict(publisher='user.stage4',modelId='fixture',version='1',variant='f32'),name='Stage4 Test Model',description='Synthetic acceptance fixture; not a runtime model.',category='stt',family='fixture',versionOrder=1,revision='synthetic-v1',languages=['ru','en'],license=dict(id='LicenseRef-Synthetic-Test'),format='bin',quantization='f32',availability='INSTALLABLE',sources=[dict(id='data',url='https://127.0.0.1:18764/model.bin',revision='synthetic-v1',sizeBytes=len(payload),sha256=digest)],files=[dict(path='data.bin',size=len(payload),sha256=digest,role='weights',sourceIds=['data'])])
payload2=random.Random(45).randbytes(1024*1024)
model2=json.loads(json.dumps(model));model2['key'].update(version='2',variant='fixture-v2');model2.update(versionOrder=2,revision='synthetic-v2',quantization='fixture-v2')
model2['sources'][0].update(url='https://127.0.0.1:18764/model-v2.bin',revision='synthetic-v2',sha256=hashlib.sha256(payload2).hexdigest());model2['files'][0]['sha256']=hashlib.sha256(payload2).hexdigest()
for name,value in [('stage4-catalog.json',dict(schemaVersion=1,publisher='user.stage4',sequence=2 if a.v2 else 1,models=[model,model2] if a.v2 else [model])),('stage4-manifest.json',model)]: (out/name).write_text(json.dumps(value,ensure_ascii=False))
(out/'stage4-data-v2.bin').write_bytes(payload2)
feed_key=out/'feed-signing-key.pem'
if not feed_key.exists():subprocess.run(['openssl','genpkey','-algorithm','Ed25519','-out',str(feed_key)],check=True,capture_output=True)
public=subprocess.check_output(['openssl','pkey','-in',str(feed_key),'-pubout','-outform','DER'])
(out/'feed-public-key.txt').write_text(base64.b64encode(public).decode())
signature=subprocess.check_output(['openssl','pkeyutl','-sign','-inkey',str(feed_key),'-rawin','-in',str(out/'stage4-catalog.json')])
(out/'stage4-catalog.json.sig').write_text(base64.b64encode(signature).decode())
(out/'stage4-data.bin').write_bytes(payload)
with zipfile.ZipFile(out/'stage4-data.zip','w',zipfile.ZIP_DEFLATED) as z:z.writestr('data.bin',payload)
cert=out/'fixture-ca.pem'; key=out/'fixture-key.pem'
if not cert.exists(): subprocess.run(['openssl','req','-x509','-newkey','rsa:2048','-nodes','-keyout',str(key),'-out',str(cert),'-days','7','-subj','/CN=IImodeli Synthetic Loopback','-addext','subjectAltName=IP:127.0.0.1,DNS:localhost'],check=True,capture_output=True)
res=out/'fixture-res';(res/'raw').mkdir(parents=True,exist_ok=True);(res/'xml').mkdir(exist_ok=True)
(res/'raw/fixture_ca.pem').write_bytes(cert.read_bytes())
(res/'xml/network_security_config.xml').write_text('<network-security-config><base-config cleartextTrafficPermitted="false"/><domain-config cleartextTrafficPermitted="false"><domain includeSubdomains="false">127.0.0.1</domain><trust-anchors><certificates src="@raw/fixture_ca"/></trust-anchors></domain-config></network-security-config>')
(out/'fixture-hashes.json').write_text(json.dumps({f.name:hashlib.file_digest(f.open('rb'),'sha256').hexdigest() for f in [cert,out/'stage4-catalog.json',out/'stage4-manifest.json',out/'stage4-data.bin',out/'stage4-data.zip']},indent=2)+'\n')
if a.serve:
    class Handler(BaseHTTPRequestHandler):
        def log_message(self,*args):pass
        def do_GET(self):
            if self.path in ['/catalog.json','/catalog.json.sig']:
                body=(out/('stage4-catalog.json.sig' if self.path.endswith('.sig') else 'stage4-catalog.json')).read_bytes()
                with (out/'http.jsonl').open('a') as f:f.write(json.dumps(dict(path=self.path))+'\n')
                self.send_response(200);self.send_header('Content-Length',str(len(body)));self.end_headers();self.wfile.write(body);return
            if self.path not in ['/model.bin','/model-v2.bin']:self.send_error(404);return
            data=payload2 if self.path=='/model-v2.bin' else payload
            offset=int(self.headers.get('Range','bytes=0-')[6:-1])
            with (out/'http.jsonl').open('a') as f:f.write(json.dumps(dict(range=self.headers.get('Range'),validator=self.headers.get('If-Range')))+'\n')
            self.send_response(206 if offset else 200);self.send_header('Content-Length',str(len(data)-offset));self.send_header('ETag','"stage4"')
            if offset:self.send_header('Content-Range',f'bytes {offset}-{len(data)-1}/{len(data)}')
            self.end_headers()
            try:
                for i in range(offset,len(data),4096):self.wfile.write(data[i:i+4096]);self.wfile.flush();time.sleep(.06)
            except (BrokenPipeError,ConnectionResetError,ssl.SSLError):pass
    server=ThreadingHTTPServer(('127.0.0.1',18764),Handler);ctx=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER);ctx.load_cert_chain(cert,key);server.socket=ctx.wrap_socket(server.socket,server_side=True);server.serve_forever()
