#!/usr/bin/env python3
"""Tap only a named Stage3 fixture button; never system/OEM permission dialogs."""
import argparse
import re
import subprocess
import xml.etree.ElementTree as ET
p=argparse.ArgumentParser(description=__doc__)
p.add_argument('--serial',required=True)
p.add_argument('--adb',default='adb')
p.add_argument('--role',choices=['host','solo'],required=True)
p.add_argument('--text',required=True)
a=p.parse_args()
adb=[a.adb,'-s',a.serial,'shell']
subprocess.run(adb+['uiautomator','dump','/data/local/tmp/iimodeli-stage3-ui.xml'],check=True,capture_output=True)
xml=subprocess.check_output(adb+['cat','/data/local/tmp/iimodeli-stage3-ui.xml']).decode()
nodes=[n for n in ET.fromstring(xml).iter('node') if n.get('package')=='org.dom.iimodeli.stage3.'+a.role and n.get('text','').casefold()==a.text.casefold() and n.get('clickable')=='true']
assert len(nodes)==1, 'Expected one fixture button; inspect UI, never tap a system prompt'
x1,y1,x2,y2=map(int,re.findall(r'\d+',nodes[0].get('bounds')))
subprocess.run(adb+['input','tap',str((x1+x2)//2),str((y1+y2)//2)],check=True)
