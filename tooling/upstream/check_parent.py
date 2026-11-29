#!/usr/bin/env python3
"""Check exact merge parents before accepting an upstream integration."""
import argparse
import re
import subprocess
import sys

p = argparse.ArgumentParser()
p.add_argument('merge')
p.add_argument('downstream')
p.add_argument('upstream')
a = p.parse_args()
if not all(re.fullmatch(r'[0-9a-f]{40}', s) for s in (a.downstream, a.upstream)):
    sys.exit('expected parents must be full lowercase SHA-1s')
parents = subprocess.check_output(['git', 'rev-list', '--parents', '-n', '1', a.merge], text=True).split()[1:]
if parents != [a.downstream, a.upstream]:
    sys.exit('merge parents do not match reviewed downstream and upstream')
print('merge parents match')
