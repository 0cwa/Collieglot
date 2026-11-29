#!/usr/bin/env python3
"""Materialize pinned Git trees and verify the resulting files, without using Cargo configuration."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile


def git(args, cwd):
    env = os.environ.copy()
    for key in list(env):
        if key.startswith('GIT_'):
            del env[key]
    env.update(GIT_CONFIG_NOSYSTEM='1', GIT_CONFIG_GLOBAL='/dev/null', GIT_TERMINAL_PROMPT='0')
    return subprocess.check_output(['git', '-c', 'core.autocrlf=false', '-c', 'core.hooksPath=/dev/null', *args], cwd=cwd, env=env).decode().strip()


def object_id(kind, data):
    return hashlib.sha1(f'{kind} {len(data)}\0'.encode() + data).digest()


def fingerprint(directory, links, prefix=''):
    entries = []
    for item in directory.iterdir():
        name = item.name
        path = f'{prefix}/{name}' if prefix else name
        if item.is_symlink():
            mode, digest = '120000', object_id('blob', os.readlink(item).encode())
        elif path in links:
            if not item.is_dir():
                raise ValueError(f'missing gitlink directory: {path}')
            mode, digest = '160000', bytes.fromhex(links[path]['commit'])
        elif item.is_dir():
            mode, digest = '40000', fingerprint(item, links, path)
        elif item.is_file():
            mode = '100755' if item.stat().st_mode & 0o111 else '100644'
            mode, digest = mode, object_id('blob', item.read_bytes())
        else:
            raise ValueError(f'unsupported entry: {path}')
        entries.append((name.encode() + (b'/' if mode == '40000' else b''), mode.encode() + b' ' + name.encode() + b'\0' + digest))
    return object_id('tree', b''.join(value for _, value in sorted(entries)))


def verify(root, spec):
    links = spec['gitlinks']
    if fingerprint(root, links).hex() != spec['result_tree']:
        raise ValueError('source tree does not match approved result')
    for path, child in links.items():
        descendants = {p[len(path) + 1:]: v for p, v in links.items() if p.startswith(path + '/')}
        if fingerprint(root / path, descendants).hex() != child.get('result_tree', child['tree']):
            raise ValueError(f'gitlink tree mismatch: {path}')


def checkout(url, commit, tree, destination):
    destination.mkdir(parents=True, exist_ok=True)
    if any(destination.iterdir()):
        raise ValueError('checkout destination is not empty')
    git(['init', '-q'], destination)
    git(['fetch', '-q', '--depth=1', '--no-tags', url, commit], destination)
    if git(['rev-parse', 'FETCH_HEAD^{commit}'], destination) != commit or git(['rev-parse', 'FETCH_HEAD^{tree}'], destination) != tree:
        raise ValueError('unexpected commit or tree')
    git(['checkout', '-q', '--detach', 'FETCH_HEAD'], destination)


def cached_root(url, commit):
    cargo = Path(os.environ.get('CARGO_HOME', str(Path.home() / '.cargo')))
    prefix = url.rstrip('/').rsplit('/', 1)[-1].removesuffix('.git') + '-*'
    for candidate in sorted((cargo / 'git/checkouts').glob(prefix + '/*')):
        try:
            if git(['rev-parse', f'{commit}^{{commit}}'], candidate) == commit:
                return candidate
        except subprocess.CalledProcessError:
            continue
    return None


def receipt_write(path, value):
    value = dict(value)
    for key in ('current', 'pending'):
        if value.get(key) is not None:
            value[key + '_id'] = spec_id(value[key])
    with tempfile.NamedTemporaryFile(mode='w', prefix='.receipt-', dir=path.parent, delete=False) as file:
        temporary = Path(file.name)
        try:
            json.dump(value, file, sort_keys=True, separators=(',', ':'))
            file.flush()
            os.fsync(file.fileno())
        except BaseException:
            temporary.unlink(missing_ok=True)
            raise
    os.replace(temporary, path)


def spec_id(spec):
    return hashlib.sha256(json.dumps(spec, sort_keys=True, separators=(',', ':')).encode()).hexdigest()


def matches(root, spec):
    try:
        verify(root, spec)
        return True
    except (OSError, ValueError):
        return False


def prepare(manifest, name, output):
    spec = json.loads(manifest.read_text())[name]
    def patch_for(item):
        if 'patch' not in item:
            return None
        patch = manifest.parent / item['patch']
        if hashlib.sha256(patch.read_bytes()).hexdigest() != item['patch_sha256']:
            raise ValueError('patch digest mismatch')
        return patch.absolute()
    patches = {path: patch_for(item) for path, item in spec['gitlinks'].items()}
    patches[''] = patch_for(spec)
    output = output.absolute()
    if output.parent.resolve() != output.parent:
        raise ValueError('output parent must not traverse symlinks')
    if output.is_symlink():
        raise ValueError('output must not be a symlink')
    output.parent.mkdir(parents=True, exist_ok=True)
    receipt = output.parent / ('.' + output.name + '.receipt.json')
    backup = output.parent / ('.' + output.name + '.previous')
    if receipt.is_symlink() or backup.is_symlink():
        raise ValueError('unsafe receipt or backup')
    state = json.loads(receipt.read_text()) if receipt.exists() else {}
    for key in ('current', 'pending'):
        if state.get(key) is not None and state.get(key + '_id') != spec_id(state[key]):
            raise ValueError('invalid source receipt')
    current = state.get('current')
    pending = state.get('pending')
    if pending is not None:
        if output.exists() and matches(output, pending):
            if backup.exists():
                if current is None:
                    raise ValueError('unexpected native source backup')
                # The old tree was verified before it was moved to backup.
                # Its removal may already have started before interruption.
                shutil.rmtree(backup)
            receipt_write(receipt, {'current': pending})
            current = pending
        elif not output.exists() and backup.exists():
            if current is None:
                raise ValueError('unexpected native source backup')
            verify(backup, current)
            backup.rename(output)
            receipt_write(receipt, {'current': current})
        elif output.exists() and current is not None and matches(output, current) and not backup.exists():
            receipt_write(receipt, {'current': current})
        elif output.exists() and current is None and not backup.exists():
            receipt.unlink()
        elif not output.exists() and not backup.exists():
            receipt.unlink()
            current = None
        else:
            raise ValueError('cannot recover native source update')
    elif backup.exists():
        raise ValueError('unexpected native source backup')
    if output.exists() and current is not None:
        verify(output, current)
        if spec_id(current) == spec_id(spec):
            return
    elif output.exists():
        if not matches(output, spec):
            raise ValueError('existing native source does not match and has no receipt')
        receipt_write(receipt, {'current': spec})
        return
    with tempfile.TemporaryDirectory(prefix='.native-', dir=output.parent) as scratch:
        root = Path(scratch) / 'source'
        cache = cached_root(spec['url'], spec['commit'])
        checkout(str(cache) if cache else spec['url'], spec['commit'], spec['tree'], root)
        if patches[''] is not None:
            git(['apply', '--check', '--whitespace=error', str(patches[''])], root)
            git(['apply', '--whitespace=error', str(patches[''])], root)
        links = spec['gitlinks']
        for path in sorted(links, key=lambda p: (p.count('/'), p)):
            parents = [p for p in links if path.startswith(p + '/')]
            parent = max(parents, key=len) if parents else ''
            relative = path[len(parent) + 1:] if parent else path
            parent_root = root / parent
            child = links[path]
            entry = git(['ls-tree', 'HEAD', '--', relative], parent_root).split()
            if len(entry) != 4 or entry[:3] != ['160000', 'commit', child['commit']] or entry[3] != relative:
                raise ValueError(f'gitlink mismatch: {path}')
            cached_child = cache / path if cache else None
            if cached_child is not None and not (cached_child / '.git').exists():
                cached_child = None
            if cached_child is not None:
                try:
                    if git(['rev-parse', f"{child['commit']}^{{commit}}"], cached_child) != child['commit']:
                        cached_child = None
                except subprocess.CalledProcessError:
                    cached_child = None
            checkout(str(cached_child) if cached_child else child['url'], child['commit'], child['tree'], root / path)
            if patches[path] is not None:
                git(['apply', '--check', '--whitespace=error', str(patches[path])], root / path)
                git(['apply', '--whitespace=error', str(patches[path])], root / path)
        for path in sorted(links, key=len, reverse=True):
            shutil.rmtree(root / path / '.git')
        shutil.rmtree(root / '.git')
        verify(root, spec)
        receipt_write(receipt, {'current': current, 'pending': spec})
        if output.exists():
            output.rename(backup)
        root.rename(output)
        if backup.exists():
            shutil.rmtree(backup)
        receipt_write(receipt, {'current': spec})


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('manifest', type=Path)
    parser.add_argument('name')
    parser.add_argument('output', type=Path)
    args = parser.parse_args()
    prepare(args.manifest, args.name, args.output)
