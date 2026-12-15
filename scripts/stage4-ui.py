#!/usr/bin/env python3
"""UI acceptance driver limited to IImodeli and Android document picker. No permission grants."""
import argparse
import json
from pathlib import Path
import re
import shlex
import subprocess
import xml.etree.ElementTree as ET
p=argparse.ArgumentParser(description=__doc__)
p.add_argument('--serial',required=True)
p.add_argument('--adb',default='adb')
p.add_argument('action',choices=['list','tap','text','switch','swipe','screenshot'])
p.add_argument('--text',default='')
p.add_argument('--contains',action='store_true')
p.add_argument('--index',type=int,default=0)
p.add_argument('--out',type=Path)
a=p.parse_args();adb=[a.adb,'-s',a.serial];out=Path(__file__).resolve().parents[1]/'.local/stage4'
def shell(*args):return subprocess.check_output(adb+['shell',shlex.join(args)]).decode()
shell('uiautomator','dump','/data/local/tmp/iimodeli-stage4-ui.xml')
xml=shell('cat','/data/local/tmp/iimodeli-stage4-ui.xml');tree=ET.fromstring(xml);nodes=list(tree.iter('node'))
allowed={'org.dom.iimodeli','com.google.android.documentsui','com.android.documentsui'}
assert any(n.get('package') in allowed for n in nodes),'Own GUI/picker not visible; never act on permission/system dialogs'
assert not any('permissioncontroller' in n.get('package','') or 'packageinstaller' in n.get('package','') for n in nodes),'Human must handle system permission/installer dialogs'
if a.action=='list':
 print(json.dumps([{'text':n.get('text'),'description':n.get('content-desc'),'class':n.get('class'),'bounds':n.get('bounds')} for n in nodes if n.get('package') in allowed and (n.get('package')=='org.dom.iimodeli' or n.get('text','').startswith('iimodeli-stage4-') or n.get('text') in ['Download','Downloads','Загрузки','POCO F7','Недавние','Внутренняя память','Внутренний накопитель'] or n.get('content-desc') in ['Показать корневые папки','Найти','Ещё']) and (n.get('text') or n.get('content-desc') or n.get('class') in ['android.widget.EditText','android.widget.AutoCompleteTextView'])],ensure_ascii=False))
elif a.action=='tap':
 matches=[n for n in nodes if n.get('package') in allowed and (a.text.casefold() in n.get('text','').casefold() if a.contains else a.text.casefold()==n.get('text','').casefold())]
 if not matches:matches=[n for n in nodes if n.get('package') in allowed and a.text==n.get('content-desc')]
 parents={child:parent for parent in tree.iter() for child in parent}
 def clickable(node):
  while node is not None:
   if node.get('clickable')=='true':return True
   node=parents.get(node)
  return False
 matches=[node for node in matches if clickable(node)]
 assert matches, 'Clickable UI target missing: '+a.text
 n=matches[a.index];bounds=list(map(int,re.findall(r'\d+',n.get('bounds'))));shell('input','tap',str((bounds[0]+bounds[2])//2),str((bounds[1]+bounds[3])//2))
elif a.action=='text':
 edits=[n for n in nodes if n.get('package') in allowed and n.get('class') in ['android.widget.EditText','android.widget.AutoCompleteTextView']]
 n=edits[a.index];b=list(map(int,re.findall(r'\d+',n.get('bounds'))));shell('input','tap',str((b[0]+b[2])//2),str((b[1]+b[3])//2));shell('input','text',a.text.replace(' ','%s'))
elif a.action=='switch':
 matches=[n for n in nodes if n.get('package')=='org.dom.iimodeli' and n.get('checkable')=='true'];n=matches[a.index];b=list(map(int,re.findall(r'\d+',n.get('bounds'))));shell('input','tap',str((b[0]+b[2])//2),str((b[1]+b[3])//2))
elif a.action=='swipe':shell('input','swipe','640','2250','640','650','400')
else:
 assert any(n.get('package')=='org.dom.iimodeli' for n in nodes),'Capture only our app'
 assert a.out and a.out.is_relative_to(Path('.local')),'Screenshot must stay in ignored .local'
 a.out.write_bytes(subprocess.check_output(adb+['exec-out','screencap','-p']))
with (out/'ui-actions.jsonl').open('a') as f:f.write(json.dumps({'action':a.action,'text':a.text if a.action!='text' else '[input redacted]','index':a.index})+'\n')
