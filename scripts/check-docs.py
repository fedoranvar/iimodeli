#!/usr/bin/env python3
"""Check required project documents, local links, JSON evidence and Python syntax."""
import ast
import json
from pathlib import Path
import re

root = Path(__file__).resolve().parents[1]
required = ['README.md', 'README.ru.md', 'LICENSE', 'CHANGELOG.md', 'docs/MODEL_CORE.md']
for name in required:
    assert (root/name).is_file() and (root/name).stat().st_size, name
count = 0
for file in root.rglob('*.md'):
    if any(p.startswith('.') for p in file.relative_to(root).parts):
        continue
    text = file.read_text()
    assert text.count('```') % 2 == 0, f'unbalanced code fences: {file}'
    for link in re.findall(r'\[[^\]]+\]\(([^\s)]+)\)', text):
        if re.match(r'[a-z]+:', link) or link.startswith('#'):
            continue
        target = link.split('#')[0]
        assert (file.parent/target).exists(), f'broken link: {file}: {link}'
    count += 1
for file in (root/'scripts').glob('*.py'):
    ast.parse(file.read_text(), filename=str(file))
for file in (root/'docs').glob('*.json'):
    json.loads(file.read_text())
print(f'OK: {count} Markdown documents, local links, JSON and Python syntax')
