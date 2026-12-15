#!/usr/bin/env python3
"""Loopback-only tiny deterministic fixture with Range and deliberate first disconnect."""
import argparse
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import time

PAYLOAD = bytes(range(256)) * 4096

def plan(port):
    digest = hashlib.sha256(PAYLOAD).hexdigest()
    model = dict(schemaVersion=1, key=dict(publisher='user.stage3', modelId='tiny', version='1', variant='f32'), name='Stage3 fixture', description='Synthetic 1 MiB', category='stt', family='test', versionOrder=1, revision='fixture', languages=['ru'], license=dict(id='MIT'), format='bin', quantization='f32', availability='INSTALLABLE', files=[dict(path='data.bin',size=len(PAYLOAD),sha256=digest,role='weights')])
    return dict(schemaVersion=1, entry=dict(manifest=model,origin=dict(id='fixture',publisher='user.stage3',trust='USER')), artifacts=[dict(id='data',size=len(PAYLOAD),sha256=digest,sources=[dict(location=f'http://127.0.0.1:{port}/cut')],files={'data.bin':'data.bin'})])

if __name__ == '__main__':
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--port',type=int,default=18763)
    p.add_argument('--log',type=Path,required=True)
    a=p.parse_args()
    counts={}
    class Handler(BaseHTTPRequestHandler):
        def log_message(self,*args): pass
        def do_GET(self):
            counts[self.path]=counts.get(self.path,0)+1
            offset=int(self.headers.get('Range','bytes=0-')[6:-1])
            with a.log.open('a') as f: f.write(json.dumps(dict(path=self.path,range=self.headers.get('Range'),validator=self.headers.get('If-Range')))+'\n')
            self.send_response(206 if offset else 200)
            self.send_header('ETag','"stage3"')
            self.send_header('Content-Length',str(len(PAYLOAD)-offset))
            if offset: self.send_header('Content-Range',f'bytes {offset}-{len(PAYLOAD)-1}/{len(PAYLOAD)}')
            self.end_headers()
            try:
                end=65536 if counts[self.path]==1 else len(PAYLOAD)
                for i in range(offset,end,4096):
                    self.wfile.write(PAYLOAD[i:i+4096]); self.wfile.flush(); time.sleep(.08)
            except (BrokenPipeError,ConnectionResetError): pass
            self.close_connection=True
    ThreadingHTTPServer(('127.0.0.1',a.port),Handler).serve_forever()
