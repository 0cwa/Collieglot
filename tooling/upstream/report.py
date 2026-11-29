#!/usr/bin/env python3
"""Report upstream changed paths and deliberate removals for human review."""
import argparse
import json
import subprocess
from pathlib import Path

p = argparse.ArgumentParser()
p.add_argument('old')
p.add_argument('candidate')
p.add_argument('--registry', default='tooling/upstream/persistent-removals.json')
p.add_argument('--seams', default='tooling/upstream/seams.json')
a = p.parse_args()
raw = subprocess.check_output(['git', 'diff', '--name-status', '-z', '-M', a.old, a.candidate])
parts = iter(raw.decode().split('\0')[:-1])
changes = []
for status in parts:
    paths = [next(parts)]
    if status.startswith(('R', 'C')):
        paths.append(next(parts))
    changes.append((status, paths))
seams = json.loads(Path(a.seams).read_text())['seams']
removals = json.loads(Path(a.registry).read_text())['removals']
for status, paths in changes:
    print(status, ' -> '.join(paths))
    for seam in seams:
        if any(path in seam['upstream_paths'] for path in paths):
            print('  seam:', seam['id'], '(review behavior)')
    for item in removals:
        if item['path'] in paths:
            print('  removal:', item['path'], '(review re-add, modification or rename; never delete automatically)')

# A downstream deletion may be absent from the upstream delta: report any
# registered path still present in the candidate even if upstream did not edit it.
for item in removals:
    path = item['path']
    result = subprocess.run(['git', 'cat-file', '-e', a.candidate + ':' + path], stderr=subprocess.DEVNULL)
    if result.returncode == 0:
        print('removal present in candidate:', path, '(review reintroduction)')
