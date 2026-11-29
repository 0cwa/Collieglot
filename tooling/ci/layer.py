#!/usr/bin/env python3
"""Check a declared layer against protected shared paths in a revision diff."""
import argparse
import subprocess
import sys

p = argparse.ArgumentParser()
p.add_argument('base'); p.add_argument('head'); p.add_argument('layer')
a = p.parse_args()
shared = {'app/src/main/AndroidManifest.xml': 'platform', 'app/build.gradle.kts': 'platform', '.github/workflows/build.yml': 'foundations'}
paths = subprocess.check_output(['git', 'diff', '--no-renames', '--name-only', '-z', a.base, a.head]).decode().split('\0')
violations = [path for path in paths if path in shared and shared[path] != a.layer]
if violations:
    sys.exit('shared paths require their integration owner: ' + ', '.join(violations))
print('shared-path ownership check passed')
