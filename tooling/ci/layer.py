#!/usr/bin/env python3
"""Check a declared layer against protected shared paths in a revision diff."""
import argparse
import subprocess
import sys
import pathlib
import tomllib

p = argparse.ArgumentParser()
p.add_argument('base'); p.add_argument('head'); p.add_argument('layer')
a = p.parse_args()
layers = tomllib.loads((pathlib.Path(__file__).resolve().parents[1] / 'layers.toml').read_text())['layer']
if a.layer not in {layer['id'] for layer in layers}:
    sys.exit('unknown layer: ' + a.layer)
shared = {'app/src/main/AndroidManifest.xml': 'platform', 'app/build.gradle.kts': 'platform', '.github/workflows/build.yml': 'foundations'}
paths = subprocess.check_output(['git', 'diff', '--no-renames', '--name-only', '-z', a.base, a.head]).decode().split('\0')
violations = [path for path in paths if (path in shared and shared[path] != a.layer) or any(layer['id'] != a.layer and any(path == owned or path.startswith(owned + '/') for owned in layer['paths']) for layer in layers)]
if violations:
    sys.exit('shared paths require their integration owner: ' + ', '.join(violations))
print('shared-path ownership check passed')
