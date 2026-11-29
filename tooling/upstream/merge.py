#!/usr/bin/env python3
"""Start a reviewed merge only when both selected revisions still match."""
import argparse
import re
import subprocess
import sys


def git(*args):
    return subprocess.check_output(['git', *args], text=True).strip()


def main():
    p = argparse.ArgumentParser()
    p.add_argument('candidate_ref')
    p.add_argument('expected_candidate')
    p.add_argument('expected_head')
    p.add_argument('last_upstream')
    a = p.parse_args()
    for value in (a.expected_candidate, a.expected_head, a.last_upstream):
        if not re.fullmatch(r'[0-9a-f]{40}', value):
            p.error('expected revisions must be full lowercase SHA-1s')
    if git('rev-parse', '--verify', '--end-of-options', a.candidate_ref + '^{commit}') != a.expected_candidate:
        sys.exit('candidate ref moved; no merge started')
    if git('rev-parse', '--verify', 'HEAD^{commit}') != a.expected_head:
        sys.exit('HEAD moved; no merge started')
    for target in (a.expected_head, a.expected_candidate):
        if subprocess.run(['git', 'merge-base', '--is-ancestor', a.last_upstream, target]).returncode != 0:
            sys.exit('last upstream is not an ancestor; no merge started')
    if git('status', '--porcelain', '--untracked-files=normal'):
        sys.exit('worktree is not clean; no merge started')
    if subprocess.run(['git', 'merge-base', '--is-ancestor', a.expected_candidate, a.expected_head]).returncode == 0:
        sys.exit('candidate already integrated; no merge started')
    # Merge the checked object, not the mutable ref.
    return subprocess.call(['git', 'merge', '--no-commit', '--no-ff', a.expected_candidate])


if __name__ == '__main__':
    sys.exit(main())
